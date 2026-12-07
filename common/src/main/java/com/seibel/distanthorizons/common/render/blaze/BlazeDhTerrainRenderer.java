package com.seibel.distanthorizons.common.render.blaze;

#if MC_VER <= MC_1_21_10
public class BlazeDhTerrainRenderer {}

#else

#if MC_VER <= MC_26_2_0
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
#else
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
#endif

#if MC_VER <= MC_26_2_0
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.pipeline.RenderPipeline;
#elif MC_VER <= MC_26_3_0
import com.mojang.renderpearl.api.vertex.VertexFormat;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
#else
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.pipeline.RenderPipeline;
#endif

import com.seibel.distanthorizons.api.enums.config.EDhApiDepthDirection;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainRenderPass;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeBufferRenderEvent;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiBeforeRenderPassEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiRenderParam;
import com.seibel.distanthorizons.api.objects.math.DhApiVec3i;
import com.seibel.distanthorizons.api.objects.util.IDhApiReadOnlyList;
import com.seibel.distanthorizons.common.render.blaze.util.BlazeDhVertexFormatUtil;
import com.seibel.distanthorizons.common.render.blaze.wrappers.BlazeVertexFormatBuilder;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPassWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.RenderPipelineBuilderWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeBlockTextureAtlas;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureViewWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.uniform.BlazeLodUniformBufferWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.buffer.BlazeRegionVertexAllocator;
import com.seibel.distanthorizons.common.render.blaze.wrappers.buffer.BlazeVertexBufferWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.uniform.BlazeUniformBufferWrapper;
import com.seibel.distanthorizons.common.wrappers.misc.LightMapWrapper;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.render.DhApiRenderProxy;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.render.renderer.OcclusionRegion;
import com.seibel.distanthorizons.core.render.renderer.RegionVertexBuffer;
import com.seibel.distanthorizons.core.util.RenderUtil;
import com.seibel.distanthorizons.core.util.math.DhVec3d;
import com.seibel.distanthorizons.core.util.math.DhVec3f;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IProfilerWrapper;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.IDhApiTerrainRenderer;
import com.seibel.distanthorizons.coreapi.DependencyInjection.ApiEventInjector;

import java.util.ArrayList;

/** Renders rendering DH's LOD terrain. */
public class BlazeDhTerrainRenderer implements IDhApiTerrainRenderer
{
	public static final DhLogger LOGGER = new DhLoggerBuilder().build();
	
	private static final GpuDevice GPU_DEVICE = RenderSystem.getDevice();
	private static final CommandEncoder COMMAND_ENCODER = GPU_DEVICE.createCommandEncoder();
	
	public static final BlazeDhTerrainRenderer INSTANCE = new BlazeDhTerrainRenderer();
	
	private static final DhVec3f MODEL_POS = new DhVec3f();
	/** single event object used to reduce GC pressure */
	private static final DhApiBeforeBufferRenderEvent.EventParam BEFORE_BUFFER_RENDER_EVENT_PARAM = new DhApiBeforeBufferRenderEvent.EventParam();
	
	
	private RenderPipeline opaquePipeline;
	private RenderPipeline transparentPipeline;
	private AbstractDhApiRenderDefinition currentRenderDef = null;
	
	private final BlazeUniformBufferWrapper fragUniformBufferWrapper = new BlazeUniformBufferWrapper("fragUniformBlock");
	private final BlazeUniformBufferWrapper vertSharedUniformBufferWrapper = new BlazeUniformBufferWrapper("vertSharedUniformBlock");
	
	/** used for TAA jitter, the 8 represents how many jitter points are available */
	private int frameIndexMod8 = 0;
	
	
	
	//=============//
	// constructor //
	//=============//
	//region
	
	private BlazeDhTerrainRenderer() { }
	
