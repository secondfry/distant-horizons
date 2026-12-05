package com.seibel.distanthorizons.common.render.blaze;

#if MC_VER <= MC_26_2_0
public class BlazeOcclusionCuller {}

#else

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.DeviceFeatures;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import com.seibel.distanthorizons.api.objects.math.DhApiVec3i;
import com.seibel.distanthorizons.api.objects.util.IDhApiReadOnlyList;
import com.seibel.distanthorizons.common.render.blaze.util.BlazePostProcessUtil;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPassWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPipelineBuilderWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.buffer.BlazeVertexBufferWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.IDhBlazeTexture;
import com.seibel.distanthorizons.common.render.blaze.wrappers.uniform.BlazeUniformBufferWrapper;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.BufferQuadGroup;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.render.RenderBufferHandler;
import it.unimi.dsi.fastutil.ints.IntArrayList;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;

/** Skips groups of LOD quads the camera can't see. */
public class BlazeOcclusionCuller
{
	private static final GpuDevice GPU_DEVICE = RenderSystem.getDevice();
	private static final CommandEncoder COMMAND_ENCODER = GPU_DEVICE.createCommandEncoder();
	
	public static final BlazeOcclusionCuller INSTANCE = new BlazeOcclusionCuller();
	
	/** 7 quad lists times 4 tiles */
	public static final int GROUPS_PER_SLOT = 28;
	
	/** doubled whenever every slot is used */
	private static final int INITIAL_SLOT_CAPACITY = 1024;
	/** keeps the textures under the max width */
	private static final int MAX_SLOT_CAPACITY = 65536;
	/** the widest texture every GPU supports */
	private static final int MAX_TEXTURE_WIDTH = 4096;
	
	/** box min and first quad, box max and quad count, section corner and quad list */
	private static final int TABLE_TEXELS_PER_GROUP = 3;
	private static final int TABLE_TEXELS_PER_SLOT = GROUPS_PER_SLOT * TABLE_TEXELS_PER_GROUP;
	private static final int TABLE_SLOTS_PER_ROW = MAX_TEXTURE_WIDTH / TABLE_TEXELS_PER_SLOT;
	
	private static final int SLOT_COMMAND_BYTES = GROUPS_PER_SLOT * RenderPass.INDIRECT_INDEXED_DRAW_SIZE;
	/** index count, instance count, first index, vertex offset, first instance */
	private static final int INTS_PER_COMMAND = RenderPass.INDIRECT_INDEXED_DRAW_SIZE / Integer.BYTES;
	private static final int SLOT_COMMAND_INTS = GROUPS_PER_SLOT * INTS_PER_COMMAND;
	private static final int COMMAND_SLOTS_PER_ROW = MAX_TEXTURE_WIDTH / SLOT_COMMAND_INTS;
	
	/** enough for screens up to 8192 pixels wide */
	private static final int MAX_DEPTH_LEVEL_COUNT = 12;
	
	
	private boolean init = false;
	private RenderPipeline depthLevelPipeline;
	private GpuBuffer screenVertexBuffer;
	private RenderPipeline visibilityPipeline;
	private final BlazeUniformBufferWrapper occlusionUniformBufferWrapper = new BlazeUniformBufferWrapper("occlusionUniformBlock");
	
	
	private int slotCapacity = 0;
	private BlazeVertexBufferWrapper[] slotOwners = new BlazeVertexBufferWrapper[0];
	private final IntArrayList freeSlots = new IntArrayList();
	/** slots past this haven't been used yet */
	private int usedSlotCount = 0;
	/** the slots of the buffers drawn this frame */
	private final IntArrayList drawnSlots = new IntArrayList();
	private long drawnQuadCount = 0;
	
	private final BlazeTextureWrapper groupTableTexture = BlazeTextureWrapper.createSignedInt4("DhOcclusionGroupTable");
	private final ByteBuffer slotTableBuffer = ByteBuffer.allocateDirect(TABLE_TEXELS_PER_SLOT * 4 * Integer.BYTES).order(ByteOrder.nativeOrder());
	
