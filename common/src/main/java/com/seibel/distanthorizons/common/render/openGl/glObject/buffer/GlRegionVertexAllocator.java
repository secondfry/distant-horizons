package com.seibel.distanthorizons.common.render.openGl.glObject.buffer;

import com.seibel.distanthorizons.common.wrappers.minecraft.MinecraftGLWrapper;
import com.seibel.distanthorizons.core.render.renderer.AbstractRegionVertexAllocator;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL31;

import java.nio.ByteBuffer;

import static com.seibel.distanthorizons.lwjgl.LWJGLServiceProvider.LWJGL;

/** GPU buffers for DH's LOD vertices. */
public class GlRegionVertexAllocator extends AbstractRegionVertexAllocator<Integer>
{
	private static final MinecraftGLWrapper GLMC = MinecraftGLWrapper.INSTANCE;
	
	public static final GlRegionVertexAllocator INSTANCE = new GlRegionVertexAllocator();
	
	
	
	private GlRegionVertexAllocator() { }
	
	@Override
	protected Integer createBuffer(long byteCount)
	{
		int buffer = GLMC.glGenBuffers();
		LWJGL.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, buffer);
		LWJGL.glBufferData(GL31.GL_COPY_WRITE_BUFFER, byteCount, GL15.GL_STATIC_DRAW);
		return buffer;
	}
	
	@Override
	protected void writeBuffer(Integer buffer, ByteBuffer data)
	{
		LWJGL.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, buffer);
		if (GLBuffer.shouldUploadToGpuInChunks(data.remaining()))
		{
			GLBuffer.subDataUploadInChunks(GL31.GL_COPY_WRITE_BUFFER, 0, data, GLBuffer.MAC_UPLOAD_CHUNK_BYTES);
		}
		else
		{
			LWJGL.glBufferSubData(GL31.GL_COPY_WRITE_BUFFER, 0, data);
		}
	}
	
	@Override
	protected void copyBuffer(Integer source, long sourceOffset, Integer destination, long destinationOffset, long byteCount)
	{
		LWJGL.glBindBuffer(GL31.GL_COPY_READ_BUFFER, source);
		LWJGL.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, destination);
		LWJGL.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER, sourceOffset, destinationOffset, byteCount);
	}
	
	@Override
	protected void closeBuffer(Integer buffer) { GLMC.glDeleteBuffers(buffer); }
	
}
