package com.seibel.distanthorizons.common.render.blaze.wrappers.uniform;

#if MC_VER <= MC_1_21_10
public class BlazeLodUniformBufferWrapper {}

#else

import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainBufferContainer;
import com.seibel.distanthorizons.api.objects.math.DhApiVec3i;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiTerrainContainerUniformBufferWrapper;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;

public class BlazeLodUniformBufferWrapper extends BlazeUniformBufferWrapper implements IDhApiTerrainContainerUniformBufferWrapper
{
	
	private boolean uploaded = false;
	
	
	
	//=============//
	// constructor //
	//=============//
	//region
	
	public BlazeLodUniformBufferWrapper() { super(BlazeLodUniformBufferWrapper.class.getName()); }
	
	//endregion
	
	
	
	//========//
	// upload //
	//========//
	//region
	
	@Override
	public void tryUpload(IDhApiTerrainBufferContainer apiBufferContainer)
	{
		if (this.uploaded)
		{
			return;
		}
		
		DhApiVec3i regionCornerBlockPos = ((LodBufferContainer) apiBufferContainer).regionCornerBlockPos;
		
		// upload data //
		this
			.putVec3i(
				regionCornerBlockPos.x,
				regionCornerBlockPos.y,
				regionCornerBlockPos.z) // uModelOffset
			.finishAndUpload();
		
		this.uploaded = true;
	}
	
	//endregion
	
	
	
}
#endif