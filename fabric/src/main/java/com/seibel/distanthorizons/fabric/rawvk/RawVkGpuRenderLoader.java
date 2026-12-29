package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.seibel.distanthorizons.api.enums.config.EDhApiBlocksToAvoid;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainVertexFormat;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTransparency;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.render.textures.BlockRenderRegistry;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.level.IDhLevel;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import com.seibel.distanthorizons.fabric.mixins.client.MixinVulkanCommandEncoderAccessor;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodPaddedSection;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodPaddedSectionAssembler;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodRenderColumns;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSection;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionEncoder;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSectionStore;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPipelineCreateFlags2CreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;

/**
 * Stage 4c production GPU render load: GLS1 center + 8 neighbor sections are assembled
 * (CPU, loader thread) into a GPS1 padded section plus packed attribute tables, set/model
 * library and job params; the render thread runs render_transform.slang and job_pack.slang
 * into a RawVkGpuMesher input arena block and publishes the resulting mesh job.
 */
public final class RawVkGpuRenderLoader
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static int debugWaterCount = 0;
	private static final boolean ENABLED = Boolean.getBoolean("rawvk.gpuLoad");
	private static final IWrapperFactory WRAPPER_FACTORY = SingletonInjector.INSTANCE.get(IWrapperFactory.class);
	private static final String RENDER_SHADER_SPV = "/assets/distanthorizons/shaders/rawvk/render_transform.spv";
	private static final String JOB_SHADER_SPV = "/assets/distanthorizons/shaders/rawvk/job_pack.spv";
	private static final int SLOT_COUNT = 24;
	private static final int MAX_JOBS_PER_FRAME = 12;
	private static final long ARENA_ALLOC_WAIT_MS = 1500L;
	private static final int HEAP_STORAGE_BUFFERS = 512;
	private static final int BUF_PADDED = 0;
	private static final int BUF_BLOCKS = 1;
	private static final int BUF_TINTS = 2;
	private static final int BUF_RENDER_PARAMS = 3;
	private static final int BUF_RENDER_OUT = 4;
	private static final int BUF_LIBRARY = 5;
	private static final int BUF_JOB_PARAMS = 6;
	private static final int BUF_JOB_SCRATCH = 7;
	private static final int BUF_COUNT = 8;

	public static final class Request
	{
		public final long pos;
		public final long generation;
		public final RawVkGpuMesher.InputBlock block;
		public final int[] paddedWords;
		public final int[] blockWords;
		public final int[] tintWords;
		public final int[] renderParams;
		public final int[] libraryWords;
		public final int[] jobParams;
		public final int slices;
		public final boolean hasNoSsao;
		public final int libraryEntries;

		Request(long pos, long generation, RawVkGpuMesher.InputBlock block, int[] paddedWords,
				int[] blockWords, int[] tintWords, int[] renderParams, int[] libraryWords, int[] jobParams,
				int slices, boolean hasNoSsao, int libraryEntries)
		{
			this.pos = pos;
			this.generation = generation;
			this.block = block;
			this.paddedWords = paddedWords;
			this.blockWords = blockWords;
			this.tintWords = tintWords;
			this.renderParams = renderParams;
			this.libraryWords = libraryWords;
			this.jobParams = jobParams;
			this.slices = slices;
			this.hasNoSsao = hasNoSsao;
			this.libraryEntries = libraryEntries;
		}
	}

	private static final class Slot
	{
		final RawVkHostBuffer[] buffers = new RawVkHostBuffer[BUF_COUNT];
		final int[] handles = new int[BUF_COUNT];
		boolean busy = false;
		Request active = null;
		int arenaHandle = -1;
		Slot() { java.util.Arrays.fill(this.handles, -1); }
	}

	private static final ConcurrentLinkedQueue<Request> REQUESTS = new ConcurrentLinkedQueue<>();
	private static final ConcurrentHashMap<Long, Long> CLOSED_GENERATION = new ConcurrentHashMap<>();
	private static final AtomicLong GENERATION = new AtomicLong();
	private static final AtomicLong ENQUEUED = new AtomicLong();
	private static final AtomicLong PUBLISHED = new AtomicLong();
	private static final AtomicLong DROPPED_CLOSED = new AtomicLong();
	private static final AtomicLong ARENA_FULL = new AtomicLong();
	private static final AtomicLong FALLBACK_API_OVERRIDE = new AtomicLong();
	private static final AtomicLong INIT_FAILED = new AtomicLong();
	/** Test hook: copy the produced job words of this section pos after GPU completion. */
	public static volatile long capturePos = Long.MIN_VALUE;
	public static volatile int[] capturedJobWords = null;

	private static VulkanDevice deviceRef = null;
	private static VkDevice vk = null;
	private static VkPhysicalDevice physicalDevice = null;
	private static DescriptorHeap heap = null;
	private static long renderPipeline = 0L;
	private static long jobPipeline = 0L;
	private static Slot[] slots = null;
	private static long frameCounter = 0L;
	private static long lastStatsFrame = 0L;

	private RawVkGpuRenderLoader() { }

	public static boolean isEnabled()
	{
		return ENABLED && RawVkGpuMesher.isEnabled();
	}

	public static long publishedCount() { return PUBLISHED.get(); }

	public static String statsString()
	{
		return "enqueued=" + ENQUEUED.get() + " published=" + PUBLISHED.get() + " pending=" + REQUESTS.size()
				+ " droppedClosed=" + DROPPED_CLOSED.get() + " arenaFull=" + ARENA_FULL.get()
				+ " apiOverrideFallback=" + FALLBACK_API_OVERRIDE.get() + " initFailed=" + INIT_FAILED.get();
	}

	/** Loader-thread entry: try to build and enqueue a GPU render job for one section. */
	public static boolean tryHandle(IDhLevel level, IClientLevelWrapper clientLevelWrapper, long pos,
			AbstractDhApiRenderDefinition renderDefinition)
	{
		if (!isEnabled() || level == null || clientLevelWrapper == null || renderDefinition == null)
		{
			return false;
		}
		if (renderDefinition.getTerrainVertexFormat() != EDhApiTerrainVertexFormat.INDEXED_POS_TEXTURE_SIZE_COLORS_OFFSET_BLOCK_MATERIAL_META)
		{
			return false;
		}
		if (Config.Client.Advanced.Debugging.debugRenderingColors.get() != com.seibel.distanthorizons.api.enums.rendering.EDhApiDebugRendering.OFF
				|| Config.Client.Advanced.Debugging.ColumnBuilderDebugging.columnBuilderDebugEnable.get())
		{
			return false;
		}
		RawVkGpuMesher.InputBlock block = null;
		try
		{
			GpuLodSectionStore store = GpuLodSectionStore.forLevel(level);
			int[] center = store.get(pos);
			if (center == null || !GpuLodSection.isSection(center))
			{
				return false;
			}
			int detail = GpuLodSection.detail(center);
			int absDetail = DhSectionPos.getDetailLevel(pos);
			if (absDetail != DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + detail
					|| GpuLodSection.sectionX(center) != DhSectionPos.getX(pos)
					|| GpuLodSection.sectionZ(center) != DhSectionPos.getZ(pos))
			{
				return false;
			}
			int levelMinY = clientLevelWrapper.getMinHeight();
			int levelHeight = clientLevelWrapper.getMaxHeight();
			if (GpuLodSection.minY(center) != levelMinY || GpuLodSection.height(center) != levelHeight)
			{
				return false;
			}
			int slices = Config.Client.Advanced.Graphics.Quality.verticalQuality.get()
					.calculateMaxNumberOfVerticalSlicesAtDetailLevel((byte) detail);
			if (slices <= 0)
			{
				return false;
			}
			int[] west = store.get(adjacent(pos, EDhDirection.WEST));
			int[] east = store.get(adjacent(pos, EDhDirection.EAST));
			int[] north = store.get(adjacent(pos, EDhDirection.NORTH));
			int[] south = store.get(adjacent(pos, EDhDirection.SOUTH));
			int[] nw = null, ne = null, sw = null, se = null;
			if (detail == 0)
			{
				nw = store.get(adjacent(adjacent(pos, EDhDirection.NORTH), EDhDirection.WEST));
				ne = store.get(adjacent(adjacent(pos, EDhDirection.NORTH), EDhDirection.EAST));
				sw = store.get(adjacent(adjacent(pos, EDhDirection.SOUTH), EDhDirection.WEST));
				se = store.get(adjacent(adjacent(pos, EDhDirection.SOUTH), EDhDirection.EAST));
			}
			GpuLodPaddedSectionAssembler.Result paddedResult = GpuLodPaddedSectionAssembler.assemble(
					center, west, east, north, south, nw, ne, sw, se);
			int[] padded = paddedResult.words;
			int blockCount = GpuLodSection.blockPaletteCount(padded);
			int biomeCount = GpuLodSection.biomePaletteCount(padded);
			if (blockCount <= 0 || biomeCount <= 0)
			{
				return false;
			}
			String[] blockKeys = new String[blockCount];
			String[] biomeKeys = new String[biomeCount];
			for (int i = 0; i < blockCount; i++) { blockKeys[i] = GpuLodSection.blockKey(padded, i); }
			for (int i = 0; i < biomeCount; i++) { biomeKeys[i] = GpuLodSection.biomeKey(padded, i); }
			GpuTerrainAttributeTables table = new GpuTerrainAttributeTables(clientLevelWrapper, renderDefinition, blockKeys, biomeKeys);
			if (Boolean.getBoolean("rawvk.debugWater") && debugWaterCount < 12)
			{
				for (int i = 0; i < blockKeys.length && debugWaterCount < 12; i++)
				{
					if (blockKeys[i] != null && (blockKeys[i].startsWith("minecraft:water_STATE") || blockKeys[i].startsWith("minecraft:grass_block")))
					{
						debugWaterCount++;
						GpuTerrainAttributeTables.BlockAttributes a = table.block(i);
						StringBuilder sb = new StringBuilder("[rawvk] debugWater sec=" + DhSectionPos.toString(pos) + " detail=" + detail + " idx=" + i + " key=" + blockKeys[i] + " flags=" + Integer.toHexString(a.flags) + " base=0x" + Integer.toHexString(a.baseColor) + " needsTint=" + a.needsPostTint + " tints=");
						if (a.tintColors != null) { for (int b = 0; b < a.tintColors.length; b++) { sb.append(biomeKeys[b]).append(":0x").append(Integer.toHexString(a.tintColors[b])).append(' '); } }
						LOGGER.info(sb.toString());
					}
				}
				if (table.water != null && debugWaterCount < 12)
				{
					debugWaterCount++;
					GpuTerrainAttributeTables.BlockAttributes a = table.water;
					StringBuilder sb = new StringBuilder("[rawvk] debugWater special key=" + a.key + " flags=" + Integer.toHexString(a.flags) + " base=0x" + Integer.toHexString(a.baseColor) + " needsTint=" + a.needsPostTint + " tints=");
					if (a.tintColors != null) { for (int b = 0; b < a.tintColors.length; b++) { sb.append(biomeKeys[b]).append(":0x").append(Integer.toHexString(a.tintColors[b])).append(' '); } }
					LOGGER.info(sb.toString());
				}
			}
			for (int i = 0; i < table.blockCount(); i++)
			{
				if (table.block(i).apiColorOverride)
				{
					FALLBACK_API_OVERRIDE.incrementAndGet();
					return false;
				}
			}
			boolean modelsDrawn = BlockRenderRegistry.modelsDrawnAtDetailLevel((byte) detail, renderDefinition);
			boolean usesTextures = Config.Client.Advanced.Graphics.Texture.enableTexturedLods.get()
					&& detail <= Config.Client.Advanced.Graphics.Texture.maxTexturedLodDetailLevel.get();
			boolean hasSetIds = usesTextures || modelsDrawn;
			boolean doTransparency = Config.Client.Advanced.Graphics.Quality.transparency.get() == EDhApiTransparency.COMPLETE;
			boolean caveCullingJob = Config.Client.Advanced.Graphics.Culling.enableCaveCulling.get();
			boolean caveCullingRender = caveCullingJob && !clientLevelWrapper.hasCeiling()
					&& !clientLevelWrapper.getDimensionType().isTheEnd();
			boolean ignoreNonColliding = Config.Client.Advanced.Graphics.Culling.blocksToIgnore.get() == EDhApiBlocksToAvoid.NON_COLLIDING;
			boolean colorBelow = Config.Client.Advanced.Graphics.Culling.tintWithAvoidedBlocks.get();
			int radius = Config.Client.Advanced.Graphics.Quality.lodBiomeBlending.get();
			int caveCullMaxY = Config.Client.Advanced.Graphics.Culling.caveCullingHeight.get() - levelMinY;
			int grassMode = Config.Client.Advanced.Graphics.Quality.grassSideRendering.get().ordinal();
			GpuMeshSetLibrary library = new GpuMeshSetLibrary(table, clientLevelWrapper);
			GpuTerrainAttributeTables.GpuTables gpuTables = table.packGpu();

			int[] renderParams = new int[16];
			renderParams[0] = detail;
			renderParams[1] = GpuLodSection.sectionX(center);
			renderParams[2] = GpuLodSection.sectionZ(center);
			renderParams[3] = levelMinY;
			renderParams[4] = GpuLodSection.height(center);
			renderParams[5] = slices;
			renderParams[6] = table.biomeCount();
			renderParams[7] = table.blockCount();
			renderParams[8] = radius;
			renderParams[9] = caveCullMaxY;
			renderParams[10] = (caveCullingRender ? 1 : 0)
					| (ignoreNonColliding ? 2 : 0)
					| (colorBelow ? 4 : 0)
					| (modelsDrawn ? 8 : 0)
					| (hasSetIds ? 16 : 0)
					| (usesTextures ? 32 : 0);
			renderParams[11] = padded[GpuLodPaddedSection.H_NEIGHBOR_MASK];

			int[] jobParams = new int[16];
			jobParams[0] = levelMinY;
			jobParams[1] = RawVkGpuMesher.F_LOWER_FLUID
					| (doTransparency ? RawVkGpuMesher.F_DO_TRANSPARENCY : 0)
					| (modelsDrawn ? RawVkGpuMesher.F_DRAW_MODELS : 0)
					| (usesTextures ? RawVkGpuMesher.F_USES_TEXTURES : 0)
					| (caveCullingJob ? RawVkGpuMesher.F_CAVE_CULLING : 0)
					| ((grassMode & 7) << RawVkGpuMesher.F_GRASS_MODE_SHIFT);
			jobParams[2] = caveCullingJob ? caveCullMaxY : Integer.MIN_VALUE;
			jobParams[3] = Float.floatToRawIntBits(Config.Client.Advanced.Graphics.Quality.saturationMultiplier.get());
			jobParams[4] = Float.floatToRawIntBits(Config.Client.Advanced.Graphics.Quality.brightnessMultiplier.get());
			jobParams[5] = clientLevelWrapper.getDirtBlockColor();
			IBlockStateWrapper water = modelsDrawn ? WRAPPER_FACTORY.getWaterBlockStateWrapper(clientLevelWrapper) : null;
			jobParams[6] = water != null ? renderDefinition.getBlockId(water) : 0;
			for (EDhDirection dir : EDhDirection.ALL)
			{
				jobParams[8 + dir.faceIndex] = Float.floatToRawIntBits(clientLevelWrapper.getShade(dir));
			}

			int maxWords = RawVkGpuMesher.HEADER_WORDS
					+ library.entryCount * RawVkGpuMesher.SET_WORDS
					+ library.modelQuadCount * RawVkGpuMesher.MODEL_WORDS
					+ 66 * 66 * RawVkGpuMesher.COL_WORDS
					+ 66 * 66 * slices * RawVkGpuMesher.POINT_WORDS;
			if (!RawVkGpuMesher.inputArenaReady())
			{
				return false;
			}
			block = RawVkGpuMesher.allocateZeroedInputBlockBlocking(maxWords, ARENA_ALLOC_WAIT_MS);
			if (block == null)
			{
				long n = ARENA_FULL.incrementAndGet();
				if (n <= 3)
				{
					LOGGER.warn("[rawvk] GPU render load input arena full, falling back (words=" + maxWords + ")");
				}
				return false;
			}
			long gen = CLOSED_GENERATION.getOrDefault(Long.valueOf(pos), Long.valueOf(0L)).longValue();
			boolean hasNoSsao = modelsDrawn && detail == 0;
			Request req = new Request(pos, gen, block, padded, gpuTables.blockWords, gpuTables.tintWords,
					renderParams, library.words, jobParams, slices, hasNoSsao, library.entryCount);
			block = null;
			REQUESTS.add(req);
			long n = ENQUEUED.incrementAndGet();
			if (n == 1)
			{
				LOGGER.info("[rawvk] GPU render load enabled (first request: pos=" + DhSectionPos.toString(pos)
						+ ", slices=" + slices + ", padded=" + padded.length + ", words=" + maxWords
						+ ", sets=" + library.entryCount + ", models=" + library.modelQuadCount + ")");
			}
			return true;
		}
		catch (Throwable t)
		{
			if (block != null)
			{
				RawVkGpuMesher.releaseInputBlock(block, 0L);
			}
			LOGGER.warn("[rawvk] GPU render load prep failed for " + DhSectionPos.toString(pos) + ": " + t, t);
			return false;
		}
	}

	private static long adjacent(long pos, EDhDirection dir)
	{
		return DhSectionPos.getAdjacentPos(pos, dir);
	}

	public static void onSectionClosed(long pos)
	{
		CLOSED_GENERATION.put(Long.valueOf(pos), Long.valueOf(GENERATION.incrementAndGet()));
	}

	private static boolean isClosed(Request req)
	{
		Long closed = CLOSED_GENERATION.get(Long.valueOf(req.pos));
		return closed != null && closed.longValue() > req.generation;
	}

	/** Called once per frame on the render thread after terrain rendering. */
	public static void tick()
	{
		if (!isEnabled())
		{
			return;
		}
		VulkanDevice device = RawVkRuntime.device();
		if (device == null)
		{
			return;
		}
		if (!deviceIsCurrent(device) && !init(device))
		{
			return;
		}
		frameCounter++;
		heap.reclaim(frameCounter);
		if (REQUESTS.isEmpty())
		{
			maybeLogStats();
			return;
		}
		long arenaAddress = RawVkGpuTerrainRenderer.INSTANCE.meshInputArenaDeviceAddress();
		if (arenaAddress == 0L)
		{
			return;
		}
		Object encoder = device.createCommandEncoder();
		VkCommandBuffer cmd = ((MixinVulkanCommandEncoderAccessor) encoder).rawvk$currentCommandBuffer();
		if (cmd == null)
		{
			return;
		}
		ArrayList<Slot> recorded = new ArrayList<>(MAX_JOBS_PER_FRAME);
		while (recorded.size() < MAX_JOBS_PER_FRAME && !REQUESTS.isEmpty())
		{
			Request req = REQUESTS.peek();
			if (isClosed(req))
			{
				REQUESTS.poll();
				RawVkGpuMesher.releaseInputBlock(req.block, 0L);
				DROPPED_CLOSED.incrementAndGet();
				continue;
			}
			Slot slot = findFreeSlot();
			if (slot == null)
			{
				break;
			}
			REQUESTS.poll();
			try
			{
				uploadSlot(slot, req);
				slot.arenaHandle = heap.createStorageBuffer(vk,
						arenaAddress + (long) req.block.startWord * 4L, (long) req.block.words * 4L);
				slot.busy = true;
				slot.active = req;
				recorded.add(slot);
			}
			catch (Throwable t)
			{
				slot.active = null;
				slot.busy = false;
				RawVkGpuMesher.releaseInputBlock(req.block, 0L);
				LOGGER.warn("[rawvk] GPU render load upload failed: " + t, t);
			}
		}
		if (recorded.isEmpty())
		{
			maybeLogStats();
			return;
		}
		heap.flushUploads(cmd);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			heap.bindResource(cmd, stack);
		}
		for (Slot slot : recorded)
		{
			recordSlot(cmd, slot);
		}
		ArrayList<Slot> doneSlots = recorded;
		RenderSystem.queueFencedTask(() -> finishFrame(doneSlots));
		maybeLogStats();
	}

	private static Slot findFreeSlot()
	{
		for (Slot slot : slots)
		{
			if (!slot.busy)
			{
				return slot;
			}
		}
		return null;
	}

	private static void uploadSlot(Slot slot, Request req)
	{
		ensureBuffer(slot, BUF_PADDED, req.paddedWords.length);
		copyInts(slot.buffers[BUF_PADDED].mappedPointer(), req.paddedWords, req.paddedWords.length);
		ensureBuffer(slot, BUF_BLOCKS, req.blockWords.length);
		copyInts(slot.buffers[BUF_BLOCKS].mappedPointer(), req.blockWords, req.blockWords.length);
		ensureBuffer(slot, BUF_TINTS, req.tintWords.length);
		copyInts(slot.buffers[BUF_TINTS].mappedPointer(), req.tintWords, req.tintWords.length);
		ensureBuffer(slot, BUF_RENDER_PARAMS, req.renderParams.length);
		copyInts(slot.buffers[BUF_RENDER_PARAMS].mappedPointer(), req.renderParams, req.renderParams.length);
		ensureBuffer(slot, BUF_RENDER_OUT, GpuLodRenderColumns.wordsFor(req.slices));
		ensureBuffer(slot, BUF_LIBRARY, req.libraryWords.length);
		copyInts(slot.buffers[BUF_LIBRARY].mappedPointer(), req.libraryWords, req.libraryWords.length);
		ensureBuffer(slot, BUF_JOB_PARAMS, req.jobParams.length);
		copyInts(slot.buffers[BUF_JOB_PARAMS].mappedPointer(), req.jobParams, req.jobParams.length);
		ensureBuffer(slot, BUF_JOB_SCRATCH, 2 + 2 * req.libraryEntries);
		MemoryUtil.memSet(slot.buffers[BUF_JOB_SCRATCH].mappedPointer(), 0, slot.buffers[BUF_JOB_SCRATCH].size());
	}

	private static void ensureBuffer(Slot slot, int index, int words)
	{
		long bytes = (long) words * 4L;
		RawVkHostBuffer buffer = slot.buffers[index];
		if (buffer != null && buffer.size() >= bytes)
		{
			return;
		}
		long newSize = buffer == null ? Math.max(bytes, 4096L) : Math.max(bytes, buffer.size() * 2L);
		if (buffer != null)
		{
			buffer.destroy();
		}
		buffer = RawVkHostBuffer.create(vk, physicalDevice, newSize, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		slot.buffers[index] = buffer;
		if (slot.handles[index] < 0)
		{
			slot.handles[index] = heap.createStorageBuffer(vk, buffer.deviceAddress(), buffer.size());
		}
		else
		{
			heap.writeStorageBufferAt(vk, slot.handles[index], buffer.deviceAddress(), buffer.size());
		}
	}

	private static void recordSlot(VkCommandBuffer cmd, Slot slot)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, renderPipeline);
			ByteBuffer push = stack.malloc(48).order(ByteOrder.nativeOrder());
			RawVkPushData.putHandle(push, 0, slot.handles[BUF_PADDED]);
			RawVkPushData.putHandle(push, 8, slot.handles[BUF_BLOCKS]);
			RawVkPushData.putHandle(push, 16, slot.handles[BUF_TINTS]);
			RawVkPushData.putHandle(push, 24, slot.handles[BUF_RENDER_OUT]);
			RawVkPushData.putHandle(push, 32, slot.handles[BUF_RENDER_PARAMS]);
			push.putInt(40, 0);
			push.putInt(44, 0);
			push.position(48);
			push.flip();
			RawVkPushData.push(cmd, push, stack);
			VK12.vkCmdDispatch(cmd, GpuLodRenderColumns.WIDTH, GpuLodRenderColumns.WIDTH, 1);
		}
		computeBarrier(cmd);
		for (int pass = 0; pass < 2; pass++)
		{
			try (MemoryStack stack = MemoryStack.stackPush())
			{
				VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, jobPipeline);
				ByteBuffer push = stack.malloc(48).order(ByteOrder.nativeOrder());
				RawVkPushData.putHandle(push, 0, slot.handles[BUF_RENDER_OUT]);
				RawVkPushData.putHandle(push, 8, slot.handles[BUF_LIBRARY]);
				RawVkPushData.putHandle(push, 16, slot.handles[BUF_JOB_PARAMS]);
				RawVkPushData.putHandle(push, 24, slot.arenaHandle);
				RawVkPushData.putHandle(push, 32, slot.handles[BUF_JOB_SCRATCH]);
				push.putInt(40, pass);
				push.putInt(44, 0);
				push.position(48);
				push.flip();
				RawVkPushData.push(cmd, push, stack);
				if (pass == 0)
				{
					VK12.vkCmdDispatch(cmd, 1, 1, 1);
				}
				else
				{
					VK12.vkCmdDispatch(cmd, 5, 5, 1);
				}
			}
			computeBarrier(cmd);
		}
	}

	private static void finishFrame(ArrayList<Slot> recorded)
	{
		for (Slot slot : recorded)
		{
			Request req = slot.active;
			slot.active = null;
			slot.busy = false;
			if (slot.arenaHandle >= 0)
			{
				heap.retire(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, slot.arenaHandle, frameCounter + 4L);
				slot.arenaHandle = -1;
			}
			if (req == null)
			{
				continue;
			}
			if (req.pos == capturePos)
			{
				capturedJobWords = RawVkGpuMesher.readInputBlockWords(req.block);
			}
			if (isClosed(req))
			{
				RawVkGpuMesher.releaseInputBlock(req.block, 0L);
				DROPPED_CLOSED.incrementAndGet();
				continue;
			}
			RawVkGpuMesher.publishInputJob(req.pos, req.block, req.slices, req.hasNoSsao);
			PUBLISHED.incrementAndGet();
		}
	}

	private static void maybeLogStats()
	{
		if (frameCounter - lastStatsFrame < 600L)
		{
			return;
		}
		lastStatsFrame = frameCounter;
		if (ENQUEUED.get() == 0L)
		{
			return;
		}
		LOGGER.info("[rawvk] GPU render load stats: enqueued=" + ENQUEUED.get()
				+ " published=" + PUBLISHED.get()
				+ " pending=" + REQUESTS.size()
				+ " droppedClosed=" + DROPPED_CLOSED.get()
				+ " arenaFull=" + ARENA_FULL.get()
				+ " apiOverrideFallback=" + FALLBACK_API_OVERRIDE.get()
				+ " initFailed=" + INIT_FAILED.get());
	}

	private static boolean deviceIsCurrent(VulkanDevice device)
	{
		return device == deviceRef && renderPipeline != 0L && jobPipeline != 0L && heap != null;
	}

	private static boolean init(VulkanDevice device)
	{
		try
		{
			release();
			VkDevice newVk = device.vkDevice();
			VkPhysicalDevice newPhysicalDevice = RawVkRuntime.physicalDevice();
			if (newPhysicalDevice == null)
			{
				return false;
			}
			vk = newVk;
			physicalDevice = newPhysicalDevice;
			heap = DescriptorHeap.createResource(newVk, newPhysicalDevice, 0, HEAP_STORAGE_BUFFERS, 0);
			renderPipeline = createComputePipeline(newVk, RENDER_SHADER_SPV);
			jobPipeline = createComputePipeline(newVk, JOB_SHADER_SPV);
			slots = new Slot[SLOT_COUNT];
			for (int i = 0; i < SLOT_COUNT; i++) { slots[i] = new Slot(); }
			deviceRef = device;
			frameCounter = 0L;
			lastStatsFrame = 0L;
			LOGGER.info("[rawvk] GPU render load pipeline initialized");
			return true;
		}
		catch (Throwable t)
		{
			long n = INIT_FAILED.incrementAndGet();
			if (n <= 3)
			{
				LOGGER.error("[rawvk] GPU render load pipeline init failed", t);
			}
			deviceRef = null;
			vk = null;
			physicalDevice = null;
			heap = null;
			renderPipeline = 0L;
			jobPipeline = 0L;
			slots = null;
			return false;
		}
	}

	public static synchronized void release()
	{
		Request req;
		while ((req = REQUESTS.poll()) != null)
		{
			RawVkGpuMesher.releaseInputBlock(req.block, 0L);
		}
		if (slots != null)
		{
			for (Slot slot : slots)
			{
				for (RawVkHostBuffer buffer : slot.buffers)
				{
					if (buffer != null) { try { buffer.destroy(); } catch (Throwable ignored) { } }
				}
			}
			slots = null;
		}
		if (vk != null)
		{
			try
			{
				if (renderPipeline != 0L) { VK12.vkDestroyPipeline(vk, renderPipeline, null); }
			}
			catch (Throwable ignored) { }
			try
			{
				if (jobPipeline != 0L) { VK12.vkDestroyPipeline(vk, jobPipeline, null); }
			}
			catch (Throwable ignored) { }
			try
			{
				if (heap != null) { heap.destroy(vk); }
			}
			catch (Throwable ignored) { }
		}
		heap = null;
		renderPipeline = 0L;
		jobPipeline = 0L;
		vk = null;
		physicalDevice = null;
		deviceRef = null;
		slots = null;
	}

	private static long createComputePipeline(VkDevice device, String resource)
	{
		ByteBuffer spv = readSpv(resource);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spv);
			var moduleHandle = stack.callocLong(1);
			check(VK12.vkCreateShaderModule(device, moduleInfo, null, moduleHandle), "vkCreateShaderModule(" + resource + ")");
			long module = moduleHandle.get(0);
			try
			{
				VkPipelineShaderStageCreateInfo.Buffer stage = VkPipelineShaderStageCreateInfo.calloc(1, stack);
				stage.get(0).sType$Default().stage(VK12.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
				VkPipelineCreateFlags2CreateInfo flags2 = VkPipelineCreateFlags2CreateInfo.calloc(stack)
						.sType$Default()
						.flags(EXTDescriptorHeap.VK_PIPELINE_CREATE_2_DESCRIPTOR_HEAP_BIT_EXT);
				VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
				info.get(0).sType$Default()
						.pNext(flags2.address())
						.stage(stage.get(0))
						.layout(VK12.VK_NULL_HANDLE)
						.basePipelineHandle(VK12.VK_NULL_HANDLE)
						.basePipelineIndex(-1);
				var handle = stack.callocLong(1);
				check(VK12.vkCreateComputePipelines(device, VK12.VK_NULL_HANDLE, info, null, handle),
						"vkCreateComputePipelines(" + resource + ")");
				return handle.get(0);
			}
			finally
			{
				VK12.vkDestroyShaderModule(device, module, null);
			}
		}
		finally
		{
			MemoryUtil.memFree(spv);
		}
	}

	private static ByteBuffer readSpv(String resource)
	{
		try (InputStream in = RawVkGpuRenderLoader.class.getResourceAsStream(resource))
		{
			if (in == null)
			{
				throw new IllegalStateException("missing Slang SPIR-V resource: " + resource);
			}
			byte[] bytes = in.readAllBytes();
			ByteBuffer buffer = MemoryUtil.memAlloc(bytes.length);
			buffer.put(bytes).flip();
			return buffer;
		}
		catch (IOException e)
		{
			throw new IllegalStateException("failed to read Slang SPIR-V resource: " + resource, e);
		}
	}

	private static void computeBarrier(VkCommandBuffer cmd)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT);
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
			VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dependency);
		}
	}

	private static void copyInts(long pointer, int[] source, int count)
	{
		ByteBuffer buffer = MemoryUtil.memByteBuffer(pointer, count * 4);
		IntBuffer ints = buffer.asIntBuffer();
		ints.put(source, 0, count);
	}

	private static void check(int result, String what)
	{
		if (result != VK12.VK_SUCCESS)
		{
			throw new IllegalStateException(what + " failed: " + result);
		}
	}

	//====================//
	// loading helpers    //
	//====================//

	/** Mirrors LodRenderSection#countTerrainColumns(FullDataSourceV2) on a GLS1 center section. */
	public static int[] countTerrainColumns(int[] center)
	{
		int[] columnCounts = new int[5];
		int childWidth = 32;
		for (int x = 0; x < 64; x += 2)
		{
			for (int z = 0; z < 64; z += 2)
			{
				int childIndex = (x / childWidth) + ((z / childWidth) * 2);
				boolean parentColumnHasTerrain = false;
				for (int columnX = x; columnX < x + 2; columnX++)
				{
					for (int columnZ = z; columnZ < z + 2; columnZ++)
					{
						int column = columnX + columnZ * 64;
						int count = GpuLodSection.columnCount(center, column);
						if (count > 0 && isFirstPointNonEmpty(center, column))
						{
							columnCounts[childIndex]++;
							parentColumnHasTerrain = true;
						}
					}
				}
				if (parentColumnHasTerrain)
				{
					columnCounts[4]++;
				}
			}
		}
		return columnCounts;
	}

	private static boolean isFirstPointNonEmpty(int[] words, int column)
	{
		int start = GpuLodSection.columnPointStart(words, column);
		int word0 = words[start];
		int word1 = words[start + 1];
		return word0 != 0 || word1 != 0;
	}

	public static boolean hasPlaceholders(int[] center)
	{
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int genStep = (GpuLodSection.columnWord1(center, c) >>> 16) & 0xFF;
			if (genStep == 0xFF)
			{
				return true;
			}
		}
		return false;
	}
}