	/** picks which visible commands are last frame's */
	private int frameIndex = 0;
	private int commandRowCount = 0;
	/** copied into the draw buffers after each test */
	private final BlazeTextureWrapper[] visibleCommandTextures = { BlazeTextureWrapper.createUnsignedInt("DhOcclusionVisibleCommands0"), BlazeTextureWrapper.createUnsignedInt("DhOcclusionVisibleCommands1") };
	private final GpuBuffer[] visibleCommandBuffers = new GpuBuffer[2];
	private final BlazeTextureWrapper newlyVisibleCommandTexture = BlazeTextureWrapper.createUnsignedInt("DhOcclusionNewlyVisibleCommands");
	private GpuBuffer newlyVisibleCommandBuffer = null;
	private final ByteBuffer slotCommandsBuffer = ByteBuffer.allocateDirect(SLOT_COMMAND_BYTES).order(ByteOrder.nativeOrder());
	private GpuBuffer visibleQuadCountReadBuffer = null;
	private boolean visibleQuadCountReadPending = false;
	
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
			
			visibilityPipelineBuilder.withSampler("uGroupTable");
			visibilityPipelineBuilder.withSampler("uPreviousVisibleCommands");
			for (int level = 0; level < MAX_DEPTH_LEVEL_COUNT; level++)
			{
				visibilityPipelineBuilder.withSampler("uDepthLevel" + level);
			}
			
			visibilityPipelineBuilder.withUniformBuffer("vertSharedUniformBlock");
			visibilityPipelineBuilder.withUniformBuffer("fragUniformBlock");
			visibilityPipelineBuilder.withUniformBuffer("occlusionUniformBlock");
			
			visibilityPipelineBuilder.withShaderDefine("TABLE_TEXELS_PER_GROUP", TABLE_TEXELS_PER_GROUP);
			visibilityPipelineBuilder.withShaderDefine("TABLE_TEXTURE_WIDTH", TABLE_SLOTS_PER_ROW * TABLE_TEXELS_PER_SLOT);
			visibilityPipelineBuilder.withShaderDefine("INTS_PER_COMMAND", INTS_PER_COMMAND);
			visibilityPipelineBuilder.withShaderDefine("COMMAND_TEXTURE_WIDTH", COMMAND_SLOTS_PER_ROW * SLOT_COMMAND_INTS);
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
	
	/** every buffer gets a new slot */
	private void createSlots(int slotCapacity)
	{
		for (BlazeVertexBufferWrapper owner : this.slotOwners)
		{
			if (owner != null)
			{
				owner.occlusionSlot = -1;
			}
		}
		
		this.slotCapacity = slotCapacity;
		this.slotOwners = new BlazeVertexBufferWrapper[slotCapacity];
		this.freeSlots.clear();
		this.usedSlotCount = 0;
		
		int tableRowCount = (slotCapacity + TABLE_SLOTS_PER_ROW - 1) / TABLE_SLOTS_PER_ROW;
		this.groupTableTexture.tryCreateOrResize(TABLE_SLOTS_PER_ROW * TABLE_TEXELS_PER_SLOT, tableRowCount);
		
		this.commandRowCount = (slotCapacity + COMMAND_SLOTS_PER_ROW - 1) / COMMAND_SLOTS_PER_ROW;
		long commandBufferSize = (long) this.commandRowCount * COMMAND_SLOTS_PER_ROW * SLOT_COMMAND_BYTES;
		for (int i = 0; i < 2; i++)
		{
			this.visibleCommandTextures[i].tryCreateOrResize(COMMAND_SLOTS_PER_ROW * SLOT_COMMAND_INTS, this.commandRowCount);
			
			if (this.visibleCommandBuffers[i] != null)
			{
				this.visibleCommandBuffers[i].close();
			}
			this.visibleCommandBuffers[i] = GPU_DEVICE.createBuffer(() -> "distantHorizons:OcclusionVisibleCommands", GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_COPY_DST, commandBufferSize);
		}
		
		this.newlyVisibleCommandTexture.tryCreateOrResize(COMMAND_SLOTS_PER_ROW * SLOT_COMMAND_INTS, this.commandRowCount);
		if (this.newlyVisibleCommandBuffer != null)
		{
			this.newlyVisibleCommandBuffer.close();
		}
		this.newlyVisibleCommandBuffer = GPU_DEVICE.createBuffer(() -> "distantHorizons:OcclusionNewlyVisibleCommands", GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_COPY_DST, commandBufferSize);
		
		// remade at the new size when F3 next asks
		if (this.visibleQuadCountReadBuffer != null)
		{
			this.visibleQuadCountReadBuffer.close();
			this.visibleQuadCountReadBuffer = null;
		}
		this.visibleQuadCountReadPending = false;
	}
	
