package com.seibel.distanthorizons.common.render.blaze;

#if MC_VER <= MC_26_1_2
public class BlazeOcclusionCuller {}

#else

#if MC_VER <= MC_26_2_0
import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.DeviceFeatures;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
#elif MC_VER <= MC_26_3_0
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
#else
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.GpuDevice;
#endif
import com.seibel.distanthorizons.common.render.blaze.util.BlazePostProcessUtil;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPassWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPipelineBuilderWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.IDhBlazeTexture;
import com.seibel.distanthorizons.common.render.blaze.wrappers.uniform.BlazeUniformBufferWrapper;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.BufferQuadGroup;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.render.RenderBufferHandler;
import com.seibel.distanthorizons.core.render.renderer.AbstractOcclusionCuller;
import com.seibel.distanthorizons.coreapi.util.MathUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/** Skips groups of LOD quads the camera can't see. */
public class BlazeOcclusionCuller extends AbstractOcclusionCuller
{
	private static final GpuDevice GPU_DEVICE = RenderSystem.getDevice();
	private static final CommandEncoder COMMAND_ENCODER = GPU_DEVICE.createCommandEncoder();

	public static final BlazeOcclusionCuller INSTANCE = new BlazeOcclusionCuller();
	
	
	private boolean init = false;
	private RenderPipeline depthLevelPipeline;
	private GpuBuffer screenVertexBuffer;
	private RenderPipeline visibilityPipeline;
	private final BlazeUniformBufferWrapper occlusionUniformBufferWrapper = new BlazeUniformBufferWrapper("occlusionUniformBlock");

	private GpuBuffer groupTableBuffer = null;

	/** copied into the draw buffers after each test */
	private final BlazeTextureWrapper visibleCommandTexture = BlazeTextureWrapper.createUnsignedInt("DhOcclusionVisibleCommands");
	private final GpuBuffer[] visibleCommandBuffers = new GpuBuffer[2];
	private final BlazeTextureWrapper newlyVisibleCommandTexture = BlazeTextureWrapper.createUnsignedInt("DhOcclusionNewlyVisibleCommands");
	private GpuBuffer newlyVisibleCommandBuffer = null;
	private GpuBuffer visibleQuadCountReadBuffer = null;
	private boolean visibleQuadCountReadPending = false;
	#if MC_VER > MC_26_3_0
	/** copies have no callback, this says when the read is done */
	private GpuFence visibleQuadCountFence = null;
	private int[] visibleQuadCountSlots;
	#endif
	
	/** level 0 is DH's depth */
	private final BlazeTextureWrapper[] depthLevelTextures = new BlazeTextureWrapper[MAX_DEPTH_LEVEL_COUNT];
	private int depthLevelCount = 0;
	
	
	
	//=============//
	// constructor //
	//=============//
	//region
	
	private BlazeOcclusionCuller() { }
	