	private void tryInit(RenderParam renderEventParam)
	{
		if (this.currentRenderDef != null
			&& this.currentRenderDef.equals(renderEventParam.renderDefinition))
		{
			return;
		}
		this.currentRenderDef = renderEventParam.renderDefinition;
		
		
		
		RenderPipelineBuilderWrapper opaquePipelineBuilder = new RenderPipelineBuilderWrapper();
		RenderPipelineBuilderWrapper translucentPipelineBuilder = new RenderPipelineBuilderWrapper();
		
		// apply shared options to both pipelines
		for (int i = 0; i < 2; i++)
		{
			RenderPipelineBuilderWrapper pipelineBuilder = (i == 0) 
				? opaquePipelineBuilder 
				: translucentPipelineBuilder;
			
			pipelineBuilder.withFaceCulling(true);
			pipelineBuilder.withDepthWrite(true);
			if (this.currentRenderDef.getDepthDirection() == EDhApiDepthDirection.FORWARD_Z)
			{
				pipelineBuilder.withDepthTest(RenderPipelineBuilderWrapper.EDhDepthTest.LESS);
			}
			else
			{
				pipelineBuilder.withDepthTest(RenderPipelineBuilderWrapper.EDhDepthTest.GREATER);
			}
			pipelineBuilder.withColorWrite(true);
			pipelineBuilder.withPolygonMode(RenderPipelineBuilderWrapper.EDhPolygonMode.FILL);
			
			pipelineBuilder.withSampler("uLightMap");
			pipelineBuilder.withSampler("uBlockAtlas");
			
			pipelineBuilder.withVertexShader("terrain/blaze/vert");
			pipelineBuilder.withFragmentShader("terrain/blaze/frag");
			
			pipelineBuilder.withUniformBuffer("vertUniqueUniformBlock");
			pipelineBuilder.withUniformBuffer("vertSharedUniformBlock");
			pipelineBuilder.withUniformBuffer("fragUniformBlock");
			
			VertexFormat vertexFormat = new BlazeVertexFormatBuilder()
				.add("vPositionAndMeta", BlazeDhVertexFormatUtil.SHORT_XYZ_POS_AND_W_META)
				.add("vColor", BlazeDhVertexFormatUtil.RGBA_UBYTE_COLOR)
				.add("materialNormalTile", BlazeDhVertexFormatUtil.MATERIAL_NORMAL_TILE)
				.add("offsetData", BlazeDhVertexFormatUtil.OFFSET_DATA)
				.add("uvNormal", BlazeDhVertexFormatUtil.UV_NORMAL)
				.build();
			pipelineBuilder.withVertexFormat(vertexFormat);
			
			pipelineBuilder.withVertexMode(RenderPipelineBuilderWrapper.EDhVertexMode.TRIANGLES);
		}
		
		// opaque
		{
			opaquePipelineBuilder.withName("opaque_terrain");
			opaquePipelineBuilder.withoutBlend();
			this.opaquePipeline = opaquePipelineBuilder.build();
		}
		
		// transparent
		{
			translucentPipelineBuilder.withName("transparent_terrain");
			// TRANSLUCENT = new BlendFunction(SourceFactor.SRC_ALPHA, DestFactor.ONE_MINUS_SRC_ALPHA, SourceFactor.ONE, DestFactor.ONE_MINUS_SRC_ALPHA);
			translucentPipelineBuilder.withBlend(BlendFunction.TRANSLUCENT);
			this.transparentPipeline = translucentPipelineBuilder.build();
		}
	}
	
	//endregion
	
	
	
	//========//
	// render //
	//========//
	//region
	
	private void fireBeforeBufferRenderEvent(RenderParam renderEventParam, IDhApiTerrainBufferContainer bufferContainer)
	{
		DhApiVec3i regionCornerBlockPos = ((LodBufferContainer) bufferContainer).regionCornerBlockPos;
		DhVec3d camPos = renderEventParam.exactCameraPosition;
		MODEL_POS.set(
			(float) (regionCornerBlockPos.x - camPos.x),
			(float) (regionCornerBlockPos.y - camPos.y),
			(float) (regionCornerBlockPos.z - camPos.z));
		BEFORE_BUFFER_RENDER_EVENT_PARAM.update(renderEventParam, MODEL_POS);
		ApiEventInjector.INSTANCE.fireAllEvents(DhApiBeforeBufferRenderEvent.class, BEFORE_BUFFER_RENDER_EVENT_PARAM);
		BEFORE_BUFFER_RENDER_EVENT_PARAM.clearLevelReferences();
	}
	
	/** call after canDraw */
	private static void renderWholeBuffer(RenderPassWrapper renderPassWrapper, BlazeVertexBufferWrapper bufferWrapper)
	{
		RegionVertexBuffer.Range<GpuBuffer> vertexRange = bufferWrapper.getVertexRange();
		renderPassWrapper.setIndexBuffer(bufferWrapper.getIndexGpuBuffer());
		renderPassWrapper.setVertexBuffer(vertexRange.getBuffer());
		renderPassWrapper.drawIndexed(bufferWrapper.indexCount, vertexRange.getFirstVertex());
	}
	
