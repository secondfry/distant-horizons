package com.seibel.distanthorizons.common.render.blaze.wrappers.buffer;

#if MC_VER <= MC_1_21_10
public class BlazeRegionVertexAllocator {}

#else

#if MC_VER <= MC_26_2_0
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
#else
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
#endif

import com.seibel.distanthorizons.core.render.renderer.AbstractRegionVertexAllocator;

import java.nio.ByteBuffer;

/** GPU buffers for DH's LOD vertices. */
public class BlazeRegionVertexAllocator extends AbstractRegionVertexAllocator<GpuBuffer>
{
	private static final GpuDevice GPU_DEVICE = RenderSystem.getDevice();
	private static final CommandEncoder COMMAND_ENCODER = GPU_DEVICE.createCommandEncoder();
	
	public static final BlazeRegionVertexAllocator INSTANCE = new BlazeRegionVertexAllocator();
	
	
	
	private BlazeRegionVertexAllocator() { }
	
	@Override
	protected GpuBuffer createBuffer(long byteCount)
	{
		int usage = GpuBuffer.USAGE_COPY_DST
			| GpuBuffer.USAGE_COPY_SRC
			| GpuBuffer.USAGE_VERTEX;
		return GPU_DEVICE.createBuffer(BlazeRegionVertexAllocator::getBufferName, usage, byteCount);
	}
	private static String getBufferName() { return "distantHorizons:LodRegionVertexBuffer"; }
	
	@Override
	protected void writeBuffer(GpuBuffer buffer, ByteBuffer data) { COMMAND_ENCODER.writeToBuffer(buffer.slice(0, data.remaining()), data); }
	
	@Override
	protected void copyBuffer(GpuBuffer source, long sourceOffset, GpuBuffer destination, long destinationOffset, long byteCount)
	{
		COMMAND_ENCODER.copyToBuffer(source.slice(sourceOffset, byteCount), destination.slice(destinationOffset, byteCount));
	}
	
	@Override
	protected void closeBuffer(GpuBuffer buffer) { buffer.close(); }
	
}
#endif