	private void tryInit()
	{
		if (this.init)
		{
			return;
		}
		this.init = true;
		
		
		
		RenderPipelineBuilderWrapper depthLevelPipelineBuilder = new RenderPipelineBuilderWrapper();
		{
			depthLevelPipelineBuilder.withFaceCulling(false);
			depthLevelPipelineBuilder.withDepthWrite(false);
			depthLevelPipelineBuilder.withDepthTest(RenderPipelineBuilderWrapper.EDhDepthTest.NONE);
			depthLevelPipelineBuilder.withoutDepthTarget();
			depthLevelPipelineBuilder.withColorWrite(true);
			depthLevelPipelineBuilder.withColorTargetFormat(GpuFormat.R32_FLOAT);
			depthLevelPipelineBuilder.withoutBlend();
			depthLevelPipelineBuilder.withPolygonMode(RenderPipelineBuilderWrapper.EDhPolygonMode.FILL);
			depthLevelPipelineBuilder.withName("occlusion_depth_level");
			
			depthLevelPipelineBuilder.withVertexShader("apply/blaze/vert");
			depthLevelPipelineBuilder.withFragmentShader("occlusion/blaze/depth_level");
			
			depthLevelPipelineBuilder.withSampler("uPreviousLevel");
			
			depthLevelPipelineBuilder.withVertexFormat(BlazePostProcessUtil.createVertexFormat());
			depthLevelPipelineBuilder.withVertexMode(RenderPipelineBuilderWrapper.EDhVertexMode.TRIANGLE_FAN);
		}
		this.depthLevelPipeline = depthLevelPipelineBuilder.build();
		
		this.screenVertexBuffer = BlazePostProcessUtil.createAndUploadScreenVertexData("DhOcclusionDepthLevel");
		
		RenderPipelineBuilderWrapper visibilityPipelineBuilder = new RenderPipelineBuilderWrapper();
		{
			visibilityPipelineBuilder.withFaceCulling(false);
			visibilityPipelineBuilder.withDepthWrite(false);
			visibilityPipelineBuilder.withDepthTest(RenderPipelineBuilderWrapper.EDhDepthTest.NONE);
			visibilityPipelineBuilder.withoutDepthTarget();
			visibilityPipelineBuilder.withColorWrite(true);
			// visible and newly visible commands
			visibilityPipelineBuilder.withColorTargetFormat(GpuFormat.R32_UINT);
			visibilityPipelineBuilder.withColorTargetFormat(GpuFormat.R32_UINT);
			visibilityPipelineBuilder.withoutBlend();
			visibilityPipelineBuilder.withPolygonMode(RenderPipelineBuilderWrapper.EDhPolygonMode.FILL);
			visibilityPipelineBuilder.withName("occlusion_visibility");
			
			visibilityPipelineBuilder.withVertexShader("occlusion/blaze/visibility");
			visibilityPipelineBuilder.withFragmentShader("occlusion/blaze/visibility");
			
			visibilityPipelineBuilder.withTexelBuffer("uGroupTable", GpuFormat.RGBA32_SINT);
			visibilityPipelineBuilder.withTexelBuffer("uPreviousVisibleCommands", GpuFormat.R32_UINT);
			for (int level = 0; level < MAX_DEPTH_LEVEL_COUNT; level++)
			{
				visibilityPipelineBuilder.withSampler("uDepthLevel" + level);
			}
			
			visibilityPipelineBuilder.withUniformBuffer("vertSharedUniformBlock");
			visibilityPipelineBuilder.withUniformBuffer("fragUniformBlock");
			visibilityPipelineBuilder.withUniformBuffer("occlusionUniformBlock");
			
			visibilityPipelineBuilder.withShaderDefine("TABLE_TEXELS_PER_GROUP", TABLE_TEXELS_PER_GROUP);
			visibilityPipelineBuilder.withShaderDefine("INTS_PER_COMMAND", INTS_PER_COMMAND);
			visibilityPipelineBuilder.withShaderDefine("COMMAND_TEXTURE_WIDTH", COMMAND_TEXTURE_WIDTH);
			visibilityPipelineBuilder.withShaderDefine("DOWN_QUAD_LIST", EDhDirection.DOWN.faceIndex);
			visibilityPipelineBuilder.withShaderDefine("UP_QUAD_LIST", EDhDirection.UP.faceIndex);
			visibilityPipelineBuilder.withShaderDefine("NORTH_QUAD_LIST", EDhDirection.NORTH.faceIndex);
			visibilityPipelineBuilder.withShaderDefine("SOUTH_QUAD_LIST", EDhDirection.SOUTH.faceIndex);
			visibilityPipelineBuilder.withShaderDefine("WEST_QUAD_LIST", EDhDirection.WEST.faceIndex);
			visibilityPipelineBuilder.withShaderDefine("EAST_QUAD_LIST", EDhDirection.EAST.faceIndex);
			visibilityPipelineBuilder.withShaderDefine("MODEL_QUAD_LIST", BufferQuadGroup.MODEL_QUAD_LIST_INDEX);
			
			visibilityPipelineBuilder.withVertexMode(RenderPipelineBuilderWrapper.EDhVertexMode.POINTS);
		}
		this.visibilityPipeline = visibilityPipelineBuilder.build();
		
		this.depthLevelTextures[0] = BlazeDhMetaRenderer.INSTANCE.dhDepthTextureWrapper;
		for (int level = 1; level < MAX_DEPTH_LEVEL_COUNT; level++)
		{
			this.depthLevelTextures[level] = BlazeTextureWrapper.createFloat("DhOcclusionDepthLevel" + level);
		}
	}
	
