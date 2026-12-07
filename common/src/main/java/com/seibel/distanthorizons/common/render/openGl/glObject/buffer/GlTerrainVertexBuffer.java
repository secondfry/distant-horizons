/*
 *    This file is part of the Distant Horizons mod
 *    licensed under the GNU LGPL v3 License.
 *
 *    Copyright (C) 2020 James Seibel
 *
 *    This program is free software: you can redistribute it and/or modify
 *    it under the terms of the GNU Lesser General Public License as published by
 *    the Free Software Foundation, version 3.
 *
 *    This program is distributed in the hope that it will be useful,
 *    but WITHOUT ANY WARRANTY; without even the implied warranty of
 *    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *    GNU Lesser General Public License for more details.
 *
 *    You should have received a copy of the GNU Lesser General Public License
 *    along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.seibel.distanthorizons.common.render.openGl.glObject.buffer;

import java.nio.ByteBuffer;

import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.IndexBufferBuilder;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodQuadBuilder;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.render.RenderThreadTaskHandler;
import com.seibel.distanthorizons.core.render.renderer.AbstractSectionVertexBuffer;
import com.seibel.distanthorizons.core.util.objects.pooling.PhantomArrayList.PhantomArrayListCheckout;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftRenderWrapper;

/** A section's LOD vertices and their quad index buffer. */
public class GlTerrainVertexBuffer extends AbstractSectionVertexBuffer<Integer>
{
	private static final IMinecraftRenderWrapper MC_RENDER = SingletonInjector.INSTANCE.get(IMinecraftRenderWrapper.class);
	
	@Override
	public boolean canDraw() { return super.canDraw() && this.getQuadIBO().getId() != 0; }
	
	private GlQuadIndexBuffer quadIBO = null;
	private static GlQuadIndexBuffer GLOBAL_QUAD_IBO = null;
	public GlQuadIndexBuffer getQuadIBO()
	{
		if (MC_RENDER.useSingleIbo())
		{
			return GLOBAL_QUAD_IBO;
		}
		else
		{
			return this.quadIBO;
		}
	}
	
	
	
	//=============//
	// constructor //
	//=============//
	//region
	
	static
	{
		if (MC_RENDER.useSingleIbo())
		{
			RenderThreadTaskHandler.INSTANCE.queueRunningOnRenderThread("Global IBO Creation", () ->
			{
				try (PhantomArrayListCheckout checkout = LodBufferContainer.ARRAY_LIST_POOL.checkoutByteBuffers(1))
				{
					GLOBAL_QUAD_IBO = new GlQuadIndexBuffer();
					
					int maxSize = LodQuadBuilder.getMaxBufferByteSize();
					int maxVertexCount = maxSize / LodQuadBuilder.BYTES_PER_VERTEX;
					int maxQuadCount = (maxVertexCount / 4);
					
					ByteBuffer buffer = IndexBufferBuilder.populateBuffer(checkout, 0, maxQuadCount);
					GLOBAL_QUAD_IBO.upload(buffer, maxQuadCount);
				}
			});
		}
	}
	
	public GlTerrainVertexBuffer() { super(GlRegionVertexAllocator.INSTANCE); }

	//endregion
	
	
	
	//======================//
	// uploading/destroying //
	//======================//
	//region
	
	@Override
	public void uploadIndexBuffer(ByteBuffer buffer, int vertexCount)
	{
		if (MC_RENDER.useSingleIbo())
		{
			// ignore index uploading when running a single IBO
			return;
		}
		
		// If size is zero, just ignore it.
		if (vertexCount == 0)
		{
			return;
		}
		
		
		
		if (this.quadIBO != null)
		{
			this.quadIBO.close();
		}
		
		this.quadIBO = new GlQuadIndexBuffer();
		
		int quadCount = (vertexCount / 4);
		this.quadIBO.upload(buffer, quadCount);
	}
	
	@Override
	public void close()
	{
		super.close();
		
		if (this.quadIBO != null)
		{
			this.quadIBO.destroyAsync();
		}
		this.vertexCount = 0;
	}
	
	//endregion
	
	
	
}