	#if MC_VER >= MC_26_2_0
	private static GpuBufferSlice getCommands(EOcclusionPhase occlusionPhase, int firstCommand, int commandCount)
	{
		if (occlusionPhase == EOcclusionPhase.VISIBLE_LAST_FRAME)
		{
			return BlazeOcclusionCuller.INSTANCE.getVisibleLastFrameCommands(firstCommand, commandCount);
		}
		else if (occlusionPhase == EOcclusionPhase.NEWLY_VISIBLE)
		{
			return BlazeOcclusionCuller.INSTANCE.getNewlyVisibleCommands(firstCommand, commandCount);
		}
		else
		{
			return BlazeOcclusionCuller.INSTANCE.getVisibleCommands(firstCommand, commandCount);
		}
	}
	
	/** one draw per slot */
	private void renderRegion(RenderPassWrapper renderPassWrapper, RenderParam renderEventParam, OcclusionRegion region, EOcclusionPhase occlusionPhase)
	{
		if (region.buffers.isEmpty())
		{
			return;
		}
		
		renderPassWrapper.setUniform("vertUniqueUniformBlock", (BlazeLodUniformBufferWrapper) region.firstContainer.getUniformContainer());
		this.fireBeforeBufferRenderEvent(renderEventParam, region.firstContainer);
		
		// drawn without culling once the slots can't grow
		if (!region.canDrawFromCommands())
		{
			if (occlusionPhase == EOcclusionPhase.NEWLY_VISIBLE)
			{
				return;
			}
			
			for (int i = 0; i < region.buffers.size(); i++)
			{
				BlazeVertexBufferWrapper bufferWrapper = (BlazeVertexBufferWrapper) region.buffers.get(i);
				if (bufferWrapper.canDraw())
				{
					renderWholeBuffer(renderPassWrapper, bufferWrapper);
				}
			}
			return;
		}
		
		renderPassWrapper.setIndexBuffer(((BlazeVertexBufferWrapper) region.largestBuffer).getIndexGpuBuffer());
		renderPassWrapper.setVertexBuffer((GpuBuffer) region.vertexBuffer.getBuffer());
		for (int i = 0; i < region.slots.size(); i++)
		{
			int firstCommand = region.slots.getInt(i) * BlazeOcclusionCuller.GROUPS_PER_SLOT;
			renderPassWrapper.drawIndexedIndirect(getCommands(occlusionPhase, firstCommand, BlazeOcclusionCuller.GROUPS_PER_SLOT), BlazeOcclusionCuller.GROUPS_PER_SLOT);
		}
	}

	/** draws the container's buffers that aren't packed yet */
	private void renderSeparateBuffers(RenderPassWrapper renderPassWrapper, RenderParam renderEventParam, EDhApiTerrainRenderPass renderPass, LodBufferContainer bufferContainer)
	{
		renderPassWrapper.setUniform("vertUniqueUniformBlock", (BlazeLodUniformBufferWrapper) bufferContainer.getUniformContainer());
		this.fireBeforeBufferRenderEvent(renderEventParam, bufferContainer);

		IDhApiVertexBufferWrapper[] bufferWrapperList = (renderPass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO)
			? bufferContainer.getVboWithoutSsaoWrappers()
			: bufferContainer.getVboOpaqueWrappers();
		for (int i = 0; i < bufferWrapperList.length; i++)
		{
			BlazeVertexBufferWrapper bufferWrapper = (BlazeVertexBufferWrapper) bufferWrapperList[i];
			if (bufferWrapper != null
				&& bufferWrapper.canDraw()
				&& !bufferWrapper.getVertexRange().isPacked())
			{
				renderWholeBuffer(renderPassWrapper, bufferWrapper);
			}
		}
	}
	#endif
	