	/** remade at the new size when F3 next asks */
	private void closeVisibleQuadCountRead()
	{
		if (this.visibleQuadCountReadBuffer != null)
		{
			this.visibleQuadCountReadBuffer.close();
			this.visibleQuadCountReadBuffer = null;
		}
		this.visibleQuadCountReadPending = false;

		#if MC_VER > MC_26_3_0
		if (this.visibleQuadCountFence != null)
		{
			this.visibleQuadCountFence.close();
			this.visibleQuadCountFence = null;
		}
		#endif
	}

	@Override
	protected void createGpuSlots(int slotCapacity)
	{
		if (this.groupTableBuffer != null)
		{
			this.groupTableBuffer.close();
		}
		int groupTableUsage = GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER
			| GpuBuffer.USAGE_COPY_DST;
		this.groupTableBuffer = GPU_DEVICE.createBuffer(() -> "distantHorizons:OcclusionGroupTable", groupTableUsage, (long) slotCapacity * TABLE_SLOT_BYTES);

		long commandBufferSize = (long) this.commandRowCount * COMMAND_TEXTURE_WIDTH * Integer.BYTES;
		this.visibleCommandTexture.tryCreateOrResize(COMMAND_TEXTURE_WIDTH, this.commandRowCount);
		int visibleCommandUsage = GpuBuffer.USAGE_INDIRECT_PARAMETERS
			| GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER
			| GpuBuffer.USAGE_COPY_DST;
		for (int i = 0; i < this.visibleCommandBuffers.length; i++)
		{
			if (this.visibleCommandBuffers[i] != null)
			{
				this.visibleCommandBuffers[i].close();
			}
			this.visibleCommandBuffers[i] = GPU_DEVICE.createBuffer(() -> "distantHorizons:OcclusionVisibleCommands", visibleCommandUsage, commandBufferSize);
		}
		
		this.newlyVisibleCommandTexture.tryCreateOrResize(COMMAND_TEXTURE_WIDTH, this.commandRowCount);
		if (this.newlyVisibleCommandBuffer != null)
		{
			this.newlyVisibleCommandBuffer.close();
		}
		int newlyVisibleCommandUsage = GpuBuffer.USAGE_INDIRECT_PARAMETERS
			| GpuBuffer.USAGE_COPY_DST;
		this.newlyVisibleCommandBuffer = GPU_DEVICE.createBuffer(() -> "distantHorizons:OcclusionNewlyVisibleCommands", newlyVisibleCommandUsage, commandBufferSize);
		
		this.closeVisibleQuadCountRead();
	}
	
	@Override
	protected void closeGpuSlots()
	{
		this.groupTableBuffer.close();
		this.groupTableBuffer = null;

		this.visibleCommandTexture.close();
		for (int i = 0; i < this.visibleCommandBuffers.length; i++)
		{
			this.visibleCommandBuffers[i].close();
			this.visibleCommandBuffers[i] = null;
		}

		this.newlyVisibleCommandTexture.close();
		this.newlyVisibleCommandBuffer.close();
		this.newlyVisibleCommandBuffer = null;

		this.closeVisibleQuadCountRead();
	}

	//endregion
	
	
	
	//=======//
	// slots //
	//=======//
	//region
	
	@Override
	protected void uploadGroupTable(int slot, ByteBuffer table) { COMMAND_ENCODER.writeToBuffer(this.groupTableBuffer.slice((long) slot * TABLE_SLOT_BYTES, TABLE_SLOT_BYTES), table); }

	@Override
	protected void uploadAllVisibleCommands(int slot, ByteBuffer commands)
	{
		// last frame's commands
		int previousIndex = this.frameIndex % 2;
		COMMAND_ENCODER.writeToBuffer(this.visibleCommandBuffers[previousIndex].slice((long) slot * SLOT_COMMAND_BYTES, SLOT_COMMAND_BYTES), commands);
	}

	//endregion
	
	
	
	//=========//
	// getters //
	//=========//
	//region
	
	@Override
	protected boolean isSupported()
	{
		DeviceFeatures deviceFeatures = GPU_DEVICE.getDeviceInfo().features();
		return deviceFeatures.drawIndirect()
			&& deviceFeatures.multiDrawIndirect();
	}
	
