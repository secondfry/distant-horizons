package com.seibel.distanthorizons.common.render.openGl;

import com.seibel.distanthorizons.api.enums.config.EDhApiDepthRange;
import com.seibel.distanthorizons.api.objects.math.DhApiVec3i;
import com.seibel.distanthorizons.common.render.openGl.glObject.GLProxy;
import com.seibel.distanthorizons.common.render.openGl.glObject.GLState;
import com.seibel.distanthorizons.common.render.openGl.glObject.GlDhFramebuffer;
import com.seibel.distanthorizons.common.render.openGl.glObject.shader.GlShaderProgram;
import com.seibel.distanthorizons.common.render.openGl.glObject.texture.EGlDhInternalTextureFormat;
import com.seibel.distanthorizons.common.render.openGl.glObject.texture.EGlDhPixelFormat;
import com.seibel.distanthorizons.common.render.openGl.glObject.texture.EGlDhPixelType;
import com.seibel.distanthorizons.common.render.openGl.glObject.texture.GlDhColorTexture;
import com.seibel.distanthorizons.common.render.openGl.glObject.vertexAttribute.GlAbstractVertexAttribute;
import com.seibel.distanthorizons.common.render.openGl.postProcessing.GlScreenQuad;
import com.seibel.distanthorizons.common.wrappers.minecraft.MinecraftGLWrapper;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.BufferQuadGroup;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.render.RenderBufferHandler;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.render.renderer.AbstractOcclusionCuller;
import com.seibel.distanthorizons.core.util.math.DhVec3d;
import com.seibel.distanthorizons.core.util.math.DhVec3f;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftRenderWrapper;
import com.seibel.distanthorizons.coreapi.util.MathUtil;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static com.seibel.distanthorizons.lwjgl.LWJGLServiceProvider.LWJGL;

/** Skips groups of LOD quads the camera can't see. */
public class GlOcclusionCuller extends AbstractOcclusionCuller
{
	private static final MinecraftGLWrapper GLMC = MinecraftGLWrapper.INSTANCE;
	private static final IMinecraftRenderWrapper MC_RENDER = SingletonInjector.INSTANCE.get(IMinecraftRenderWrapper.class);

	public static final GlOcclusionCuller INSTANCE = new GlOcclusionCuller();

	/** above the units MC's state manager tracks */
	private static final int FIRST_TEXTURE_UNIT = 12;
	private static final int PREVIOUS_COMMANDS_TEXTURE_UNIT = FIRST_TEXTURE_UNIT + 1;
	private static final int FIRST_DEPTH_LEVEL_TEXTURE_UNIT = FIRST_TEXTURE_UNIT + 2;


	private boolean init = false;
	private GlShaderProgram depthLevelProgram;
	private GlShaderProgram visibilityProgram;
	/** the test draws points without vertex data */
	private GlAbstractVertexAttribute emptyVao;
	private GlDhFramebuffer depthLevelFramebuffer;
	private GlDhFramebuffer commandFramebuffer;

	private int uWorldYOffset;
	private int uEarthRadius;
	private int uCorseCameraPos;
	private int uFineCameraPos;
	private int uCombinedMatrix;
	private int uClipDistance;
	private int uDepthLevelCount;
	private int uCommandRowCount;
	private int uDepthIsZeroToPositiveOne;

	private int groupTableBuffer = 0;
	private int groupTableTexture;

	/** copied into the draw buffers after each test */
	private GlDhColorTexture visibleCommandTexture = null;
	private final int[] visibleCommandBuffers = new int[2];
	private int previousVisibleCommandsTexture;
	private GlDhColorTexture newlyVisibleCommandTexture = null;
	private int newlyVisibleCommandBuffer = 0;

	private int visibleQuadCountReadBuffer = 0;
	private long visibleQuadCountReadSize = 0;
	private long visibleQuadCountFence = 0;
	private int[] visibleQuadCountSlots = new int[0];

	/** level 0 is DH's depth */
	private final int[] depthLevelTextureIds = new int[MAX_DEPTH_LEVEL_COUNT];
	private final GlDhColorTexture[] depthLevelTextures = new GlDhColorTexture[MAX_DEPTH_LEVEL_COUNT];
	private int depthLevelCount = 0;



	//=============//
	// constructor //
	//=============//
	//region

	private GlOcclusionCuller() { }