	private void renderBuffers(
		RenderParam renderEventParam,
		EDhApiTerrainRenderPass renderPass,
		IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> bufferContainers,
		EOcclusionPhase occlusionPhase)
	{
		boolean opaquePass = (renderPass != EDhApiTerrainRenderPass.TRANSPARENT);
		
		// create a render pass
		try (RenderPassWrapper renderPassWrapper = new RenderPassWrapper(
			this::getRenderPassName,
			BlazeDhMetaRenderer.INSTANCE.dhColorTextureWrapper,
			BlazeDhMetaRenderer.INSTANCE.dhDepthTextureWrapper)
		)
		{
			LightMapWrapper lightMapWrapper = (LightMapWrapper) renderEventParam.lightmap;
			BlazeTextureViewWrapper lightmapTextureViewWrapper = lightMapWrapper.getTextureViewWrapper();
			renderPassWrapper.bindTexture("uLightMap", lightmapTextureViewWrapper);
			
			BlazeTextureWrapper blockTextureAtlas = BlazeBlockTextureAtlas.INSTANCE.getTextureWrapper();
			renderPassWrapper.bindTexture("uBlockAtlas", blockTextureAtlas);
			DhApiRenderProxy.activeBlazeDhBlockRatioAtlasTextureWrapper = blockTextureAtlas;
			
			// set pipeline
			renderPassWrapper.setPipeline(opaquePass ? this.opaquePipeline : this.transparentPipeline);
			
			// shared uniforms
			renderPassWrapper.setUniform("fragUniformBlock", this.fragUniformBufferWrapper);
			renderPassWrapper.setUniform("vertSharedUniformBlock", this.vertSharedUniformBufferWrapper);
			
			#if MC_VER >= MC_26_2_0
			// culled opaque buffers are drawn a region at a time
			if (opaquePass
				&& occlusionPhase != EOcclusionPhase.NONE
				// the column builder debug filter is per section
				&& !Config.Client.Advanced.Debugging.ColumnBuilderDebugging.columnBuilderDebugEnable.get())
			{
				ArrayList<OcclusionRegion> regions = (renderPass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO)
					? BlazeOcclusionCuller.INSTANCE.drawnWithoutSsaoRegions
					: BlazeOcclusionCuller.INSTANCE.drawnOpaqueRegions;
				for (int i = 0; i < regions.size(); i++)
				{
					this.renderRegion(renderPassWrapper, renderEventParam, regions.get(i), occlusionPhase);
				}

				// buffers that aren't packed yet aren't culled
				if (occlusionPhase != EOcclusionPhase.NEWLY_VISIBLE)
				{
					ArrayList<LodBufferContainer> separateContainers = (renderPass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO)
						? BlazeOcclusionCuller.INSTANCE.separateWithoutSsaoContainers
						: BlazeOcclusionCuller.INSTANCE.separateOpaqueContainers;
					for (int i = 0; i < separateContainers.size(); i++)
					{
						this.renderSeparateBuffers(renderPassWrapper, renderEventParam, renderPass, separateContainers.get(i));
					}
				}
				return;
			}
			#endif
			
			
			
			for (int lodIndex = 0; lodIndex < bufferContainers.size(); lodIndex++)
			{
				// the containers are sorted near to far, transparent LODs need to be drawn far to near
				// so closer transparent LODs don't depth-cull the ones behind them
				int containerIndex = opaquePass ? lodIndex : (bufferContainers.size() - 1 - lodIndex);
				IDhApiTerrainBufferContainer apiBufferContainer = bufferContainers.get(containerIndex);
				
				BlazeLodUniformBufferWrapper uniformWrapper = (BlazeLodUniformBufferWrapper) apiBufferContainer.getUniformContainer();
				
				boolean columnBuilderDebugEnabled = Config.Client.Advanced.Debugging.ColumnBuilderDebugging.columnBuilderDebugEnable.get();
				if (columnBuilderDebugEnabled)
				{
					if (apiBufferContainer.getDetailLevel() == Config.Client.Advanced.Debugging.ColumnBuilderDebugging.columnBuilderDebugDetailLevel.get()
						&& apiBufferContainer.getLodPosX() == Config.Client.Advanced.Debugging.ColumnBuilderDebugging.columnBuilderDebugXPos.get()
						&& apiBufferContainer.getLodPosZ() == Config.Client.Advanced.Debugging.ColumnBuilderDebugging.columnBuilderDebugZPos.get())
					{
						int breakpoint = 0;
					}
					else
					{
						continue;
					}
				}
				
				renderPassWrapper.setUniform("vertUniqueUniformBlock", uniformWrapper);
				
				
				
				// render each buffer
				IDhApiVertexBufferWrapper[] bufferWrapperList;
				if (!opaquePass)
				{
					bufferWrapperList = apiBufferContainer.getVboTransparentWrappers();
				}
				else
				{
					bufferWrapperList = (renderPass == EDhApiTerrainRenderPass.OPAQUE_WITHOUT_SSAO)
						? apiBufferContainer.getVboWithoutSsaoWrappers() 
						: apiBufferContainer.getVboOpaqueWrappers();
				}
				for (int i = 0; i < bufferWrapperList.length; i++)
				{
					BlazeVertexBufferWrapper bufferWrapper = (BlazeVertexBufferWrapper) bufferWrapperList[i];
					if (bufferWrapper == null // not sure how a buffer could be null here, but this did happen at least once 
						|| !bufferWrapper.canDraw())
					{
						continue;
					}
					
					this.fireBeforeBufferRenderEvent(renderEventParam, apiBufferContainer);
					
					#if MC_VER >= MC_26_2_0
					// culled transparent buffers are drawn from their region
					OcclusionRegion region = bufferWrapper.getOcclusionRegion();
					if (occlusionPhase != EOcclusionPhase.NONE
						&& region != null
						&& region.canDrawFromCommands())
					{
						int firstCommand = region.getFirstCommand(bufferWrapper.getOcclusionRegionIndex());
						renderPassWrapper.setIndexBuffer(((BlazeVertexBufferWrapper) region.largestBuffer).getIndexGpuBuffer());
						renderPassWrapper.setVertexBuffer((GpuBuffer) region.vertexBuffer.getBuffer());
						renderPassWrapper.drawIndexedIndirect(getCommands(occlusionPhase, firstCommand, BlazeOcclusionCuller.GROUPS_PER_BUFFER), BlazeOcclusionCuller.GROUPS_PER_BUFFER);
						continue;
					}
					#endif
					
					renderWholeBuffer(renderPassWrapper, bufferWrapper);
				}
			}
			
		}
	}
	