	/** the groups visible last frame */
	public GpuBufferSlice getVisibleLastFrameCommands(int firstCommand, int commandCount) { return this.visibleCommandBuffers[this.frameIndex % 2].slice((long) firstCommand * COMMAND_BYTES, (long) commandCount * COMMAND_BYTES); }
	/** the groups visible now that weren't visible last frame */
	public GpuBufferSlice getNewlyVisibleCommands(int firstCommand, int commandCount) { return this.newlyVisibleCommandBuffer.slice((long) firstCommand * COMMAND_BYTES, (long) commandCount * COMMAND_BYTES); }
	/** the groups the test found visible this frame */
	public GpuBufferSlice getVisibleCommands(int firstCommand, int commandCount) { return this.visibleCommandBuffers[(this.frameIndex + 1) % 2].slice((long) firstCommand * COMMAND_BYTES, (long) commandCount * COMMAND_BYTES); }
	
	//endregion
	
	
	
	//======//
	// test //
	//======//
	//region
	
	private void buildDepthLevels()
	{
		int levelWidth = this.depthLevelTextures[0].getWidth();
		int levelHeight = this.depthLevelTextures[0].getHeight();
		this.depthLevelCount = 1;
		while ((levelWidth > 1 || levelHeight > 1)
			&& this.depthLevelCount < MAX_DEPTH_LEVEL_COUNT)
		{
			// rounded up for odd sizes
			levelWidth = (levelWidth + 1) / 2;
			levelHeight = (levelHeight + 1) / 2;
			
			BlazeTextureWrapper levelTexture = this.depthLevelTextures[this.depthLevelCount];
			levelTexture.tryCreateOrResize(levelWidth, levelHeight);
			try (RenderPassWrapper renderPassWrapper = new RenderPassWrapper(this::getDepthLevelPassName, new IDhBlazeTexture[] { levelTexture }))
			{
				renderPassWrapper.bindTexture("uPreviousLevel", this.depthLevelTextures[this.depthLevelCount - 1]);
				renderPassWrapper.setVertexBuffer(this.screenVertexBuffer);
				renderPassWrapper.setPipeline(this.depthLevelPipeline);
				renderPassWrapper.draw(4);
			}
			
			this.depthLevelCount++;
		}
	}
	private String getDepthLevelPassName() { return "distantHorizons:OcclusionDepthLevel"; }
	
	/** only while F3 shows the count */
	private void tryReadVisibleQuadCount(int usedRowCount)
	{
		#if MC_VER > MC_26_3_0
		// the read finishes on a later frame
		if (this.visibleQuadCountReadPending
			&& this.visibleQuadCountFence.awaitCompletion(/*timeout*/ 0))
		{
			this.visibleQuadCountFence.close();
			this.visibleQuadCountFence = null;
			try (GpuBufferSlice.MappedView mappedView = this.visibleQuadCountReadBuffer.map(true, false))
			{
				IntBuffer commands = mappedView.data().order(ByteOrder.nativeOrder()).asIntBuffer();
				RenderBufferHandler.occlusionVisibleQuadCount = countVisibleQuads(commands, this.visibleQuadCountSlots);
			}
			this.visibleQuadCountReadPending = false;
		}
		#endif

		if (!RenderBufferHandler.occlusionVisibleQuadCountRequested
			|| this.visibleQuadCountReadPending)
		{
			return;
		}
		RenderBufferHandler.occlusionVisibleQuadCountRequested = false;
		this.visibleQuadCountReadPending = true;
		
		if (this.visibleQuadCountReadBuffer == null)
		{
			long commandBufferSize = (long) this.commandRowCount * COMMAND_TEXTURE_WIDTH * Integer.BYTES;
			int usage = GpuBuffer.USAGE_MAP_READ
				| GpuBuffer.USAGE_COPY_DST;
			this.visibleQuadCountReadBuffer = GPU_DEVICE.createBuffer(() -> "distantHorizons:OcclusionVisibleQuadCountRead", usage, commandBufferSize);
		}
		
		GpuBuffer readBuffer = this.visibleQuadCountReadBuffer;
		int[] drawnSlots = this.drawnSlots.toIntArray();
		#if MC_VER <= MC_26_3_0
		COMMAND_ENCODER.copyTextureToBuffer(this.visibleCommandTexture.getTexture(), readBuffer, /*offset*/ 0, () ->
		{
			// closed if the slots grew in the meantime
			if (readBuffer.isClosed())
			{
				return;
			}
			
			try (GpuBufferSlice.MappedView mappedView = readBuffer.map(true, false))
			{
				IntBuffer commands = mappedView.data().order(ByteOrder.nativeOrder()).asIntBuffer();
				RenderBufferHandler.occlusionVisibleQuadCount = countVisibleQuads(commands, drawnSlots);
			}
			this.visibleQuadCountReadPending = false;
		}, /*mipLevel*/ 0, 0, 0, COMMAND_TEXTURE_WIDTH, usedRowCount);
		#else
		COMMAND_ENCODER.copyTextureToBuffer(this.visibleCommandTexture.getTexture(), readBuffer, /*offset*/ 0, /*mipLevel*/ 0, 0, 0, COMMAND_TEXTURE_WIDTH, usedRowCount);
		this.visibleQuadCountFence = COMMAND_ENCODER.createFence();
		this.visibleQuadCountSlots = drawnSlots;
		#endif
	}
	