	private void tryInit()
	{
		if (this.init)
		{
			return;
		}
		this.init = true;



		this.depthLevelProgram = new GlShaderProgram(
			"assets/distanthorizons/shaders/shared/gl/quad_apply.vert",
			"assets/distanthorizons/shaders/occlusion/gl/depth_level.frag",
			"vPosition");
		this.depthLevelProgram.setUniform(this.depthLevelProgram.getUniformLocation("uPreviousLevel"), FIRST_TEXTURE_UNIT);

		String defines = ""
			+ "#define TABLE_TEXELS_PER_GROUP " + TABLE_TEXELS_PER_GROUP + "\n"
			+ "#define INTS_PER_COMMAND " + INTS_PER_COMMAND + "\n"
			+ "#define COMMAND_TEXTURE_WIDTH " + COMMAND_TEXTURE_WIDTH + "\n"
			+ "#define DOWN_QUAD_LIST " + EDhDirection.DOWN.faceIndex + "\n"
			+ "#define UP_QUAD_LIST " + EDhDirection.UP.faceIndex + "\n"
			+ "#define NORTH_QUAD_LIST " + EDhDirection.NORTH.faceIndex + "\n"
			+ "#define SOUTH_QUAD_LIST " + EDhDirection.SOUTH.faceIndex + "\n"
			+ "#define WEST_QUAD_LIST " + EDhDirection.WEST.faceIndex + "\n"
			+ "#define EAST_QUAD_LIST " + EDhDirection.EAST.faceIndex + "\n"
			+ "#define MODEL_QUAD_LIST " + BufferQuadGroup.MODEL_QUAD_LIST_INDEX + "\n";
		this.visibilityProgram = new GlShaderProgram(
			"assets/distanthorizons/shaders/occlusion/gl/visibility.vert",
			"assets/distanthorizons/shaders/occlusion/gl/visibility.frag",
			new String[0], defines);

		this.uWorldYOffset = this.visibilityProgram.getUniformLocation("uWorldYOffset");
		this.uEarthRadius = this.visibilityProgram.getUniformLocation("uEarthRadius");
		this.uCorseCameraPos = this.visibilityProgram.getUniformLocation("uCorseCameraPos");
		this.uFineCameraPos = this.visibilityProgram.getUniformLocation("uFineCameraPos");
		this.uCombinedMatrix = this.visibilityProgram.getUniformLocation("uCombinedMatrix");
		this.uClipDistance = this.visibilityProgram.getUniformLocation("uClipDistance");
		this.uDepthLevelCount = this.visibilityProgram.getUniformLocation("uDepthLevelCount");
		this.uCommandRowCount = this.visibilityProgram.getUniformLocation("uCommandRowCount");
		this.uDepthIsZeroToPositiveOne = this.visibilityProgram.getUniformLocation("uDepthIsZeroToPositiveOne");

		this.visibilityProgram.setUniform(this.visibilityProgram.getUniformLocation("uGroupTable"), FIRST_TEXTURE_UNIT);
		this.visibilityProgram.setUniform(this.visibilityProgram.getUniformLocation("uPreviousVisibleCommands"), PREVIOUS_COMMANDS_TEXTURE_UNIT);
		for (int level = 0; level < MAX_DEPTH_LEVEL_COUNT; level++)
		{
			this.visibilityProgram.setUniform(this.visibilityProgram.getUniformLocation("uDepthLevel" + level), FIRST_DEPTH_LEVEL_TEXTURE_UNIT + level);
		}

		this.emptyVao = GlAbstractVertexAttribute.create();
		this.depthLevelFramebuffer = new GlDhFramebuffer();
		this.commandFramebuffer = new GlDhFramebuffer();
		this.commandFramebuffer.bind();
		LWJGL.glDrawBuffers(new int[] { GL30.GL_COLOR_ATTACHMENT0, GL30.GL_COLOR_ATTACHMENT1 });
		this.groupTableTexture = GLMC.glGenTextures();
		this.previousVisibleCommandsTexture = GLMC.glGenTextures();

		for (int level = 1; level < MAX_DEPTH_LEVEL_COUNT; level++)
		{
			this.depthLevelTextures[level] = GlDhColorTexture.builder()
				.setDimensions(1, 1)
				.setInternalFormat(EGlDhInternalTextureFormat.R32F)
				.setPixelFormat(EGlDhPixelFormat.RED)
				.setPixelType(EGlDhPixelType.FLOAT)
				.build();
		}
	}

