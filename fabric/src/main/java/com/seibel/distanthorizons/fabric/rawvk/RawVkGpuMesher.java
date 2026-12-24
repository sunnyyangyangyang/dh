package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.api.enums.config.EDhApiGrassSideRendering;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiDebugRendering;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTerrainVertexFormat;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiTransparency;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.render.ColumnRenderSource;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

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

	// ---- job word layout (must match terrain_mesh.slang) ----
	public static final int GRID = 66;
	public static final int HEADER_WORDS = 32;
	public static final int SET_WORDS = 24;
	public static final int MODEL_WORDS = 12;
	public static final int COL_WORDS = 4;
	public static final int POINT_WORDS = 4;
	public static final int SETS_PER_SLOT = 4;
	public static final int OPAQUE_CAP = 65536;
	public static final int NOSSAO_CAP = 16384;
	public static final int TRANSPARENT_CAP = 8192;
	public static final int OPAQUE_OFFSET = 0;
	public static final int NOSSAO_OFFSET = OPAQUE_CAP;
	public static final int TRANSPARENT_OFFSET = OPAQUE_CAP + NOSSAO_CAP;
	public static final int SLOT_RECORDS = OPAQUE_CAP + NOSSAO_CAP + TRANSPARENT_CAP;
	public static final int MAX_SLOTS = 2048;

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
	private static final AtomicLong SEQUENCE = new AtomicLong();
	private static final AtomicLong HANDLED_COUNT = new AtomicLong();
	private static final AtomicLong FAILED_COUNT = new AtomicLong();
	/** TEMP debug: sequence of the job built by this thread for the current makeLodRenderData call (0 = CPU path). */

	private RawVkGpuMesher() { }

	public static final class GpuMeshJob
	{
		public final long pos;
		public final long sequence;
		public final int[] words;
		public final int verticalSlices;
		public final boolean hasNoSsao;

		GpuMeshJob(long pos, long sequence, int[] words, int verticalSlices, boolean hasNoSsao)
		{
			this.pos = pos;
			this.sequence = sequence;
			this.words = words;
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
		CLOSED.add(new CloseEvent(pos, SEQUENCE.get()));
		RawVkGpuTerrainRenderer.markSceneDirty();
	}

	/** true if any pending work exists (for quick checks) */
	public static boolean hasPendingWork()
	{
		return !PENDING.isEmpty() || !CLOSED.isEmpty();
	}

	private static int[] paletteMap(ColumnRenderSource src, int dataDetail, ArrayList<BlockRenderSet> sets, IdentityHashMap<BlockRenderSet, Integer> setIndexBySet)
	{
		if (src == null || src.getDataDetailLevel() != dataDetail || !src.hasSetIds())
		{
			return null;
		}
		int paletteSize = src.getPaletteSize();
		int[] map = new int[paletteSize];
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

			ArrayList<BlockRenderSet> sets = new ArrayList<>();
			IdentityHashMap<BlockRenderSet, Integer> setIndexBySet = new IdentityHashMap<>();
			int[] ownPaletteMap = paletteMap(source, dataDetail, sets, setIndexBySet);
			int[][] adjPaletteMap = new int[4][];
			boolean[] adjUsable = new boolean[4];
			for (int ci = 0; ci < 4; ci++)
			{
				ColumnRenderSource adj = adjRegions != null && ci < adjRegions.length ? adjRegions[ci] : null;
				if (adj != null && adj.getDataDetailLevel() == dataDetail && adj.maxVerticalSliceCount == verticalSlices)
				{
					adjUsable[ci] = true;
					adjPaletteMap[ci] = paletteMap(adj, dataDetail, sets, setIndexBySet);
				}
			}
			int[][][] diagPaletteMap = new int[2][2][];
			boolean[][] diagUsable = new boolean[2][2];
			for (int wx = 0; wx < 2; wx++)
			{
				for (int nz = 0; nz < 2; nz++)
				{
					ColumnRenderSource diag = diagRegions != null && diagRegions.length > wx && diagRegions[wx].length > nz
							? diagRegions[wx][nz] : null;
					if (diag != null && diag.getDataDetailLevel() == dataDetail && diag.maxVerticalSliceCount == verticalSlices)
					{
						diagUsable[wx][nz] = true;
						diagPaletteMap[wx][nz] = paletteMap(diag, dataDetail, sets, setIndexBySet);
					}
				}
			}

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
			int setOffset = HEADER_WORDS;
			int modelOffset = setOffset + sets.size() * SET_WORDS;
			int colOffset = modelOffset + modelCount * MODEL_WORDS;
			int pointOffset = colOffset + GRID * GRID * COL_WORDS;
			int totalWords = pointOffset + GRID * GRID * verticalSlices * POINT_WORDS;
			int[] words = new int[totalWords];

			// header
			words[H_MIN_X] = DhSectionPos.getMinCornerBlockX(source.pos);
			words[H_MIN_Z] = DhSectionPos.getMinCornerBlockZ(source.pos);
			words[H_WORLD_MIN_Y] = level.getMinHeight();
			words[H_DATA_DETAIL] = dataDetail;
			words[H_BLOCK_WIDTH] = blockWidth;
			words[H_SECTION_WIDTH] = sectionWidth;
			words[H_VERTICAL_SLICES] = verticalSlices;
			words[H_FLAGS] = (doTransparency ? F_DO_TRANSPARENCY : 0)
					| F_LOWER_FLUID
					| (drawModels ? F_DRAW_MODELS : 0)
					| (usesTextures ? F_USES_TEXTURES : 0)
					| (caveCulling ? F_CAVE_CULLING : 0)
					| ((grassMode & 7) << F_GRASS_MODE_SHIFT);
			words[H_CAVE_CULL_MAX_Y] = caveCullingMaxY;
			words[H_SATURATION] = Float.floatToRawIntBits(Config.Client.Advanced.Graphics.Quality.saturationMultiplier.get());
			words[H_BRIGHTNESS] = Float.floatToRawIntBits(Config.Client.Advanced.Graphics.Quality.brightnessMultiplier.get());
			words[H_DIRT_COLOR] = level.getDirtBlockColor();
			words[H_WATER_SET] = waterSetIndex;
			words[H_WATER_BLOCK_ID] = waterBlockId;
			for (EDhDirection dir : EDhDirection.ALL)
			{
				words[H_SHADE0 + dir.faceIndex] = Float.floatToRawIntBits(level.getShade(dir));
			}
			words[H_SET_COUNT] = sets.size();
			words[H_MODEL_COUNT] = modelCount;
			words[H_SET_OFFSET] = setOffset;
			words[H_MODEL_OFFSET] = modelOffset;
			words[H_COL_OFFSET] = colOffset;
			words[H_POINT_OFFSET] = pointOffset;

			// set + model tables
			int modelCursor = 0;
			for (int si = 0; si < sets.size(); si++)
			{
				BlockRenderSet set = sets.get(si);
				int off = setOffset + si * SET_WORDS;
				IBlockStateWrapper blockState = set.blockState;
				int flags = (blockState.isWaterlogged() ? 1 : 0) | (set.isFlatNearSide ? 2 : 0);
				for (EDhDirection dir : EDhDirection.ALL)
				{
					if (blockState.isFaceFull(dir)) { flags |= 1 << (3 + dir.faceIndex); }
				}
				int tileCount = Math.min(set.faceTileIds.length, 10);
				flags |= (tileCount & 0x1F) << 9;
				words[off] = flags;
				words[off + 1] = modelCursor;
				words[off + 2] = set.modelQuads.length;
				words[off + 3] = Float.floatToRawIntBits(blockState.getMaxHorizontalModelOffset());
				words[off + 4] = Float.floatToRawIntBits(blockState.getMaxVerticalModelOffset());
				for (int f = 0; f < 6; f++)
				{
					words[off + 5 + f] = set.faceColors[f];
				}
				for (int t = 0; t < 10; t += 2)
				{
					int t0 = t < tileCount ? set.faceTileIds[t] & 0xFFFF : 0;
					int t1 = (t + 1) < tileCount ? set.faceTileIds[t + 1] & 0xFFFF : 0;
					words[off + 11 + t / 2] = t0 | (t1 << 16);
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
					words[off + 16 + side] = code;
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
						words[mo + c] = (px & 0x1FF) | ((py & 0x1FF) << 9) | ((pz & 0x1FF) << 18);
					}
					int u0 = quad.cornerUvBytes[0] & 0xFF, v0 = quad.cornerUvBytes[1] & 0xFF;
					int u1 = quad.cornerUvBytes[2] & 0xFF, v1 = quad.cornerUvBytes[3] & 0xFF;
					int u2 = quad.cornerUvBytes[4] & 0xFF, v2 = quad.cornerUvBytes[5] & 0xFF;
					int u3 = quad.cornerUvBytes[6] & 0xFF, v3 = quad.cornerUvBytes[7] & 0xFF;
					words[mo + 4] = u0 | (v0 << 8) | (u1 << 16) | (v1 << 24);
					words[mo + 5] = u2 | (v2 << 8) | (u3 << 16) | (v3 << 24);
					int qflags = (quad.cullDirection == null ? 7 : quad.cullDirection.faceIndex)
							| (quad.shadeDirection.faceIndex << 3)
							| (quad.ambientOcclusion ? 1 << 6 : 0)
							| (quad.tinted ? 1 << 7 : 0)
							| (quad.texture.hasClearPixels() ? 1 << 8 : 0);
					words[mo + 6] = qflags;
					int tileId = usesTextures ? (set.modelQuadTileIds[q] & 0xFFFF) : 0;
					words[mo + 7] = (quad.packedNormal & 0xFFFF) | (tileId << 16);
					words[mo + 8] = set.modelQuadColors[q];
					words[mo + 9] = DhModelQuadTable.INSTANCE.getOrAddIndex(quad);
				}
				modelCursor += set.modelQuads.length;
			}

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
					words[co] = (int) voidData;
					words[co + 1] = (int) (voidData >>> 32);
					boolean modelsEnabled = drawModels && src.columnDrawsModels(sx, sz);
					words[co + 2] = 1 | (modelsEnabled ? 2 : 0);
					int po = pointOffset + colIdx * verticalSlices * POINT_WORDS;
					for (int i = 0; i < verticalSlices; i++)
					{
						int p = po + i * POINT_WORDS;
						long data = src.getDataPoint(sx, sz, i);
						words[p] = (int) data;
						words[p + 1] = (int) (data >>> 32);
						int pal = src.getDataPointPaletteIndex(sx, sz, i);
						words[p + 2] = src.getPaletteBlockId(pal);
						int setIdx = (palette != null && pal >= 0 && pal < palette.length) ? palette[pal] : 0xFFFF;
						int fluid = src.getDataPointFluidAmount(sx, sz, i);
						boolean waterlogged = src.isDataPointWaterlogged(sx, sz, i);
						words[p + 3] = (setIdx & 0xFFFF) | ((fluid & 0xF) << 16) | (waterlogged ? 1 << 20 : 0);
					}
				}
			}

			long seq = SEQUENCE.incrementAndGet();
			boolean hasNoSsao = drawModels && dataDetail == 0;
			GpuMeshJob job = new GpuMeshJob(source.pos, seq, words, verticalSlices, hasNoSsao);
			LATEST.put(source.pos, job);
			PENDING.add(job);
			long n = HANDLED_COUNT.incrementAndGet();
			if (n == 1)
			{
				LOGGER.info("[rawvk] GPU mesh jobs enabled (first job: pos=" + DhSectionPos.toString(source.pos)
						+ ", sets=" + sets.size() + ", modelQuads=" + modelCount + ", slices=" + verticalSlices + ", words=" + totalWords + ")");
			}
			return true;
		}
		catch (Throwable t)
		{
			long n = FAILED_COUNT.incrementAndGet();
			if (n <= 3)
			{
				LOGGER.warn("[rawvk] GPU mesh job build failed, falling back to CPU meshing: " + t, t);
			}
			return false;
		}
	}

	static GpuMeshJob latest(long pos) { return LATEST.get(pos); }
	static void removeLatest(long pos, long sequence)
	{
		LATEST.computeIfPresent(pos, (k, v) -> (v.sequence <= sequence) ? null : v);
	}
	static void clearAll()
	{
		PENDING.clear();
		CLOSED.clear();
		LATEST.clear();
	}
}