	@Override
	public void render(
		DhApiRenderParam apiRenderEventParam, 
		EDhApiTerrainRenderPass renderPass,
		IDhApiReadOnlyList<? extends IDhApiTerrainBufferContainer> bufferContainers)
	{
		RenderParam renderEventParam = (RenderParam)apiRenderEventParam;
		IProfilerWrapper profiler = renderEventParam.profiler;
		
		this.tryInit(renderEventParam);
		
		
		
		if (Config.Client.Advanced.Graphics.enableAntiAliasing.get())
		{
			// only advance once per frame (the opaque pass is always rendered first),
			// otherwise each terrain pass would be jittered differently
			// and the jitter sequence would skip indices
			if (renderPass == EDhApiTerrainRenderPass.OPAQUE)
			{
				this.frameIndexMod8++;
				this.frameIndexMod8 %= 8;
			}
		}
		else
		{
			this.frameIndexMod8 = -1;
		}
		
		try(IProfilerWrapper.IProfileBlock terrain_profile = renderEventParam.profiler.push("terrain render"))
		{
			profiler.popPush("vert unique uniforms");
			{
				// create data //
				
				for (int lodIndex = 0; lodIndex < bufferContainers.size(); lodIndex++)
				{
					IDhApiTerrainBufferContainer bufferContainer = bufferContainers.get(lodIndex);
					bufferContainer.getUniformContainer().tryUpload(bufferContainer);
				}
			}
			
			profiler.popPush("vert share uniforms");
			{
				float earthCurveRatio = Config.Client.Advanced.Graphics.Experimental.earthCurveRatio.get();
				if (earthCurveRatio < -1.0f || earthCurveRatio > 1.0f)
				{
					earthCurveRatio = /*6371KM*/ 6371000.0f / earthCurveRatio;
				}
				else
				{
					// disable curvature if the config value is between -1 and 1
					earthCurveRatio = 0.0f;
				}
				
				
				// upload data //
				
				int i = Config.Client.Advanced.Debugging.enableWhiteWorld.get() ? 1 : 0;
				
				int camFloorX = (int)Math.floor(renderEventParam.exactCameraPosition.x);
				int camFloorY = (int)Math.floor(renderEventParam.exactCameraPosition.y);
				int camFloorZ = (int)Math.floor(renderEventParam.exactCameraPosition.z);
				
				this.vertSharedUniformBufferWrapper
					.putInt(i) // uIsWhiteWorld
					
					.putFloat((float) renderEventParam.worldYOffset) // uWorldYOffset
					.putFloat(0.01f) // uMircoOffset // 0.01 block offset
					
					.putFloat(earthCurveRatio) // uEarthRadius
					
					.putFloat(this.frameIndexMod8) // uFrameMod8
					.putFloat(BlazeDhMetaRenderer.INSTANCE.dhColorTextureWrapper.getWidth()) // uViewWidth
					.putFloat(BlazeDhMetaRenderer.INSTANCE.dhColorTextureWrapper.getHeight()) // uViewHeight
					
					.putVec3i(
						camFloorX,
						camFloorY,
						camFloorZ) // uCorseCameraPos
					.putVec3f(
						(float) (renderEventParam.exactCameraPosition.x - camFloorX),
						(float) (renderEventParam.exactCameraPosition.y - camFloorY),
						(float) (renderEventParam.exactCameraPosition.z - camFloorZ)) // uFineCameraPos
					.putMat4f(renderEventParam.dhMvmProjMatrix) // uCombinedMatrix
					.finishAndUpload();
			}
			
			profiler.popPush("set frag uniforms");
			{
				// create data //
				
				float dhNearClipDistance = RenderUtil.getNearClipPlaneInBlocks();
				if (!Config.Client.Advanced.Debugging.lodOnlyMode.get())
				{
					// this added value prevents the near clip plane and discard circle from touching, which looks bad
					dhNearClipDistance += 16f;
				}
				
				
				// upload data //
				this.fragUniformBufferWrapper
					.putFloat(dhNearClipDistance) // uClipDistance
					.putFloat(Config.Client.Advanced.Graphics.NoiseTexture.noiseIntensity.get()) // uNoiseIntensity
					.putInt(Config.Client.Advanced.Graphics.NoiseTexture.noiseSteps.get()) // uNoiseSteps
					.putInt(Config.Client.Advanced.Graphics.NoiseTexture.noiseDropoff.get()) // uNoiseDropoff
					.putInt(Config.Client.Advanced.Graphics.Quality.ditherDhFade.get() ? 1 : 0) // uDitherDhRendering
					.putInt(Config.Client.Advanced.Graphics.NoiseTexture.enableNoiseTexture.get() ? 1 : 0) // uNoiseEnabled
					.finishAndUpload()
				;
			}
			
			// packs regions that stopped changing
			if (renderPass == EDhApiTerrainRenderPass.OPAQUE)
			{
				BlazeRegionVertexAllocator.INSTANCE.packRegions();
			}

			#if MC_VER >= MC_26_2_0
			boolean occlusionCulling = BlazeOcclusionCuller.INSTANCE.isEnabled();
			// later passes reuse the opaque pass's test
			boolean runOcclusionTest = occlusionCulling
				&& (renderPass == EDhApiTerrainRenderPass.OPAQUE);
			if (runOcclusionTest)
			{
				profiler.popPush("occlusion culling");
				BlazeOcclusionCuller.INSTANCE.prepareFrame(bufferContainers);
			}
			#else
			// no occlusion culler for this MC version
			Config.Client.Advanced.Graphics.Experimental.occlusionCulling.setMcVersionOverrideValue(false);
			#endif
			
			
			
			// render pass setup
			{
				profiler.popPush("rendering");
				
				ApiEventInjector.INSTANCE.fireAllEvents(DhApiBeforeRenderPassEvent.class, renderEventParam.apiCopy);
				
				#if MC_VER >= MC_26_2_0
				if (runOcclusionTest)
				{
					this.renderBuffers(renderEventParam, renderPass, bufferContainers, EOcclusionPhase.VISIBLE_LAST_FRAME);
					
					profiler.popPush("occlusion test");
					BlazeOcclusionCuller.INSTANCE.runTest(this.vertSharedUniformBufferWrapper, this.fragUniformBufferWrapper);
					
					profiler.popPush("rendering newly visible");
					this.renderBuffers(renderEventParam, renderPass, bufferContainers, EOcclusionPhase.NEWLY_VISIBLE);
					return;
				}
				else if (occlusionCulling)
				{
					this.renderBuffers(renderEventParam, renderPass, bufferContainers, EOcclusionPhase.VISIBLE);
					return;
				}
				#endif
				
				this.renderBuffers(renderEventParam, renderPass, bufferContainers, EOcclusionPhase.NONE);
			}
		}
	}
	private String getIndexBufferName() { return "distantHorizons:LodIndexBuffer"; }
	private String getRenderPassName() { return "distantHorizons:TerrainRenderer"; }
	
	//endregion
	
	
	
	//================//
	// helper classes //
	//================//
	//region
	
	private enum EOcclusionPhase
	{
		/** draws every buffer normally */
		NONE,
		/** draws last frame's visible groups */
		VISIBLE_LAST_FRAME,
		/** draws the groups that just became visible */
		NEWLY_VISIBLE,
		/** draws this frame's visible groups */
		VISIBLE;
	}
	
	//endregion
	
	
	
}
#endif