	/** makes the buffer the first time */
	private static int resizeBuffer(int buffer, long size)
	{
		if (buffer == 0)
		{
			buffer = GLMC.glGenBuffers();
		}
		LWJGL.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, buffer);
		LWJGL.glBufferData(GL31.GL_COPY_WRITE_BUFFER, size, GL15.GL_DYNAMIC_DRAW);
		return buffer;
	}

	/** makes the texture the first time */
	private static GlDhColorTexture resizeCommandTexture(GlDhColorTexture texture, int rowCount)
	{
		if (texture == null)
		{
			return GlDhColorTexture.builder()
				.setDimensions(COMMAND_TEXTURE_WIDTH, rowCount)
				.setInternalFormat(EGlDhInternalTextureFormat.R32UI)
				.setPixelFormat(EGlDhPixelFormat.RED_INTEGER)
				.setPixelType(EGlDhPixelType.UNSIGNED_INT)
				.build();
		}
		texture.resize(COMMAND_TEXTURE_WIDTH, rowCount);
		return texture;
	}

	@Override
	protected void createGpuSlots(int slotCapacity)
	{
		// making textures changes the bound texture
		try (GLState state = new GLState())
		{
			this.groupTableBuffer = resizeBuffer(this.groupTableBuffer, (long) slotCapacity * TABLE_SLOT_BYTES);

			long commandBufferSize = (long) this.commandRowCount * COMMAND_TEXTURE_WIDTH * Integer.BYTES;
			this.visibleCommandTexture = resizeCommandTexture(this.visibleCommandTexture, this.commandRowCount);
			for (int i = 0; i < this.visibleCommandBuffers.length; i++)
			{
				this.visibleCommandBuffers[i] = resizeBuffer(this.visibleCommandBuffers[i], commandBufferSize);
			}

			this.newlyVisibleCommandTexture = resizeCommandTexture(this.newlyVisibleCommandTexture, this.commandRowCount);
			this.newlyVisibleCommandBuffer = resizeBuffer(this.newlyVisibleCommandBuffer, commandBufferSize);
		}

		// the slots it would count are gone
		if (this.visibleQuadCountFence != 0)
		{
			LWJGL.glDeleteSync(this.visibleQuadCountFence);
			this.visibleQuadCountFence = 0;
		}
	}

	@Override
	protected void closeGpuSlots()
	{
		GLMC.glDeleteBuffers(this.groupTableBuffer);
		this.groupTableBuffer = 0;

		this.visibleCommandTexture.destroy();
		this.visibleCommandTexture = null;
		for (int i = 0; i < this.visibleCommandBuffers.length; i++)
		{
			GLMC.glDeleteBuffers(this.visibleCommandBuffers[i]);
			this.visibleCommandBuffers[i] = 0;
		}

		this.newlyVisibleCommandTexture.destroy();
		this.newlyVisibleCommandTexture = null;
		GLMC.glDeleteBuffers(this.newlyVisibleCommandBuffer);
		this.newlyVisibleCommandBuffer = 0;

		if (this.visibleQuadCountReadBuffer != 0)
		{
			GLMC.glDeleteBuffers(this.visibleQuadCountReadBuffer);
			this.visibleQuadCountReadBuffer = 0;
		}
		if (this.visibleQuadCountFence != 0)
		{
			LWJGL.glDeleteSync(this.visibleQuadCountFence);
			this.visibleQuadCountFence = 0;
		}
	}

	//endregion



	//=======//
	// slots //
	//=======//
	//region

	@Override
	protected void uploadGroupTable(int slot, ByteBuffer table)
	{
		LWJGL.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, this.groupTableBuffer);
		LWJGL.glBufferSubData(GL31.GL_COPY_WRITE_BUFFER, (long) slot * TABLE_SLOT_BYTES, table);
	}

	@Override
	protected void uploadAllVisibleCommands(int slot, ByteBuffer commands)
	{
		// last frame's commands
		int previousIndex = this.frameIndex % 2;
		LWJGL.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, this.visibleCommandBuffers[previousIndex]);
		LWJGL.glBufferSubData(GL31.GL_COPY_WRITE_BUFFER, (long) slot * SLOT_COMMAND_BYTES, commands);
	}

	//endregion



	//=========//
	// getters //
	//=========//
	//region

	@Override
	protected boolean isSupported() { return GLProxy.getInstance().multiDrawIndirectSupported; }

	/** the groups visible last frame */
	public int getVisibleLastFrameCommands() { return this.visibleCommandBuffers[this.frameIndex % 2]; }
	/** the groups visible now that weren't visible last frame */
	public int getNewlyVisibleCommands() { return this.newlyVisibleCommandBuffer; }
	/** the groups the test found visible this frame */
	public int getVisibleCommands() { return this.visibleCommandBuffers[(this.frameIndex + 1) % 2]; }


	//endregion



	//======//
	// test //
	//======//
	//region

	private void buildDepthLevels()
	{
		int levelWidth = MC_RENDER.getTargetFramebufferViewportWidth();
		int levelHeight = MC_RENDER.getTargetFramebufferViewportHeight();
		this.depthLevelTextureIds[0] = GlDhMetaRenderer.INSTANCE.getActiveDepthTextureId();
		this.depthLevelCount = 1;

		this.depthLevelProgram.bind();
		LWJGL.glActiveTexture(GL13.GL_TEXTURE0 + FIRST_TEXTURE_UNIT);
		while ((levelWidth > 1 || levelHeight > 1)
			&& this.depthLevelCount < MAX_DEPTH_LEVEL_COUNT)
		{
			// rounded up for odd sizes
			levelWidth = (levelWidth + 1) / 2;
			levelHeight = (levelHeight + 1) / 2;

			GlDhColorTexture levelTexture = this.depthLevelTextures[this.depthLevelCount];
			if (levelTexture.getWidth() != levelWidth
				|| levelTexture.getHeight() != levelHeight)
			{
				levelTexture.resize(levelWidth, levelHeight);
			}
			this.depthLevelTextureIds[this.depthLevelCount] = levelTexture.getTextureId();

			this.depthLevelFramebuffer.addColorAttachment(0, levelTexture.getTextureId());
			GLMC.glViewport(0, 0, levelWidth, levelHeight);
			LWJGL.glBindTexture(GL11.GL_TEXTURE_2D, this.depthLevelTextureIds[this.depthLevelCount - 1]);
			GlScreenQuad.INSTANCE.render();

			this.depthLevelCount++;
		}
	}

	/** reads one of the test's textures into a buffer */
	private void readCommands(int attachment, int buffer, int usedRowCount)
	{
		LWJGL.glReadBuffer(attachment);
		LWJGL.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, buffer);
		LWJGL.glReadPixels(0, 0, COMMAND_TEXTURE_WIDTH, usedRowCount, GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, 0);
	}

	/** only while F3 shows the count */
	private void tryReadVisibleQuadCount(int usedRowCount)
	{
		// the read finishes on a later frame
		if (this.visibleQuadCountFence != 0)
		{
			int fenceStatus = LWJGL.glClientWaitSync(this.visibleQuadCountFence, /*flags*/ 0, /*timeoutInNs*/ 0);
			if (fenceStatus != GL32.GL_ALREADY_SIGNALED
				&& fenceStatus != GL32.GL_CONDITION_SATISFIED)
			{
				return;
			}
			LWJGL.glDeleteSync(this.visibleQuadCountFence);
			this.visibleQuadCountFence = 0;

			LWJGL.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, this.visibleQuadCountReadBuffer);
			ByteBuffer commands = LWJGL.glMapBufferRange(GL21.GL_PIXEL_PACK_BUFFER, 0, this.visibleQuadCountReadSize, GL30.GL_MAP_READ_BIT);
			RenderBufferHandler.occlusionVisibleQuadCount = countVisibleQuads(commands.order(ByteOrder.nativeOrder()).asIntBuffer(), this.visibleQuadCountSlots);
			LWJGL.glUnmapBuffer(GL21.GL_PIXEL_PACK_BUFFER);
		}

		if (!RenderBufferHandler.occlusionVisibleQuadCountRequested)
		{
			return;
		}
		RenderBufferHandler.occlusionVisibleQuadCountRequested = false;

		if (this.visibleQuadCountReadBuffer == 0)
		{
			this.visibleQuadCountReadBuffer = GLMC.glGenBuffers();
		}
		this.visibleQuadCountReadSize = (long) usedRowCount * COMMAND_TEXTURE_WIDTH * Integer.BYTES;
		LWJGL.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, this.visibleQuadCountReadBuffer);
		LWJGL.glBufferData(GL21.GL_PIXEL_PACK_BUFFER, this.visibleQuadCountReadSize, GL15.GL_STREAM_READ);
		this.readCommands(GL30.GL_COLOR_ATTACHMENT0, this.visibleQuadCountReadBuffer, usedRowCount);
		this.visibleQuadCountFence = LWJGL.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
		this.visibleQuadCountSlots = this.drawnSlots.toIntArray();
	}

	/** call after the opaque terrain is drawn */
	public void runTest(RenderParam renderParam, float earthRadius, float clipDistance)
	{
		try (GLState state = new GLState())
		{
			this.tryInit();
			if (this.usedSlotCount == 0)
			{
				return;
			}

			this.buildDepthLevels();

			int previousIndex = this.frameIndex % 2;
			int nextIndex = (this.frameIndex + 1) % 2;

			this.commandFramebuffer.addColorAttachment(0, this.visibleCommandTexture.getTextureId());
			this.commandFramebuffer.addColorAttachment(1, this.newlyVisibleCommandTexture.getTextureId());
			GLMC.glViewport(0, 0, COMMAND_TEXTURE_WIDTH, this.commandRowCount);

			this.visibilityProgram.bind();
			DhVec3d cameraPos = renderParam.exactCameraPosition;
			int camFloorX = (int) Math.floor(cameraPos.x);
			int camFloorY = (int) Math.floor(cameraPos.y);
			int camFloorZ = (int) Math.floor(cameraPos.z);
			this.visibilityProgram.setUniform(this.uCorseCameraPos, new DhApiVec3i(camFloorX, camFloorY, camFloorZ));
			this.visibilityProgram.setUniform(this.uFineCameraPos, new DhVec3f((float) (cameraPos.x - camFloorX), (float) (cameraPos.y - camFloorY), (float) (cameraPos.z - camFloorZ)));
			this.visibilityProgram.setUniform(this.uCombinedMatrix, renderParam.dhMvmProjMatrix);
			this.visibilityProgram.setUniform(this.uWorldYOffset, (float) renderParam.worldYOffset);
			this.visibilityProgram.setUniform(this.uEarthRadius, earthRadius);
			this.visibilityProgram.setUniform(this.uClipDistance, clipDistance);
			this.visibilityProgram.setUniform(this.uDepthLevelCount, this.depthLevelCount);
			this.visibilityProgram.setUniform(this.uCommandRowCount, this.commandRowCount);
			this.visibilityProgram.setUniform(this.uDepthIsZeroToPositiveOne, (renderParam.renderDefinition.getDepthRange() == EDhApiDepthRange.ZERO_TO_POS_ONE));

			LWJGL.glActiveTexture(GL13.GL_TEXTURE0 + FIRST_TEXTURE_UNIT);
			LWJGL.glBindTexture(GL31.GL_TEXTURE_BUFFER, this.groupTableTexture);
			LWJGL.glTexBuffer(GL31.GL_TEXTURE_BUFFER, GL30.GL_RGBA32I, this.groupTableBuffer);
			LWJGL.glActiveTexture(GL13.GL_TEXTURE0 + PREVIOUS_COMMANDS_TEXTURE_UNIT);
			LWJGL.glBindTexture(GL31.GL_TEXTURE_BUFFER, this.previousVisibleCommandsTexture);
			LWJGL.glTexBuffer(GL31.GL_TEXTURE_BUFFER, GL30.GL_R32UI, this.visibleCommandBuffers[previousIndex]);
			for (int level = 0; level < MAX_DEPTH_LEVEL_COUNT; level++)
			{
				// unused levels still need a texture
				LWJGL.glActiveTexture(GL13.GL_TEXTURE0 + FIRST_DEPTH_LEVEL_TEXTURE_UNIT + level);
				LWJGL.glBindTexture(GL11.GL_TEXTURE_2D, this.depthLevelTextureIds[Math.min(level, this.depthLevelCount - 1)]);
			}

			this.emptyVao.bind();
			// one point per command int
			LWJGL.glDrawArrays(GL11.GL_POINTS, 0, this.usedSlotCount * SLOT_COMMAND_INTS);

			// others can leave these changed
			LWJGL.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 4);
			LWJGL.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, 0);

			int usedRowCount = MathUtil.ceilDiv(this.usedSlotCount * SLOT_COMMAND_INTS, COMMAND_TEXTURE_WIDTH);
			this.readCommands(GL30.GL_COLOR_ATTACHMENT0, this.visibleCommandBuffers[nextIndex], usedRowCount);
			this.readCommands(GL30.GL_COLOR_ATTACHMENT1, this.newlyVisibleCommandBuffer, usedRowCount);

			this.tryReadVisibleQuadCount(usedRowCount);
			LWJGL.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
		}
	}

	//endregion



}
