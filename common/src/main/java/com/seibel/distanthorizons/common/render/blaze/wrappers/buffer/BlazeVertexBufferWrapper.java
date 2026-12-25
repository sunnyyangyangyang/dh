package com.seibel.distanthorizons.common.render.blaze.wrappers.buffer;

#if MC_VER <= MC_1_21_10
public class BlazeVertexBufferWrapper {}

#else


#if MC_VER <= MC_26_2_0
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
#else
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
#endif

import com.seibel.distanthorizons.api.interfaces.render.renderDef.objects.IDhApiVertexBufferWrapper;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.IndexBufferBuilder;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodBufferContainer;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodQuadBuilder;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.render.RenderThreadTaskHandler;
import com.seibel.distanthorizons.core.util.objects.pooling.PhantomArrayList.PhantomArrayListCheckout;
import com.seibel.distanthorizons.core.wrapperInterfaces.minecraft.IMinecraftRenderWrapper;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

public class BlazeVertexBufferWrapper implements IDhApiVertexBufferWrapper
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	
	private static final IMinecraftRenderWrapper MC_RENDER = SingletonInjector.INSTANCE.get(IMinecraftRenderWrapper.class);
	
	private static final GpuDevice GPU_DEVICE = RenderSystem.getDevice();
	private static final CommandEncoder COMMAND_ENCODER = GPU_DEVICE.createCommandEncoder();
	
	private static final AtomicInteger BUFFER_COUNT_REF = new AtomicInteger(0);
	
	
	public final String name;
	public String getName() { return this.name; }
	
	/** holds the quad records */
	public BlazeTextureWrapper recordTexture = null;
	
	public int vertexCount = -1;
	@Override 
	public int getVertexCount() { return this.vertexCount; }
	
	public int indexCount = -1;
	public boolean uploaded = false;
	/** Local (section-relative) Y bounds scanned from the uploaded 32-byte quad records. */
	public int minBlockY = Integer.MAX_VALUE;
	public int maxBlockY = Integer.MIN_VALUE;
	public boolean hasBlockYBounds() { return this.minBlockY != Integer.MAX_VALUE && this.minBlockY <= this.maxBlockY; }
	
	
	private GpuBuffer indexGpuBuffer = null;
	private static GpuBuffer GLOBAL_INDEX_GPU_BUFFER = null;
	public GpuBuffer getIndexGpuBuffer()
	{
		if (MC_RENDER.useSingleIbo())
		{
			return GLOBAL_INDEX_GPU_BUFFER;
		}
		else
		{
			return this.indexGpuBuffer;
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
					int maxSize = LodQuadBuilder.getMaxBufferByteSize();
					int maxVertexCount = maxSize / LodQuadBuilder.BYTES_PER_VERTEX;
					int maxQuadCount = (maxVertexCount / 4);
					ByteBuffer indexBuffer = IndexBufferBuilder.populateBuffer(checkout, 0, maxQuadCount);
					
					int usage = GpuBuffer.USAGE_COPY_DST
						| GpuBuffer.USAGE_INDEX;
					GLOBAL_INDEX_GPU_BUFFER = GPU_DEVICE.createBuffer(BlazeVertexBufferWrapper::getIndexBufferName, usage, indexBuffer.capacity());
					
					GpuBufferSlice bufferSlice = new GpuBufferSlice(GLOBAL_INDEX_GPU_BUFFER, /*offset*/ 0, indexBuffer.capacity());
					COMMAND_ENCODER.writeToBuffer(bufferSlice, indexBuffer);
				}
			});
		}
	}
	
	public BlazeVertexBufferWrapper(String name) { this.name = name; }
	
	//endregion
	
	
	
	//========//
	// upload //
	//========//
	//region
	
	@Override
	public void uploadVertexBuffer(ByteBuffer vertexBuffer, int vertexCount)
	{
		this.vertexCount = vertexCount;
		// 4 vertices per face, but 6 indices (IE 2 triangles) per face, aka need to multiply by 1.5
		this.indexCount = (int)(vertexCount * 1.5);
		this.uploaded = true;
		this.computeBlockYBounds(vertexBuffer);
		
		
		
		if (this.recordTexture == null)
		{
			this.recordTexture = BlazeTextureWrapper.createQuadRecords(this.name);
		}
		
		#if MC_VER <= MC_26_1_2
		int texelByteSize = this.recordTexture.textureFormat.pixelSize();
		#else
		int texelByteSize = this.recordTexture.textureFormat.blockSize();
		#endif
		int texelCount = (vertexBuffer.limit() - vertexBuffer.position()) / texelByteSize;
		int fullRowCount = texelCount / LodQuadBuilder.RECORD_TEXTURE_WIDTH;
		int lastRowTexelCount = texelCount % LodQuadBuilder.RECORD_TEXTURE_WIDTH;
		
		int width = Math.min(texelCount, LodQuadBuilder.RECORD_TEXTURE_WIDTH);
		int height = fullRowCount + ((lastRowTexelCount != 0) ? 1 : 0);
		this.recordTexture.tryCreateOrResize(width, height);
		
		if (fullRowCount != 0)
		{
			this.recordTexture.writeToTexture(vertexBuffer, /*destinationX*/ 0, /*destinationY*/ 0, /*mipLevel*/ 0, LodQuadBuilder.RECORD_TEXTURE_WIDTH, fullRowCount);
		}
		
		if (lastRowTexelCount != 0)
		{
			int lastRowStart = vertexBuffer.position() + (fullRowCount * LodQuadBuilder.RECORD_TEXTURE_WIDTH * texelByteSize);
			ByteBuffer lastRow = vertexBuffer.slice(lastRowStart, lastRowTexelCount * texelByteSize);
			this.recordTexture.writeToTexture(lastRow, /*destinationX*/ 0, fullRowCount, /*mipLevel*/ 0, lastRowTexelCount, /*height*/ 1);
		}
	}

	/** Scans the 32-byte record buffer for conservative local Y bounds (same rules as terrain_mesh.slang). */
	private void computeBlockYBounds(ByteBuffer vertexBuffer)
	{
		int min = Integer.MAX_VALUE;
		int max = Integer.MIN_VALUE;
		int base = vertexBuffer.position();
		int limit = vertexBuffer.limit();
		for (int off = base; off + 32 <= limit; off += 32)
		{
			int w0 = vertexBuffer.getInt(off);
			int w2 = vertexBuffer.getInt(off + 8);
			int w5 = vertexBuffer.getInt(off + 20);
			int w7 = vertexBuffer.getInt(off + 28);
			int y = (w0 >>> 16) & 0xFFFF;
			int dirFlags = (w7 >>> 8) & 0xFF;
			boolean isModel = (dirFlags & 0x08) != 0;
			int dir = dirFlags & 0x07;
			int lo;
			int hi;
			if (isModel)
			{
				// 256th-block corners + signed 10-bit plant offsets + water lowering
				lo = y - 2;
				hi = y + 3;
			}
			else
			{
				int height = (w2 >>> 16) & 0xFFFF;
				lo = y;
				hi = y;
				if (dir == 1)
				{
					if (w5 != 0) { lo = y - 1; }
				}
				else if (dir >= 2)
				{
					hi = y + height;
				}
			}
			if (lo < min) { min = lo; }
			if (hi > max) { max = hi; }
		}
		this.minBlockY = min;
		this.maxBlockY = max;
	}
	
	@Override 
	public void uploadIndexBuffer(ByteBuffer indexBuffer, int vertexCount)
	{
		int oldIndexCount = this.indexCount;
		// 4 vertices per face, but 6 indices (IE 2 triangles) per face, aka need to multiply by 1.5
		this.indexCount = (int)(vertexCount * 1.5);
		
		if (MC_RENDER.useSingleIbo())
		{
			// ignore index uploading when running a single IBO
			return;
		}
		
		
		
		// recreating if the size changes is always necessary (even if we only need a smaller amount)
		// due to a bug on Mac where it will attempt to render anything allocated in the buffer
		if (this.indexGpuBuffer == null
			|| oldIndexCount != this.indexCount)
		{
			if (this.indexGpuBuffer == null)
			{
				BUFFER_COUNT_REF.incrementAndGet();
			}

			if (this.indexGpuBuffer != null)
			{
				this.indexGpuBuffer.close();
			}
			
			int usage = GpuBuffer.USAGE_COPY_DST
				| GpuBuffer.USAGE_INDEX;
			this.indexGpuBuffer = GPU_DEVICE.createBuffer(BlazeVertexBufferWrapper::getIndexBufferName, usage, indexBuffer.capacity());
			
			GpuBufferSlice bufferSlice = new GpuBufferSlice(this.indexGpuBuffer, /*offset*/ 0, indexBuffer.capacity());
			COMMAND_ENCODER.writeToBuffer(bufferSlice, indexBuffer);
		}
	}
	private static String getIndexBufferName() { return "distantHorizons:LodIndexBuffer"; }
	
	//endregion
	
	
	
	//================//
	// base overrides //
	//================//
	//region
	
	@Override
	public void close()
	{
		if (this.indexGpuBuffer != null)
		{
			BUFFER_COUNT_REF.decrementAndGet();
			this.indexGpuBuffer.close();
		}
		
		if (this.recordTexture != null)
		{
			this.recordTexture.close();
		}
		
		//LOGGER.info("Close, count: ["+BUFFER_COUNT_REF.get()+"]");
	}
	
	//endregion
	
	
	
}
#endif