	//endregion
	
	
	
	//=======//
	// slots //
	//=======//
	//region
	
	private void writeGroupTable(int slot, ArrayList<BufferQuadGroup> quadGroups, DhApiVec3i sectionCorner)
	{
		ByteBuffer table = this.slotTableBuffer;
		table.clear();
		for (int groupIndex = 0; groupIndex < quadGroups.size(); groupIndex++)
		{
			BufferQuadGroup group = quadGroups.get(groupIndex);
			// grown by a block for sub-block offsets
			table.putInt(group.minX - 1).putInt(group.minY - 1).putInt(group.minZ - 1).putInt(group.firstQuad);
			table.putInt(group.maxX + 1).putInt(group.maxY + 1).putInt(group.maxZ + 1).putInt(group.quadCount);
			table.putInt(sectionCorner.x).putInt(sectionCorner.y).putInt(sectionCorner.z).putInt(group.quadListIndex);
		}
		// unused groups have no quads
		while (table.hasRemaining())
		{
			table.putInt(0);
		}
		table.flip();
		
		this.groupTableTexture.writeToTexture(
			table,
			(slot % TABLE_SLOTS_PER_ROW) * TABLE_TEXELS_PER_SLOT, slot / TABLE_SLOTS_PER_ROW,
			/*mipLevel*/ 0,
			TABLE_TEXELS_PER_SLOT, 1);
	}
	
	/** new slots draw every group until they're tested */
	private void writeAllVisibleCommands(int slot, ArrayList<BufferQuadGroup> quadGroups)
	{
		ByteBuffer commands = this.slotCommandsBuffer;
		commands.clear();
		for (int groupIndex = 0; groupIndex < quadGroups.size(); groupIndex++)
		{
			BufferQuadGroup group = quadGroups.get(groupIndex);
			// index count, instance count, first index, vertex offset, first instance
			commands.putInt(group.quadCount * 6).putInt(1).putInt(group.firstQuad * 6).putInt(0).putInt(0);
		}
		// unused groups draw nothing
		while (commands.hasRemaining())
		{
			commands.putInt(0);
		}
		commands.flip();
		
		// last frame's commands
		int previousIndex = this.frameIndex % 2;
		this.visibleCommandTextures[previousIndex].writeToTexture(
			commands,
			(slot % COMMAND_SLOTS_PER_ROW) * SLOT_COMMAND_INTS, slot / COMMAND_SLOTS_PER_ROW,
			/*mipLevel*/ 0,
			SLOT_COMMAND_INTS, 1);
		commands.rewind();
		COMMAND_ENCODER.writeToBuffer(this.visibleCommandBuffers[previousIndex].slice((long) slot * SLOT_COMMAND_BYTES, SLOT_COMMAND_BYTES), commands);
	}
	
	/** returns -1 if every slot is used */
	private int tryCreateSlot(BlazeVertexBufferWrapper owner, ArrayList<BufferQuadGroup> quadGroups, DhApiVec3i sectionCorner)
	{
		int slot;
		if (!this.freeSlots.isEmpty())
		{
			slot = this.freeSlots.removeInt(this.freeSlots.size() - 1);
		}
		else if (this.usedSlotCount < this.slotCapacity)
		{
			slot = this.usedSlotCount;
			this.usedSlotCount++;
		}
		else
		{
			return -1;
		}
		
		this.slotOwners[slot] = owner;
		this.writeGroupTable(slot, quadGroups, sectionCorner);
		this.writeAllVisibleCommands(slot, quadGroups);
		return slot;
	}
	