	/** call after the opaque terrain is drawn */
	public void runTest(BlazeUniformBufferWrapper vertSharedUniforms, BlazeUniformBufferWrapper fragUniforms)
	{
		this.tryInit();
		if (this.usedSlotCount == 0)
		{
			return;
		}
		
		this.buildDepthLevels();
		
		this.occlusionUniformBufferWrapper
			.putInt(this.depthLevelCount) // uDepthLevelCount
			.putInt(this.commandRowCount) // uCommandRowCount
			.finishAndUpload();
		
		int previousIndex = this.frameIndex % 2;
		int nextIndex = (this.frameIndex + 1) % 2;
		try (RenderPassWrapper renderPassWrapper = new RenderPassWrapper(this::getVisibilityPassName, new IDhBlazeTexture[] { this.visibleCommandTexture, this.newlyVisibleCommandTexture }))
		{
			renderPassWrapper.setUniform("uGroupTable", this.groupTableBuffer);
			renderPassWrapper.setUniform("uPreviousVisibleCommands", this.visibleCommandBuffers[previousIndex]);
			for (int level = 0; level < MAX_DEPTH_LEVEL_COUNT; level++)
			{
				// unused levels still need a texture
				renderPassWrapper.bindTexture("uDepthLevel" + level, this.depthLevelTextures[Math.min(level, this.depthLevelCount - 1)]);
			}
			
			renderPassWrapper.setUniform("vertSharedUniformBlock", vertSharedUniforms);
			renderPassWrapper.setUniform("fragUniformBlock", fragUniforms);
			renderPassWrapper.setUniform("occlusionUniformBlock", this.occlusionUniformBufferWrapper);
			
			renderPassWrapper.setPipeline(this.visibilityPipeline);
			// one point per command int
			renderPassWrapper.draw(this.usedSlotCount * SLOT_COMMAND_INTS);
		}
		
		int usedRowCount = MathUtil.ceilDiv(this.usedSlotCount * SLOT_COMMAND_INTS, COMMAND_TEXTURE_WIDTH);
		#if MC_VER <= MC_26_3_0
		COMMAND_ENCODER.copyTextureToBuffer(
			this.visibleCommandTexture.getTexture(), this.visibleCommandBuffers[nextIndex], /*offset*/ 0, () -> { },
			/*mipLevel*/ 0, 0, 0, COMMAND_TEXTURE_WIDTH, usedRowCount);
		COMMAND_ENCODER.copyTextureToBuffer(
			this.newlyVisibleCommandTexture.getTexture(), this.newlyVisibleCommandBuffer, /*offset*/ 0, () -> { },
			/*mipLevel*/ 0, 0, 0, COMMAND_TEXTURE_WIDTH, usedRowCount);
		#else
		COMMAND_ENCODER.copyTextureToBuffer(
			this.visibleCommandTexture.getTexture(), this.visibleCommandBuffers[nextIndex], /*offset*/ 0,
			/*mipLevel*/ 0, 0, 0, COMMAND_TEXTURE_WIDTH, usedRowCount);
		COMMAND_ENCODER.copyTextureToBuffer(
			this.newlyVisibleCommandTexture.getTexture(), this.newlyVisibleCommandBuffer, /*offset*/ 0,
			/*mipLevel*/ 0, 0, 0, COMMAND_TEXTURE_WIDTH, usedRowCount);
		#endif
		
		this.tryReadVisibleQuadCount(usedRowCount);
	}
	private String getVisibilityPassName() { return "distantHorizons:OcclusionVisibility"; }
	
	//endregion
	
	
	
}
#endif
