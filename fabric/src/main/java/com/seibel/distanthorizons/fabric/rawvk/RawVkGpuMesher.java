package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.api.enums.config.EDhApiGrassSideRendering;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiDebugRendering;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainVertexFormat;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTransparency;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.render.ColumnRenderSource;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.ColumnRenderBufferBuilder;
import com.seibel.distanthorizons.core.dataObjects.render.bufferBuilding.LodQuadBuilder;
import com.seibel.distanthorizons.core.dataObjects.render.textures.BlockRenderRegistry;
import com.seibel.distanthorizons.core.dataObjects.render.textures.BlockRenderSet;
import com.seibel.distanthorizons.core.dataObjects.render.textures.DhBlockModelQuad;
import com.seibel.distanthorizons.core.dataObjects.render.textures.DhModelQuadTable;
import com.seibel.distanthorizons.core.dataObjects.render.textures.SideShape;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryUtil;

/**
 * Stage 4b: CPU side of GPU meshing. Copies a render section's ColumnRenderSource data
 * (plus adjacent/diagonal columns, block render sets, model quads and shading config)
 * into a compact int[] job that the render thread uploads and turns into quad records
 * with the terrain_mesh.slang compute shader.
 */
public final class RawVkGpuMesher
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static final IWrapperFactory WRAPPER_FACTORY = SingletonInjector.INSTANCE.get(IWrapperFactory.class);
	private static final boolean ENABLED = !"false".equals(System.getProperty("rawvk.gpuMesh", "true"));
	private static final boolean LOAD_TIMING = Boolean.getBoolean("rawvk.loadTiming");
	private static final AtomicLong PACK_NS = new AtomicLong();
	private static final AtomicLong PACK_PAL_NS = new AtomicLong();
	private static final AtomicLong PACK_ALLOC_NS = new AtomicLong();
	private static final AtomicLong PACK_TABLE_NS = new AtomicLong();
	private static final AtomicLong PACK_GRID_NS = new AtomicLong();
	private static final AtomicLong PACK_CALLS = new AtomicLong();
	private static final AtomicLong PACK_WORDS = new AtomicLong();

	/** RawVK experiment: GPU mesh job packing phase timings (enabled with -Drawvk.loadTiming=true). */
	public static String rawvkMeshPackTimingSummary()
	{
		if (!LOAD_TIMING) { return null; }
		long n = Math.max(1L, PACK_CALLS.get());
		return "packMs(total=" + fmtMs(PACK_NS.get(), n)
				+ " palette=" + fmtMs(PACK_PAL_NS.get(), n)
				+ " alloc=" + fmtMs(PACK_ALLOC_NS.get(), n)
				+ " table=" + fmtMs(PACK_TABLE_NS.get(), n)
				+ " grid=" + fmtMs(PACK_GRID_NS.get(), n) + ")"
				+ " packWordsAvg=" + (PACK_WORDS.get() / n)
				+ " packCalls=" + PACK_CALLS.get();
	}
	private static String fmtMs(long ns, long count) { return String.format(java.util.Locale.ROOT, "%.2f", ns / 1_000_000.0 / count); }

	// ---- job word layout (must match terrain_mesh.slang) ----
	public static final int GRID = 66;
	public static final int HEADER_WORDS = 32;
	public static final int SET_WORDS = 24;
	public static final int MODEL_WORDS = 12;
	public static final int COL_WORDS = 4;
	public static final int POINT_WORDS = 4;
	public static final int SETS_PER_SLOT = 4;
	// Paged record arena: fixed-size pages are assigned to slots by the CPU in a page table
	// stored in the host-visible mesh counts buffer. A slot's per-pass maximum pages are
	// reserved before dispatch and unused tail pages are returned to the pool once the job
	// has settled. Pages come from lazily allocated slabs; empty slabs are released.
	public static final int PAGE_RECORDS = 2048;
	public static final int PAGE_SHIFT = 11;
	// Observed per-section peaks under EXTREME play/zoom: opaque 55896, noSSAO 58220, transparent 9778.
	// noSSAO pages raised 28->40 (81920 records) after one cap hit (58220 > 57344, lost=876).
	// Keep the shader constants in terrain_mesh.slang and dh_gpu_types.slangh
	// in sync with these values (CPU and GPU index the same page table).
	public static final int OPAQUE_PAGES = 128;
	public static final int NOSSAO_PAGES = 64;
	public static final int TRANSPARENT_PAGES = 96;
	public static final int SLOT_PAGES = OPAQUE_PAGES + NOSSAO_PAGES + TRANSPARENT_PAGES;
	public static final int OPAQUE_MAX_RECORDS = OPAQUE_PAGES * PAGE_RECORDS;
	public static final int NOSSAO_MAX_RECORDS = NOSSAO_PAGES * PAGE_RECORDS;
	public static final int TRANSPARENT_MAX_RECORDS = TRANSPARENT_PAGES * PAGE_RECORDS;
	// EXTREME horizontal quality at a 512-chunk radius loads 3k+ sections:
	// 8192 slots and 160 lazy slabs of 1<<20 records (512 pages/slab, up to ~5.4 GiB record arena)
	// leave headroom above the observed 45007 pages on flyZoom.
	// Keep MESH_PAGE_TABLE_BASE_WORD / MESH_LOST_WORD in dh_gpu_types.slangh and
	// terrain_mesh.slang in sync with MAX_SLOTS * SLOT_COUNTER_WORDS.
	public static final int MAX_SLOTS = 8192;
	public static final int SLAB_RECORDS = 1 << 20;
	public static final int SLAB_PAGES = SLAB_RECORDS / PAGE_RECORDS;
	public static final int MAX_SLABS = 160;
	public static final int MAX_PAGES = MAX_SLABS * SLAB_PAGES;
	/** Per-slot layout: 3 pass counts, 3 spare, 3 pass minY, 3 pass maxY, 4 spare words. */
	public static final int SLOT_COUNTER_WORDS = 16;
	public static final int SLOT_MIN_Y_WORD = 6;
	public static final int SLOT_MAX_Y_WORD = 9;
	public static final int CONTROL_BASE_WORD = MAX_SLOTS * SLOT_COUNTER_WORDS;
	public static final int LOST_WORD = CONTROL_BASE_WORD;
	public static final int PAGE_TABLE_BASE_WORD = CONTROL_BASE_WORD + 8;
	public static final int PAGE_TABLE_WORDS = MAX_SLOTS * SLOT_PAGES;
	/** Per-frame batch job table: (baseWord, slot) pairs in the mesh counts buffer. */
	public static final int JOB_TABLE_BASE_WORD = PAGE_TABLE_BASE_WORD + PAGE_TABLE_WORDS;
	public static final int JOB_TABLE_FRAME_SLOTS = 4;
	public static final int JOB_TABLE_JOBS_PER_FRAME = 16;
	public static final int JOB_TABLE_ENTRY_WORDS = 2;
	public static final int MESH_COUNTS_WORDS = JOB_TABLE_BASE_WORD
			+ JOB_TABLE_FRAME_SLOTS * JOB_TABLE_JOBS_PER_FRAME * JOB_TABLE_ENTRY_WORDS;

	// header indices
	public static final int H_MIN_X = 0;
	public static final int H_MIN_Z = 1;
	public static final int H_WORLD_MIN_Y = 2;
	public static final int H_DATA_DETAIL = 3;
	public static final int H_BLOCK_WIDTH = 4;
	public static final int H_SECTION_WIDTH = 5;
	public static final int H_VERTICAL_SLICES = 6;
	public static final int H_FLAGS = 7;
	public static final int H_CAVE_CULL_MAX_Y = 8;
	public static final int H_SATURATION = 9;
	public static final int H_BRIGHTNESS = 10;
	public static final int H_DIRT_COLOR = 11;
	public static final int H_WATER_SET = 12;
	public static final int H_WATER_BLOCK_ID = 13;
	public static final int H_SHADE0 = 14;
	public static final int H_SET_COUNT = 20;
	public static final int H_MODEL_COUNT = 21;
	public static final int H_SET_OFFSET = 22;
	public static final int H_MODEL_OFFSET = 23;
	public static final int H_COL_OFFSET = 24;
	public static final int H_POINT_OFFSET = 25;
	public static final int H_SIDE_HIDDEN_OFFSET = 26;
	public static final int H_SIDE_HIDDEN_COUNT = 27;
	// flags
	public static final int F_DO_TRANSPARENCY = 1 << 0;
	public static final int F_LOWER_FLUID = 1 << 1;
	public static final int F_DRAW_MODELS = 1 << 2;
	public static final int F_USES_TEXTURES = 1 << 3;
	public static final int F_CAVE_CULLING = 1 << 4;
	public static final int F_GRASS_MODE_SHIFT = 5;

	public static final ConcurrentLinkedQueue<GpuMeshJob> PENDING = new ConcurrentLinkedQueue<>();
	public static final ConcurrentLinkedQueue<CloseEvent> CLOSED = new ConcurrentLinkedQueue<>();
	private static final ConcurrentHashMap<Long, GpuMeshJob> LATEST = new ConcurrentHashMap<>();
	private static final ConcurrentHashMap<Long, Long> CLOSED_SEQUENCE = new ConcurrentHashMap<>();
	private static final ReentrantReadWriteLock SCRATCH_LOCK = new ReentrantReadWriteLock();
	private static final java.util.Set<BuilderScratch> SCRATCHES = ConcurrentHashMap.newKeySet();
	private static final AtomicLong SEQUENCE = new AtomicLong();
	private static final AtomicLong HANDLED_COUNT = new AtomicLong();
	private static final AtomicLong FAILED_COUNT = new AtomicLong();
	private static final AtomicLong INPUT_FULL_COUNT = new AtomicLong();

	// ---- mapped job input arena (loaders write directly; render thread only dispatches offsets) ----
	// 512 MiB: 256 MiB still hit 'input arena full' CPU-fallback bursts at the start of a
	// 512-chunk EXTREME load (loaders outrun the 16-jobs/frame dispatch; each fallback section
	// goes through the CPU mesher and costs ~0.2 ms/section amortized).
	public static final int INPUT_ARENA_BYTES = 512 * 1024 * 1024;
	private static final Object INPUT_LOCK = new Object();
	/** Guards the lifetime of the mapped arena pointer: packers hold the read lock while
	 *  writing, init/release take the write lock so the mapping cannot vanish underneath them. */
	private static final ReentrantReadWriteLock INPUT_ARENA_LOCK = new ReentrantReadWriteLock();
	private static long inputArenaPointer = 0L;
	private static int inputArenaCapacityWords = 0;
	private static int inputArenaBumpWord = 0;
	private static final ArrayList<InputBlock> inputFreeBlocks = new ArrayList<>();
	private static final ArrayList<InputBlock> inputRetiredBlocks = new ArrayList<>();

	public static final class InputBlock
	{
		final int startWord;
		final int words;
		long freeAtFrame = 0L;
		boolean released = false;

		InputBlock(int startWord, int words)
		{
			this.startWord = startWord;
			this.words = words;
		}
	}

	private static final class BuilderScratch
	{
		final ArrayList<BlockRenderSet> sets = new ArrayList<>();
		final IdentityHashMap<BlockRenderSet, Integer> setIndexBySet = new IdentityHashMap<>();
		final int[][] paletteMaps = new int[9][];
		final int[][] adjPaletteMap = new int[4][];
		final int[][][] diagPaletteMap = new int[2][2][];
		final boolean[] adjUsable = new boolean[4];
		final boolean[][] diagUsable = new boolean[2][2];
		long[] pointScratch = new long[128];
		/** Ordinary (cpu-cached) native buffer used to pack a job before one sequential arena copy. */
		ByteBuffer packBuffer = null;
		long packPointer = 0L;
		int packCapacityWords = 0;

		long ensurePackBuffer(int words)
		{
			if (words > this.packCapacityWords)
			{
				if (this.packBuffer != null)
				{
					MemoryUtil.memFree(this.packBuffer);
				}
				int capacity = Math.max(words, Math.max(4096, this.packCapacityWords * 2));
				capacity = (capacity + 3) & ~3;
				this.packBuffer = MemoryUtil.memAlloc(capacity * 4);
				this.packPointer = MemoryUtil.memAddress(this.packBuffer);
				this.packCapacityWords = capacity;
				SCRATCHES.add(this);
			}
			return this.packPointer;
		}

		void release()
		{
			if (this.packBuffer != null)
			{
				MemoryUtil.memFree(this.packBuffer);
				this.packBuffer = null;
			}
			this.packPointer = 0L;
			this.packCapacityWords = 0;
		}
	}

	private static final ThreadLocal<BuilderScratch> SCRATCH = ThreadLocal.withInitial(() -> {
		BuilderScratch scratch = new BuilderScratch();
		SCRATCHES.add(scratch);
		return scratch;
	});
	private static final long INPUT_BLOCK_MIN_SPLIT_WORDS = 4096L;

	private static final class WordSink
	{
		final long pointer;
		WordSink(long pointer) { this.pointer = pointer; }
		void put(int index, int value) { MemoryUtil.memPutInt(this.pointer + (long) index * 4L, value); }
		void putLong(int index, long value) { MemoryUtil.memPutLong(this.pointer + (long) index * 4L, value); }
	}

	public static void initInputArena(long mappedPointer, int capacityBytes)
	{
		INPUT_ARENA_LOCK.writeLock().lock();
		try
		{
			synchronized (INPUT_LOCK)
			{
				inputArenaPointer = mappedPointer;
				inputArenaCapacityWords = capacityBytes / 4;
				inputArenaBumpWord = 0;
				inputFreeBlocks.clear();
				inputRetiredBlocks.clear();
			}
		}
		finally
		{
			INPUT_ARENA_LOCK.writeLock().unlock();
		}
	}

	public static void releaseInputArena()
	{
		SCRATCH_LOCK.writeLock().lock();
		try
		{
			for (BuilderScratch scratch : SCRATCHES)
			{
				scratch.release();
			}
			SCRATCHES.clear();
		}
		finally
		{
			SCRATCH_LOCK.writeLock().unlock();
		}
		INPUT_ARENA_LOCK.writeLock().lock();
		try
		{
			synchronized (INPUT_LOCK)
			{
				inputArenaPointer = 0L;
				inputArenaCapacityWords = 0;
				inputArenaBumpWord = 0;
				inputFreeBlocks.clear();
				inputRetiredBlocks.clear();
			}
		}
		finally
		{
			INPUT_ARENA_LOCK.writeLock().unlock();
		}
	}

	private static InputBlock allocateInputBlock(int words)
	{
		// terrain_mesh.slang reads points as uint4; every job block must stay 16B-aligned.
		words = (words + 3) & ~3;
		synchronized (INPUT_LOCK)
		{
			if (inputArenaPointer == 0L || words <= 0 || words > inputArenaCapacityWords)
			{
				return null;
			}
			for (int i = 0; i < inputFreeBlocks.size(); i++)
			{
				InputBlock free = inputFreeBlocks.get(i);
				if (free.words < words)
				{
					continue;
				}
				inputFreeBlocks.remove(i);
				if (free.words - words >= INPUT_BLOCK_MIN_SPLIT_WORDS)
				{
					inputFreeBlocks.add(new InputBlock(free.startWord + words, free.words - words));
					return new InputBlock(free.startWord, words);
				}
				// Too small to split: hand back the whole block so the tail is not lost forever.
				// GpuMeshJob.inputWords still records the exact words written by this job.
				return new InputBlock(free.startWord, free.words);
			}
			if (inputArenaBumpWord + words <= inputArenaCapacityWords)
			{
				int start = inputArenaBumpWord;
				inputArenaBumpWord += words;
				return new InputBlock(start, words);
			}
			return null;
		}
	}

	/** Returns a block to the free list; if freeAtFrame > 0 the block is pinned until the GPU is done. */
	public static void releaseInputBlock(InputBlock block, long freeAtFrame)
	{
		if (block == null)
		{
			return;
		}
		synchronized (INPUT_LOCK)
		{
			if (block.released)
			{
				return;
			}
			block.released = true;
			if (freeAtFrame <= 0L)
			{
				inputFreeBlocks.add(block);
			}
			else
			{
				block.freeAtFrame = freeAtFrame;
				inputRetiredBlocks.add(block);
			}
		}
	}

	public static void reclaimInputBlocks(long frame)
	{
		synchronized (INPUT_LOCK)
		{
			boolean changed = false;
			for (int i = inputRetiredBlocks.size() - 1; i >= 0; i--)
			{
				InputBlock block = inputRetiredBlocks.get(i);
				if (block.freeAtFrame <= frame)
				{
					inputRetiredBlocks.remove(i);
					inputFreeBlocks.add(block);
					changed = true;
				}
			}
			if (changed && inputFreeBlocks.size() > 1)
			{
				inputFreeBlocks.sort((a, b) -> Integer.compare(a.startWord, b.startWord));
				for (int i = inputFreeBlocks.size() - 1; i > 0; i--)
				{
					InputBlock left = inputFreeBlocks.get(i - 1);
					InputBlock right = inputFreeBlocks.get(i);
					if (left.startWord + left.words == right.startWord)
					{
						inputFreeBlocks.set(i - 1, new InputBlock(left.startWord, left.words + right.words));
						inputFreeBlocks.remove(i);
					}
				}
			}
		}
	}

	private RawVkGpuMesher() { }

	public static final class GpuMeshJob
	{
		public final long pos;
		public final long sequence;
		public final InputBlock input;
		public final int inputBaseWord;
		public final int inputWords;
		public final int verticalSlices;
		public final boolean hasNoSsao;

		GpuMeshJob(long pos, long sequence, InputBlock input, int inputBaseWord, int inputWords,
				int verticalSlices, boolean hasNoSsao)
		{
			this.pos = pos;
			this.sequence = sequence;
			this.input = input;
			this.inputBaseWord = inputBaseWord;
			this.inputWords = inputWords;
			this.verticalSlices = verticalSlices;
			this.hasNoSsao = hasNoSsao;
		}
	}

	public static final class CloseEvent
	{
		public final long pos;
		public final long sequence;
		CloseEvent(long pos, long sequence) { this.pos = pos; this.sequence = sequence; }
	}

	public static boolean isEnabled()
	{
		return ENABLED && RawVkGpuTerrainRenderer.INSTANCE.gpuMeshWanted();
	}

	/** called from LodRenderSection.close (any thread) */
	public static void onSectionClosed(long pos)
	{
		long sequence = SEQUENCE.incrementAndGet();
		CLOSED_SEQUENCE.merge(pos, sequence, Math::max);
		CLOSED.add(new CloseEvent(pos, sequence));
	}

	/** true if any pending work exists (for quick checks) */
	public static boolean hasPendingWork()
	{
		return !PENDING.isEmpty() || !CLOSED.isEmpty();
	}

	private static int[] paletteMap(ColumnRenderSource src, int dataDetail, BuilderScratch scratch, int slot)
	{
		if (src == null || src.getDataDetailLevel() != dataDetail || !src.hasSetIds())
		{
			return null;
		}
		int paletteSize = src.getPaletteSize();
		int[] map = scratch.paletteMaps[slot];
		if (map == null || map.length < paletteSize)
		{
			map = new int[Math.max(paletteSize, 16)];
			scratch.paletteMaps[slot] = map;
		}
		ArrayList<BlockRenderSet> sets = scratch.sets;
		IdentityHashMap<BlockRenderSet, Integer> setIndexBySet = scratch.setIndexBySet;
		for (int i = 0; i < paletteSize; i++)
		{
			BlockRenderSet set = BlockRenderRegistry.INSTANCE.getRenderSet(src.getPaletteSetId(i));
			if (set == null)
			{
				map[i] = 0xFFFF;
				continue;
			}
			Integer existing = setIndexBySet.get(set);
			if (existing == null)
			{
				existing = sets.size();
				sets.add(set);
				setIndexBySet.put(set, existing);
			}
			map[i] = existing;
		}
		return map;
	}

	/**
	 * Tries to turn a section build into a GPU mesh job. Returns false when the CPU
	 * ColumnRenderBufferBuilder path should run instead (unsupported format/config or failure).
	 */
	public static boolean tryHandle(
			LodQuadBuilder quadBuilder, ColumnRenderSource source, IClientLevelWrapper level,
			AbstractDhApiRenderDefinition renderDefinition, ColumnRenderSource[] adjRegions,
			ColumnRenderSource[][] diagRegions, boolean[] isSameDetailLevel)
	{
		if (!isEnabled() || source == null)
		{
			return false;
		}
		InputBlock allocatedBlock = null;
		ReentrantReadWriteLock.ReadLock arenaReadLock = INPUT_ARENA_LOCK.readLock();
		boolean arenaReadLockHeld = false;
		ReentrantReadWriteLock.ReadLock scratchReadLock = SCRATCH_LOCK.readLock();
		scratchReadLock.lock();
		long seq = SEQUENCE.incrementAndGet();
		try
		{
			if (renderDefinition.getTerrainVertexFormat() != EDhApiTerrainVertexFormat.INDEXED_POS_TEXTURE_SIZE_COLORS_OFFSET_BLOCK_MATERIAL_META)
			{
				return false;
			}
			if (Config.Client.Advanced.Debugging.debugRenderingColors.get() != EDhApiDebugRendering.OFF
					|| Config.Client.Advanced.Debugging.ColumnBuilderDebugging.columnBuilderDebugEnable.get())
			{
				return false;
			}
			byte dataDetail = source.getDataDetailLevel();
			int verticalSlices = source.maxVerticalSliceCount;
			if (verticalSlices <= 0)
			{
				return false;
			}
			int blockWidth = DhSectionPos.getDetailLevelWidthInBlocks(dataDetail);
			int sectionWidth = blockWidth * ColumnRenderSource.WIDTH;

			boolean doTransparency = Config.Client.Advanced.Graphics.Quality.transparency.get() == EDhApiTransparency.COMPLETE;
			boolean drawModels = BlockRenderRegistry.modelsDrawnAtDetailLevel(dataDetail, renderDefinition);
			boolean usesTextures = source.usesTextures();
			boolean caveCulling = Config.Client.Advanced.Graphics.Culling.enableCaveCulling.get();
			int caveCullingMaxY = caveCulling
					? Config.Client.Advanced.Graphics.Culling.caveCullingHeight.get() - level.getMinHeight()
					: Integer.MIN_VALUE;
			int grassMode = Config.Client.Advanced.Graphics.Quality.grassSideRendering.get().ordinal();

			long tStart = LOAD_TIMING ? System.nanoTime() : 0L;
			long tPhase = tStart;
			long tPal = 0L, tAlloc = 0L, tTable = 0L, tGrid = 0L;
			BuilderScratch scratch = SCRATCH.get();
			ArrayList<BlockRenderSet> sets = scratch.sets;
			IdentityHashMap<BlockRenderSet, Integer> setIndexBySet = scratch.setIndexBySet;
			sets.clear();
			setIndexBySet.clear();
			int[][] adjPaletteMap = scratch.adjPaletteMap;
			int[][][] diagPaletteMap = scratch.diagPaletteMap;
			boolean[] adjUsable = scratch.adjUsable;
			boolean[][] diagUsable = scratch.diagUsable;
			Arrays.fill(adjUsable, false);
			for (boolean[] row : diagUsable) { Arrays.fill(row, false); }
			Arrays.fill(adjPaletteMap, null);
			for (int[][] row : diagPaletteMap) { Arrays.fill(row, null); }
			int[] ownPaletteMap = paletteMap(source, dataDetail, scratch, 0);
			for (int ci = 0; ci < 4; ci++)
			{
				ColumnRenderSource adj = adjRegions != null && ci < adjRegions.length ? adjRegions[ci] : null;
				if (adj != null && adj.getDataDetailLevel() == dataDetail && adj.maxVerticalSliceCount == verticalSlices)
				{
					adjUsable[ci] = true;
					adjPaletteMap[ci] = paletteMap(adj, dataDetail, scratch, 1 + ci);
				}
			}
			for (int wx = 0; wx < 2; wx++)
			{
				for (int nz = 0; nz < 2; nz++)
				{
					ColumnRenderSource diag = diagRegions != null && diagRegions.length > wx && diagRegions[wx].length > nz
							? diagRegions[wx][nz] : null;
					if (diag != null && diag.getDataDetailLevel() == dataDetail && diag.maxVerticalSliceCount == verticalSlices)
					{
						diagUsable[wx][nz] = true;
						diagPaletteMap[wx][nz] = paletteMap(diag, dataDetail, scratch, 5 + wx * 2 + nz);
					}
				}
			}

			if (LOAD_TIMING) { long now = System.nanoTime(); tPal = now - tPhase; tPhase = now; }
			int waterSetIndex = -1;
			int waterBlockId = 0;
			if (drawModels)
			{
				IBlockStateWrapper water = WRAPPER_FACTORY.getWaterBlockStateWrapper(level);
				if (water != null)
				{
					short waterSetId = BlockRenderRegistry.INSTANCE.getOrRegisterBlockStateSetId(water, level);
					BlockRenderSet waterSet = BlockRenderRegistry.INSTANCE.getRenderSet(waterSetId);
					if (waterSet != null)
					{
						Integer existing = setIndexBySet.get(waterSet);
						if (existing == null)
						{
							existing = sets.size();
							sets.add(waterSet);
							setIndexBySet.put(waterSet, existing);
						}
						waterSetIndex = existing;
					}
					waterBlockId = renderDefinition.getBlockId(water);
				}
			}

			// count model quads
			int modelCount = 0;
			for (BlockRenderSet set : sets)
			{
				modelCount += set.modelQuads.length;
			}
			int modelSetCount = 0;
			for (BlockRenderSet set : sets)
			{
				if (set.modelQuads.length > 0) { modelSetCount++; }
			}
			int setOffset = HEADER_WORDS;
			int modelOffset = setOffset + sets.size() * SET_WORDS;
			int colOffset = modelOffset + modelCount * MODEL_WORDS;
			int pointOffset = colOffset + GRID * GRID * COL_WORDS;
			int sideHiddenOffset = pointOffset + GRID * GRID * verticalSlices * POINT_WORDS;
			// terrain_mesh.slang reads points as uint4: every job block must start 16B-aligned (4 words).
			int totalWords = (sideHiddenOffset + modelSetCount * modelSetCount + 3) & ~3;
			long packPointer = scratch.ensurePackBuffer(totalWords);
			MemoryUtil.memSet(packPointer, 0, (long) totalWords * 4L);
			WordSink words = new WordSink(packPointer);
			float saturation = Config.Client.Advanced.Graphics.Quality.saturationMultiplier.get();
			float brightness = Config.Client.Advanced.Graphics.Quality.brightnessMultiplier.get();

			// header
			words.put(H_MIN_X, DhSectionPos.getMinCornerBlockX(source.pos));
			words.put(H_MIN_Z, DhSectionPos.getMinCornerBlockZ(source.pos));
			words.put(H_WORLD_MIN_Y, level.getMinHeight());
			words.put(H_DATA_DETAIL, dataDetail);
			words.put(H_BLOCK_WIDTH, blockWidth);
			words.put(H_SECTION_WIDTH, sectionWidth);
			words.put(H_VERTICAL_SLICES, verticalSlices);
			words.put(H_FLAGS, (doTransparency ? F_DO_TRANSPARENCY : 0)
					| F_LOWER_FLUID
					| (drawModels ? F_DRAW_MODELS : 0)
					| (usesTextures ? F_USES_TEXTURES : 0)
					| (caveCulling ? F_CAVE_CULLING : 0)
					| ((grassMode & 7) << F_GRASS_MODE_SHIFT));
			words.put(H_CAVE_CULL_MAX_Y, caveCullingMaxY);
			words.put(H_SATURATION, Float.floatToRawIntBits(saturation));
			words.put(H_BRIGHTNESS, Float.floatToRawIntBits(brightness));
			words.put(H_DIRT_COLOR, level.getDirtBlockColor());
			words.put(H_WATER_SET, waterSetIndex);
			words.put(H_WATER_BLOCK_ID, waterBlockId);
			for (EDhDirection dir : EDhDirection.ALL)
			{
				words.put(H_SHADE0 + dir.faceIndex, Float.floatToRawIntBits(level.getShade(dir)));
			}
			words.put(H_SET_COUNT, sets.size());
			words.put(H_MODEL_COUNT, modelCount);
			words.put(H_SET_OFFSET, setOffset);
			words.put(H_MODEL_OFFSET, modelOffset);
			words.put(H_COL_OFFSET, colOffset);
			words.put(H_POINT_OFFSET, pointOffset);
			words.put(H_SIDE_HIDDEN_OFFSET, sideHiddenOffset);
			words.put(H_SIDE_HIDDEN_COUNT, modelSetCount);

			// set + model tables
			int modelCursor = 0;
			int[] compactSetIndex = new int[sets.size()];
			int modelSetCursor = 0;
			for (int si = 0; si < sets.size(); si++)
			{
				BlockRenderSet set = sets.get(si);
				compactSetIndex[si] = set.modelQuads.length > 0 ? modelSetCursor++ : 0;
				int off = setOffset + si * SET_WORDS;
				IBlockStateWrapper blockState = set.blockState;
				int flags = (blockState.isWaterlogged() ? 1 : 0) | (set.isFlatNearSide ? 2 : 0);
				for (EDhDirection dir : EDhDirection.ALL)
				{
					if (blockState.isFaceFull(dir)) { flags |= 1 << (3 + dir.faceIndex); }
				}
				int tileCount = Math.min(set.faceTileIds.length, 10);
				flags |= (tileCount & 0x1F) << 9;
				words.put(off, flags);
				words.put(off + 22, compactSetIndex[si]);
				words.put(off + 1, modelCursor);
				words.put(off + 2, set.modelQuads.length);
				words.put(off + 3, Float.floatToRawIntBits(blockState.getMaxHorizontalModelOffset()));
				words.put(off + 4, Float.floatToRawIntBits(blockState.getMaxVerticalModelOffset()));
				for (int f = 0; f < 6; f++)
				{
					int faceColor = set.faceColors[f];
					// Bake the saturation/brightness settings here so the GPU mesher doesn't convert HSV per face/quad.
					words.put(off + 5 + f, faceColor == 0 ? 0 : ColumnRenderBufferBuilder.applyColorSettings(faceColor, saturation, brightness));
				}
				for (int t = 0; t < 10; t += 2)
				{
					int t0 = t < tileCount ? set.faceTileIds[t] & 0xFFFF : 0;
					int t1 = (t + 1) < tileCount ? set.faceTileIds[t + 1] & 0xFFFF : 0;
					words.put(off + 11 + t / 2, t0 | (t1 << 16));
				}
				for (EDhDirection sideDir : EDhDirection.ALL)
				{
					int side = sideDir.faceIndex;
					SideShape shape = set.getSideShape(sideDir);
					int code = -1;
					if (shape != null)
					{
						DhBlockModelQuad piece = shape.uncoveredFacePiece;
						code = (piece == null) ? 0 : DhModelQuadTable.INSTANCE.getOrAddIndex(piece) + 1;
					}
					words.put(off + 16 + side, code);
				}
				for (int q = 0; q < set.modelQuads.length; q++)
				{
					DhBlockModelQuad quad = set.modelQuads[q];
					int mo = modelOffset + (modelCursor + q) * MODEL_WORDS;
					for (int c = 0; c < 4; c++)
					{
						int px = quad.cornerPositions[c * 3];
						int py = quad.cornerPositions[c * 3 + 1];
						int pz = quad.cornerPositions[c * 3 + 2];
						words.put(mo + c, (px & 0x1FF) | ((py & 0x1FF) << 9) | ((pz & 0x1FF) << 18));
					}
					int u0 = quad.cornerUvBytes[0] & 0xFF, v0 = quad.cornerUvBytes[1] & 0xFF;
					int u1 = quad.cornerUvBytes[2] & 0xFF, v1 = quad.cornerUvBytes[3] & 0xFF;
					int u2 = quad.cornerUvBytes[4] & 0xFF, v2 = quad.cornerUvBytes[5] & 0xFF;
					int u3 = quad.cornerUvBytes[6] & 0xFF, v3 = quad.cornerUvBytes[7] & 0xFF;
					words.put(mo + 4, u0 | (v0 << 8) | (u1 << 16) | (v1 << 24));
					words.put(mo + 5, u2 | (v2 << 8) | (u3 << 16) | (v3 << 24));
					int qflags = (quad.cullDirection == null ? 7 : quad.cullDirection.faceIndex)
							| (quad.shadeDirection.faceIndex << 3)
							| (quad.ambientOcclusion ? 1 << 6 : 0)
							| (quad.tinted ? 1 << 7 : 0)
							| (quad.texture.hasClearPixels() ? 1 << 8 : 0);
					words.put(mo + 6, qflags);
					int tileId = usesTextures ? (set.modelQuadTileIds[q] & 0xFFFF) : 0;
					words.put(mo + 7, (quad.packedNormal & 0xFFFF) | (tileId << 16));
					int quadColor = set.modelQuadColors[q];
					words.put(mo + 8, quadColor == 0 ? 0 : ColumnRenderBufferBuilder.applyColorSettings(quadColor, saturation, brightness));
					words.put(mo + 9, DhModelQuadTable.INSTANCE.getOrAddIndex(quad));
				}
				modelCursor += set.modelQuads.length;
			}

			if (modelSetCount > 0)
			{
				for (int ai = 0; ai < sets.size(); ai++)
				{
					BlockRenderSet setA = sets.get(ai);
					if (setA.modelQuads.length == 0) { continue; }
					for (int bi = 0; bi < sets.size(); bi++)
					{
						BlockRenderSet setB = sets.get(bi);
						if (setB.modelQuads.length == 0) { continue; }
						int mask = 0;
						for (EDhDirection side : EDhDirection.ALL)
						{
							if (setA.isSideHiddenBy(setB, side)) { mask |= 1 << side.faceIndex; }
						}
						words.put(sideHiddenOffset + compactSetIndex[ai] * modelSetCount + compactSetIndex[bi], mask);
					}
				}
			}

			if (LOAD_TIMING) { long now = System.nanoTime(); tTable = now - tPhase; tPhase = now; }
			// padded column grid + points
			for (int gz = 0; gz < GRID; gz++)
			{
				for (int gx = 0; gx < GRID; gx++)
				{
					int rx = gx - 1;
					int rz = gz - 1;
					ColumnRenderSource src = null;
					int sx = 0, sz = 0;
					int[] palette = null;
					if (rx >= 0 && rx < 64 && rz >= 0 && rz < 64)
					{
						src = source; sx = rx; sz = rz; palette = ownPaletteMap;
					}
					else if (rx == -1 && rz >= 0 && rz < 64 && adjUsable[EDhDirection.WEST.compassIndex])
					{
						src = adjRegions[EDhDirection.WEST.compassIndex]; sx = 63; sz = rz; palette = adjPaletteMap[EDhDirection.WEST.compassIndex];
					}
					else if (rx == 64 && rz >= 0 && rz < 64 && adjUsable[EDhDirection.EAST.compassIndex])
					{
						src = adjRegions[EDhDirection.EAST.compassIndex]; sx = 0; sz = rz; palette = adjPaletteMap[EDhDirection.EAST.compassIndex];
					}
					else if (rz == -1 && rx >= 0 && rx < 64 && adjUsable[EDhDirection.NORTH.compassIndex])
					{
						src = adjRegions[EDhDirection.NORTH.compassIndex]; sx = rx; sz = 63; palette = adjPaletteMap[EDhDirection.NORTH.compassIndex];
					}
					else if (rz == 64 && rx >= 0 && rx < 64 && adjUsable[EDhDirection.SOUTH.compassIndex])
					{
						src = adjRegions[EDhDirection.SOUTH.compassIndex]; sx = rx; sz = 0; palette = adjPaletteMap[EDhDirection.SOUTH.compassIndex];
					}
					else if (rx == -1 && rz == -1 && diagUsable[0][0]) { src = diagRegions[0][0]; sx = 63; sz = 63; palette = diagPaletteMap[0][0]; }
					else if (rx == 64 && rz == -1 && diagUsable[1][0]) { src = diagRegions[1][0]; sx = 0; sz = 63; palette = diagPaletteMap[1][0]; }
					else if (rx == -1 && rz == 64 && diagUsable[0][1]) { src = diagRegions[0][1]; sx = 63; sz = 0; palette = diagPaletteMap[0][1]; }
					else if (rx == 64 && rz == 64 && diagUsable[1][1]) { src = diagRegions[1][1]; sx = 0; sz = 0; palette = diagPaletteMap[1][1]; }
					if (src == null)
					{
						continue;
					}
					if (sx < src.minX || sx >= src.maxX || sz < src.minZ || sz >= src.maxZ)
					{
						continue;
					}
					int colIdx = gx + gz * GRID;
					int co = colOffset + colIdx * COL_WORDS;
					int voidIdx = ((sx - src.minX) * (src.maxZ - src.minZ)) + (sz - src.minZ);
					long voidData = src.voidRenderDataContainer.getLong(voidIdx);
					words.put(co, (int) voidData);
					words.put(co + 1, (int) (voidData >>> 32));
					boolean modelsEnabled = drawModels && src.columnDrawsModels(sx, sz);
					words.put(co + 2, 1 | (modelsEnabled ? 2 : 0));
					long[] colScratch = scratch.pointScratch;
					if (colScratch.length < verticalSlices * 2)
					{
						colScratch = new long[verticalSlices * 2];
						scratch.pointScratch = colScratch;
					}
					int pointCount = src.packColumnJobWords(sx, sz, verticalSlices, palette, colScratch);
					for (int i = 0; i < pointCount; i++)
					{
						// Slice-major layout: uint4 per (slice, column), matching terrain_mesh.slang pointWords() (1<<20 slab etc. unchanged).
						int p = pointOffset + (i * GRID * GRID + colIdx) * POINT_WORDS;
						words.putLong(p, colScratch[i * 2]);
						words.putLong(p + 2, colScratch[i * 2 + 1]);
					}
				}
			}

			if (LOAD_TIMING)
			{
				long now = System.nanoTime();
				tGrid = now - tPhase;
				tPhase = now;
			}
			// The arena is typically write-combined memory. Packing happens in the scratch buffer
			// above and reaches the arena in one sequential copy; the read lock covers only the
			// short allocation + copy, so init/release never waits for a whole section pack.
			arenaReadLock.lock();
			arenaReadLockHeld = true;
			if (inputArenaPointer == 0L)
			{
				return false;
			}
			long arenaPointer = inputArenaPointer;
			allocatedBlock = allocateInputBlock(totalWords);
			if (allocatedBlock == null)
			{
				long n = INPUT_FULL_COUNT.incrementAndGet();
				if (n <= 3)
				{
					LOGGER.warn("[rawvk] GPU mesh input arena full, falling back to CPU meshing (job words=" + totalWords + ")");
				}
				return false;
			}
			long blockPointer = arenaPointer + (long) allocatedBlock.startWord * 4L;
			MemoryUtil.memCopy(packPointer, blockPointer, (long) totalWords * 4L);
			if (LOAD_TIMING)
			{
				long now = System.nanoTime();
				tAlloc = now - tPhase;
				tPhase = now;
			}
			if (LOAD_TIMING)
			{
				long now = System.nanoTime();
				PACK_NS.addAndGet(now - tStart);
				PACK_PAL_NS.addAndGet(tPal);
				PACK_ALLOC_NS.addAndGet(tAlloc);
				PACK_TABLE_NS.addAndGet(tTable);
				PACK_GRID_NS.addAndGet(tGrid);
				PACK_CALLS.incrementAndGet();
				PACK_WORDS.addAndGet(totalWords);
			}
			Long closedSeq = CLOSED_SEQUENCE.get(source.pos);
			if (closedSeq != null && closedSeq >= seq)
			{
				releaseInputBlock(allocatedBlock, 0L);
				allocatedBlock = null;
				return true;
			}
			if (closedSeq != null)
			{
				CLOSED_SEQUENCE.remove(source.pos, closedSeq);
			}
			boolean hasNoSsao = drawModels && dataDetail == 0;
			GpuMeshJob job = new GpuMeshJob(source.pos, seq, allocatedBlock, allocatedBlock.startWord,
					totalWords, verticalSlices, hasNoSsao);
			LATEST.merge(source.pos, job, (a, b) -> b.sequence > a.sequence ? b : a);
			PENDING.add(job);
			long n = HANDLED_COUNT.incrementAndGet();
			if (n == 1)
			{
				LOGGER.info("[rawvk] GPU mesh jobs enabled (first job: pos=" + DhSectionPos.toString(source.pos)
						+ ", sets=" + sets.size() + ", modelQuads=" + modelCount + ", slices=" + verticalSlices + ", words=" + totalWords + ")");
			}
			allocatedBlock = null;
			return true;
		}
		catch (Throwable t)
		{
			if (allocatedBlock != null)
			{
				releaseInputBlock(allocatedBlock, 0L);
			}
			long n = FAILED_COUNT.incrementAndGet();
			if (n <= 3)
			{
				LOGGER.warn("[rawvk] GPU mesh job build failed, falling back to CPU meshing: " + t, t);
			}
			return false;
		}
		finally
		{
			if (arenaReadLockHeld)
			{
				arenaReadLock.unlock();
			}
			scratchReadLock.unlock();
		}
	}

	static GpuMeshJob latest(long pos) { return LATEST.get(pos); }
	static int latestCount() { return LATEST.size(); }
	/** True when a GPU mesh job for pos is queued or not yet registered in the renderer slot map. */
	public static boolean hasPendingMeshJob(long pos) { return LATEST.containsKey(Long.valueOf(pos)); }
	static void removeLatest(long pos, long sequence)
	{
		LATEST.computeIfPresent(pos, (k, v) -> (v.sequence <= sequence) ? null : v);
	}
	static void clearAll()
	{
		PENDING.clear();
		CLOSED.clear();
		CLOSED_SEQUENCE.clear();
		LATEST.clear();
	}
}