	public void releaseSlot(int slot)
	{
		this.slotOwners[slot] = null;
		this.freeSlots.add(slot);
	}
	
	/** returns false if the slots ran out and can still grow */
	private boolean tryAssignBufferSlots(IDhApiVertexBufferWrapper[] bufferWrappers, ArrayList<ArrayList<BufferQuadGroup>> quadGroupsByBuffer, DhApiVec3i sectionCorner)
	{
		for (int bufferIndex = 0; bufferIndex < bufferWrappers.length; bufferIndex++)
		{
			BlazeVertexBufferWrapper bufferWrapper = (BlazeVertexBufferWrapper) bufferWrappers[bufferIndex];
			if (bufferWrapper == null
				|| !bufferWrapper.uploaded
				|| bufferWrapper.vertexCount == 0
				|| bufferWrapper.vertexGpuBuffer.isClosed())
			{
				continue;
			}
			
			if (bufferWrapper.occlusionSlot == -1)
			{
				bufferWrapper.occlusionSlot = this.tryCreateSlot(bufferWrapper, quadGroupsByBuffer.get(bufferIndex), sectionCorner);
				if (bufferWrapper.occlusionSlot == -1
					&& this.slotCapacity < MAX_SLOT_CAPACITY)
				{
					return false;
				}
			}
			
			if (bufferWrapper.occlusionSlot != -1)
			{
				this.drawnSlots.add(bufferWrapper.occlusionSlot);
				this.drawnQuadCount += bufferWrapper.vertexCount / 4;
			}
		}
		
		return true;
	}
	
	/** returns false if the slots ran out and can still grow */
	private boolean tryAssignSlots(IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> bufferContainers)
	{
		this.drawnSlots.clear();
		this.drawnQuadCount = 0;
		
		for (int containerIndex = 0; containerIndex < bufferContainers.size(); containerIndex++)
		{
			LodBufferContainer bufferContainer = (LodBufferContainer) bufferContainers.get(containerIndex);
			DhApiVec3i sectionCorner = bufferContainer.getMinCornerBlockPos();
			if (!this.tryAssignBufferSlots(bufferContainer.getVboOpaqueWrappers(), bufferContainer.opaqueQuadGroupsByBuffer, sectionCorner)
				|| !this.tryAssignBufferSlots(bufferContainer.getVboTransparentWrappers(), bufferContainer.transparentQuadGroupsByBuffer, sectionCorner)
				|| !this.tryAssignBufferSlots(bufferContainer.getVboWithoutSsaoWrappers(), bufferContainer.withoutSsaoQuadGroupsByBuffer, sectionCorner))
			{
				return false;
			}
		}
		
		RenderBufferHandler.occlusionTotalQuadCount = this.drawnQuadCount;
		return true;
	}
	
	/** call before the terrain is drawn */
	public void prepareFrame(IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> bufferContainers)
	{
		if (this.slotCapacity == 0)
		{
			this.createSlots(INITIAL_SLOT_CAPACITY);
		}
		this.frameIndex++;
		
		while (!this.tryAssignSlots(bufferContainers))
		{
			this.createSlots(this.slotCapacity * 2);
		}
	}
	
	//endregion
	
	
	
	//=========//
	// getters //
	//=========//
	//region
	
	public boolean isEnabled()
	{
		DeviceFeatures deviceFeatures = GPU_DEVICE.getDeviceInfo().features();
		return Config.Client.Advanced.Graphics.Experimental.occlusionCulling.get()
			&& deviceFeatures.drawIndirect()
			&& deviceFeatures.multiDrawIndirect();
	}
	
	/** the groups visible last frame */
	public GpuBufferSlice getVisibleLastFrameCommands(int slot) { return this.visibleCommandBuffers[this.frameIndex % 2].slice((long) slot * SLOT_COMMAND_BYTES, SLOT_COMMAND_BYTES); }
	/** the groups visible now that weren't visible last frame */
	public GpuBufferSlice getNewlyVisibleCommands(int slot) { return this.newlyVisibleCommandBuffer.slice((long) slot * SLOT_COMMAND_BYTES, SLOT_COMMAND_BYTES); }
	/** the groups the test found visible this frame */
	public GpuBufferSlice getVisibleCommands(int slot) { return this.visibleCommandBuffers[(this.frameIndex + 1) % 2].slice((long) slot * SLOT_COMMAND_BYTES, SLOT_COMMAND_BYTES); }
	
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
	private void tryReadVisibleQuadCount(int visibleIndex, int usedRowCount)
	{
		if (!RenderBufferHandler.occlusionVisibleQuadCountRequested
			|| this.visibleQuadCountReadPending)
		{
			return;
		}
		RenderBufferHandler.occlusionVisibleQuadCountRequested = false;
		this.visibleQuadCountReadPending = true;
		
		if (this.visibleQuadCountReadBuffer == null)
		{
			long commandBufferSize = (long) this.commandRowCount * COMMAND_SLOTS_PER_ROW * SLOT_COMMAND_BYTES;
			this.visibleQuadCountReadBuffer = GPU_DEVICE.createBuffer(() -> "distantHorizons:OcclusionVisibleQuadCountRead", GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, commandBufferSize);
		}
		
		GpuBuffer readBuffer = this.visibleQuadCountReadBuffer;
		int[] drawnSlots = this.drawnSlots.toIntArray();
		COMMAND_ENCODER.copyTextureToBuffer(this.visibleCommandTextures[visibleIndex].getTexture(), readBuffer, /*offset*/ 0, () ->
		{
			// closed if the slots grew in the meantime
			if (readBuffer.isClosed())
			{
				return;
			}
			
			long visibleQuadCount = 0;
			try (GpuBufferSlice.MappedView mappedView = readBuffer.map(true, false))
			{
				IntBuffer commands = mappedView.data().order(ByteOrder.nativeOrder()).asIntBuffer();
				for (int slot : drawnSlots)
				{
					for (int command = slot * GROUPS_PER_SLOT; command < (slot + 1) * GROUPS_PER_SLOT; command++)
					{
						// index count times instance count
						visibleQuadCount += (long) commands.get(command * INTS_PER_COMMAND) * commands.get(command * INTS_PER_COMMAND + 1) / 6;
					}
				}
			}
			RenderBufferHandler.occlusionVisibleQuadCount = visibleQuadCount;
			this.visibleQuadCountReadPending = false;
		}, /*mipLevel*/ 0, 0, 0, COMMAND_SLOTS_PER_ROW * SLOT_COMMAND_INTS, usedRowCount);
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
		try (RenderPassWrapper renderPassWrapper = new RenderPassWrapper(this::getVisibilityPassName, new IDhBlazeTexture[] { this.visibleCommandTextures[nextIndex], this.newlyVisibleCommandTexture }))
		{
			renderPassWrapper.bindTexture("uGroupTable", this.groupTableTexture);
			renderPassWrapper.bindTexture("uPreviousVisibleCommands", this.visibleCommandTextures[previousIndex]);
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
		
		int usedRowCount = (this.usedSlotCount + COMMAND_SLOTS_PER_ROW - 1) / COMMAND_SLOTS_PER_ROW;
		COMMAND_ENCODER.copyTextureToBuffer(
			this.visibleCommandTextures[nextIndex].getTexture(), this.visibleCommandBuffers[nextIndex], /*offset*/ 0, () -> { },
			/*mipLevel*/ 0, 0, 0, COMMAND_SLOTS_PER_ROW * SLOT_COMMAND_INTS, usedRowCount);
		COMMAND_ENCODER.copyTextureToBuffer(
			this.newlyVisibleCommandTexture.getTexture(), this.newlyVisibleCommandBuffer, /*offset*/ 0, () -> { },
			/*mipLevel*/ 0, 0, 0, COMMAND_SLOTS_PER_ROW * SLOT_COMMAND_INTS, usedRowCount);
		
		this.tryReadVisibleQuadCount(nextIndex, usedRowCount);
	}
	private String getVisibilityPassName() { return "distantHorizons:OcclusionVisibility"; }
	
	//endregion
	
	
	
}
#endif
