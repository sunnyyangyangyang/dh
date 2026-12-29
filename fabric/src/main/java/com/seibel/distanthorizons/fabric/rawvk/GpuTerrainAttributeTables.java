package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.common.wrappers.block.BiomeWrapper;
import com.seibel.distanthorizons.common.wrappers.block.BlockStateWrapper;
import com.seibel.distanthorizons.common.wrappers.block.ClientBlockStateColorCache;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.dataObjects.render.textures.BlockRenderRegistry;
import com.seibel.distanthorizons.core.dependencyInjection.SingletonInjector;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.pos.blockPos.DhBlockPos;
import com.seibel.distanthorizons.core.wrapperInterfaces.IWrapperFactory;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import com.seibel.distanthorizons.coreapi.util.ColorUtil;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSection;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

/** CPU-built global block/biome attribute tables for the GPU terrain transform path. */
public final class GpuTerrainAttributeTables
{
	public static final int F_AIR = 1;
	public static final int F_SOLID = 2;
	public static final int F_LIQUID = 4;
	public static final int F_OPAQUE = 8;
	public static final int F_WATERLOGGED = 16;
	public static final int F_ICE = 32;
	public static final int F_IGNORED = 64;
	public static final int F_CAVE_IGNORED = 128;
	public static final int F_SNOW = 256;
	public static final int F_WATER_SURFACE = 512;
	public static final int F_WATER_SUBSURFACE = 1024;
	public static final int TINT_INVALID = ClientBlockStateColorCache.INVALID_COLOR;

	private static HashSet<IBlockStateWrapper> snowLayerBlockStates = null;

	public static final class BlockAttributes
	{
		public final String key;
		public final int flags;
		public final int opacity;
		public final int materialId;
		public final int fluidAmount;
		public final boolean usesModel;
		public final boolean apiColorOverride;
		public final boolean needsPostTint;
		public final short setId;
		public final int blockId;
		public final int baseColor;
		/** Per-biome tint color ({@link #TINT_INVALID} when the biome tint doesn't resolve). Only valid when {@link #needsPostTint} is set. */
		public final int[] tintColors;
		/** Bit mask of {@link EDhDirection#faceIndex} faces that are fully opaque. */
		public final int fullFaceMask;

		BlockAttributes(String key, int flags, int opacity, int materialId, int fluidAmount,
				boolean usesModel, boolean apiColorOverride, boolean needsPostTint, short setId, int blockId,
				int baseColor, int[] tintColors, int fullFaceMask)
		{
			this.key = key;
			this.flags = flags;
			this.opacity = opacity;
			this.materialId = materialId;
			this.fluidAmount = fluidAmount;
			this.usesModel = usesModel;
			this.apiColorOverride = apiColorOverride;
			this.needsPostTint = needsPostTint;
			this.setId = setId;
			this.blockId = blockId;
			this.baseColor = baseColor;
			this.tintColors = tintColors;
			this.fullFaceMask = fullFaceMask;
		}
	}

	private final BlockAttributes[] blocks;
	private final HashMap<String, Integer> blockIndexByKey;
	private final IBlockStateWrapper[] blockWrappers;
	private final IBiomeWrapper[] biomeWrappers;
	private final String[] biomeKeys;
	private final IClientLevelWrapper levelWrapper;
	private final AbstractDhApiRenderDefinition renderDefinition;
	/** Water block attributes, whether or not water is in the section palette. */
	public final BlockAttributes water;

	public GpuTerrainAttributeTables(IClientLevelWrapper levelWrapper, AbstractDhApiRenderDefinition renderDefinition,
			String[] blockKeys, String[] biomeKeys) throws IOException
	{
		this.levelWrapper = levelWrapper;
		this.renderDefinition = renderDefinition;
		IWrapperFactory factory = SingletonInjector.INSTANCE.get(IWrapperFactory.class);
		this.biomeKeys = biomeKeys.clone();
		this.biomeWrappers = new IBiomeWrapper[biomeKeys.length];
		for (int i = 0; i < biomeKeys.length; i++)
		{
			this.biomeWrappers[i] = factory.deserializeBiomeWrapper(biomeKeys[i], levelWrapper);
		}
		HashSet<IBlockStateWrapper> snow = getOrCreateSnowLayerBlockStates(levelWrapper, factory);
		Set<IBlockStateWrapper> blockStatesToIgnore = factory.getRendererIgnoredBlocks(levelWrapper);
		Set<IBlockStateWrapper> caveBlockStatesToIgnore = factory.getRendererIgnoredCaveBlocks(levelWrapper);
		Set<IBlockStateWrapper> waterSurface = factory.getWaterSurfaceReplacementBlocks(levelWrapper);
		Set<IBlockStateWrapper> waterSubsurface = factory.getWaterSubsurfaceReplacementBlocks(levelWrapper);
		// wide detail (1<<3 = 8 blocks per column > max biome-blending radius) disables
		// smoothing so getTintColor returns the per-(block,biome) resolver color.
		FullDataSourceV2 wideSource = FullDataSourceV2.createEmpty(
				DhSectionPos.encode((byte) (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + 3), 0, 0));
		this.blocks = new BlockAttributes[blockKeys.length];
		this.blockWrappers = new IBlockStateWrapper[blockKeys.length];
		this.blockIndexByKey = new HashMap<>();
		for (int i = 0; i < blockKeys.length; i++)
		{
			IBlockStateWrapper block = factory.deserializeBlockStateWrapper(blockKeys[i], levelWrapper);
			this.blocks[i] = createAttributes(block, blockKeys[i], levelWrapper, renderDefinition,
					snow, blockStatesToIgnore, caveBlockStatesToIgnore, waterSurface, waterSubsurface,
					wideSource, biomeKeys.length);
			this.blockWrappers[i] = block;
			this.blockIndexByKey.put(blockKeys[i], i);
		}
		IBlockStateWrapper waterBlock = factory.getWaterBlockStateWrapper(levelWrapper);
		this.water = waterBlock == null ? null : createAttributes(waterBlock, waterBlock.getSerialString(), levelWrapper,
				renderDefinition, snow, blockStatesToIgnore, caveBlockStatesToIgnore, waterSurface, waterSubsurface,
				wideSource, biomeKeys.length);
	}

	private BlockAttributes createAttributes(IBlockStateWrapper block, String key, IClientLevelWrapper levelWrapper,
			AbstractDhApiRenderDefinition renderDefinition, Set<IBlockStateWrapper> snow,
			Set<IBlockStateWrapper> blockStatesToIgnore, Set<IBlockStateWrapper> caveBlockStatesToIgnore,
			Set<IBlockStateWrapper> waterSurface, Set<IBlockStateWrapper> waterSubsurface,
			FullDataSourceV2 wideSource, int biomeCount)
	{
		int flags = 0;
		if (block.isAir()) { flags |= F_AIR; }
		if (block.isSolid()) { flags |= F_SOLID; }
		if (block.isLiquid()) { flags |= F_LIQUID; }
		if (block.getOpacity() >= 16) { flags |= F_OPAQUE; }
		if (block.isWaterlogged()) { flags |= F_WATERLOGGED; }
		if (block.isIceBlock()) { flags |= F_ICE; }
		if (blockStatesToIgnore != null && blockStatesToIgnore.contains(block)) { flags |= F_IGNORED; }
		if (caveBlockStatesToIgnore != null && caveBlockStatesToIgnore.contains(block)) { flags |= F_CAVE_IGNORED; }
		if (snow.contains(block)) { flags |= F_SNOW; }
		if (waterSurface != null && waterSurface.contains(block)) { flags |= F_WATER_SURFACE; }
		if (waterSubsurface != null && waterSubsurface.contains(block)) { flags |= F_WATER_SUBSURFACE; }
		boolean air = block.isAir();
		short setId = air ? BlockRenderRegistry.FLAT_SET_ID : BlockRenderRegistry.INSTANCE.getOrRegisterBlockStateSetId(block, levelWrapper);
		boolean usesModel = !air && BlockRenderRegistry.usesModel(block);
		boolean apiOverride = !air && block.allowApiColorOverride();
		boolean needsPostTint = !air && levelWrapper.getBlockNeedsPostTinting(block);
		int blockId = air ? 0 : renderDefinition.getBlockId(block);
		int fullFaceMask = 0;
		for (EDhDirection dir : EDhDirection.ALL)
		{
			if (block.isFaceFull(dir)) { fullFaceMask |= 1 << dir.faceIndex; }
		}
		int baseColor = 0;
		int[] tintColors = new int[biomeCount];
		Arrays.fill(tintColors, TINT_INVALID);
		if (!air)
		{
			ClientBlockStateColorCache colorCache = new ClientBlockStateColorCache(
					((BlockStateWrapper) block).blockState, levelWrapper);
			baseColor = colorCache.getBaseColor();
			if (needsPostTint)
			{
				for (int bi = 0; bi < biomeCount; bi++)
				{
					try
					{
						tintColors[bi] = colorCache.getTintColor((BiomeWrapper) this.biomeWrappers[bi], wideSource, DhBlockPos.ZERO);
					}
					catch (Throwable t)
					{
						tintColors[bi] = TINT_INVALID;
					}
				}
			}
		}
		return new BlockAttributes(key, flags, block.getOpacity(), block.getMaterialId(), block.getFluidAmount(),
				usesModel, apiOverride, needsPostTint, setId, blockId, baseColor, tintColors, fullFaceMask);
	}

	/**
	 * CPU reference for the GPU block-color rule: base color, per-biome tint, and the
	 * 'fullDataSource.getDataPointAtRelPos' biome smoothing used by AbstractDhTintGetter.
	 *
	 * @param topYRel top of the full-data point relative to the section min Y
	 */
	public static int resolveColor(int[] section, int colX, int colZ, BlockAttributes block,
			int biomeIndex, int topYRel, int smoothingRadius)
	{
		if (!block.needsPostTint)
		{
			return block.baseColor;
		}
		int detail = GpuLodSection.detail(section);
		int blockWidth = 1 << detail;
		int tint;
		if (smoothingRadius <= 0 || blockWidth > smoothingRadius)
		{
			tint = block.tintColors[biomeIndex];
		}
		else
		{
			int sectionMinX = GpuLodSection.sectionX(section) << (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + detail);
			int sectionMinZ = GpuLodSection.sectionZ(section) << (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + detail);
			int worldX = sectionMinX + (colX << detail);
			int worldZ = sectionMinZ + (colZ << detail);
			int relY = topYRel - 1;
			int sumR = 0, sumG = 0, sumB = 0, count = 0;
			for (int x = worldX - smoothingRadius; x <= worldX + smoothingRadius; x++)
			{
				int relX = (x - sectionMinX) >> detail;
				if (relX < 0 || relX >= GpuLodSection.SECTION_WIDTH) { continue; }
				for (int z = worldZ - smoothingRadius; z <= worldZ + smoothingRadius; z++)
				{
					int relZ = (z - sectionMinZ) >> detail;
					if (relZ < 0 || relZ >= GpuLodSection.SECTION_WIDTH) { continue; }
					int sampleBiome = biomeAt(section, relX, relZ, relY);
					if (sampleBiome < 0) { continue; }
					int sampleTint = block.tintColors[sampleBiome];
					if (sampleTint == TINT_INVALID) { return block.baseColor; }
					sumR += ColorUtil.getRed(sampleTint);
					sumG += ColorUtil.getGreen(sampleTint);
					sumB += ColorUtil.getBlue(sampleTint);
					count++;
				}
			}
			if (count == 0)
			{
				tint = block.tintColors[biomeIndex];
			}
			else
			{
				tint = ColorUtil.argbToInt(255, sumR / count, sumG / count, sumB / count);
			}
		}
		if (tint == TINT_INVALID)
		{
			return block.baseColor;
		}
		return ColorUtil.multiplyARGBwithRGB(block.baseColor, tint);
	}

	/** Convenience overload for a palette block index. */
	public static int resolveColor(GpuTerrainAttributeTables table, int[] section, int colX, int colZ,
			int blockIndex, int biomeIndex, int topYRel, int smoothingRadius)
	{
		return resolveColor(section, colX, colZ, table.blocks[blockIndex], biomeIndex, topYRel, smoothingRadius);
	}

	/** Biome palette index of the section column point containing relY, or -1. */
	private static int biomeAt(int[] section, int relX, int relZ, int relY)
	{
		int column = relX + relZ * GpuLodSection.SECTION_WIDTH;
		int count = GpuLodSection.columnCount(section, column);
		int start = GpuLodSection.columnPointStart(section, column);
		for (int i = 0; i < count; i++)
		{
			int word0 = section[start + i * 2];
			int word1 = section[start + i * 2 + 1];
			int height = word1 & 0xFFF;
			int minY = (word1 >>> 12) & 0xFFF;
			if (minY <= relY && relY < minY + height)
			{
				return (word0 >>> 16) & 0xFFFF;
			}
		}
		return -1;
	}

	private static HashSet<IBlockStateWrapper> getOrCreateSnowLayerBlockStates(IClientLevelWrapper levelWrapper, IWrapperFactory factory)
	{
		HashSet<IBlockStateWrapper> set = snowLayerBlockStates;
		if (set != null) return set;
		synchronized (GpuTerrainAttributeTables.class)
		{
			if (snowLayerBlockStates == null)
			{
				HashSet<IBlockStateWrapper> built = new HashSet<>();
				String[] blockNames = { "minecraft:snow", "minecraft:snow_layer" };
				for (String blockName : blockNames)
				{
					for (int layers = 1; layers <= 3; layers++)
					{
						IBlockStateWrapper wrapper = factory.deserializeBlockStateWrapperOrGetDefault(
								blockName + "_STATE_{layers:" + layers + "}", levelWrapper);
						if (wrapper.getSerialString().contains("layers")) built.add(wrapper);
					}
				}
				snowLayerBlockStates = built;
			}
			return snowLayerBlockStates;
		}
	}

	//====================//
	// GPU table packing  //
	//====================//

	public static final int GPU_BLOCK_WORDS = 8;
	public static final int GPU_FLAGS_USES_MODEL = 1 << 8;
	public static final int GPU_FLAGS_API_OVERRIDE = 1 << 9;
	public static final int GPU_FLAGS_NEEDS_POST_TINT = 1 << 10;
	public static final int GPU_FLAGS_WATERLOGGED = 1 << 11;

	public static final class GpuTables
	{
		/** 8 words per block reference; the water reference is appended at index blockCount. */
		public final int[] blockWords;
		/** biomeCount tint words per block reference (water appended at index blockCount). */
		public final int[] tintWords;
		public final int blockCount;
		public final int biomeCount;
		public final int waterIndex;

		GpuTables(int[] blockWords, int[] tintWords, int blockCount, int biomeCount, int waterIndex)
		{
			this.blockWords = blockWords;
			this.tintWords = tintWords;
			this.blockCount = blockCount;
			this.biomeCount = biomeCount;
			this.waterIndex = waterIndex;
		}
	}

	public GpuTables packGpu()
	{
		int waterIndex = this.blocks.length;
		int refCount = waterIndex + 1;
		int[] blockWords = new int[refCount * GPU_BLOCK_WORDS];
		int[] tintWords = new int[refCount * this.biomeKeys.length];
		for (int i = 0; i < refCount; i++)
		{
			BlockAttributes a = (i == waterIndex) ? this.water : this.blocks[i];
			int base = i * GPU_BLOCK_WORDS;
			if (a == null) { continue; }
			blockWords[base] = a.flags;
			blockWords[base + 1] = a.opacity;
			blockWords[base + 2] = a.materialId;
			blockWords[base + 3] = (a.fluidAmount & 0xFF)
					| (a.usesModel ? GPU_FLAGS_USES_MODEL : 0)
					| (a.apiColorOverride ? GPU_FLAGS_API_OVERRIDE : 0)
					| (a.needsPostTint ? GPU_FLAGS_NEEDS_POST_TINT : 0)
					| ((a.flags & F_WATERLOGGED) != 0 ? GPU_FLAGS_WATERLOGGED : 0);
			blockWords[base + 4] = a.setId & 0xFFFF;
			blockWords[base + 5] = a.blockId;
			blockWords[base + 6] = a.baseColor;
			blockWords[base + 7] = a.fullFaceMask;
			int tintBase = i * this.biomeKeys.length;
			for (int b = 0; b < this.biomeKeys.length; b++)
			{
				tintWords[tintBase + b] = (a.tintColors != null && b < a.tintColors.length) ? a.tintColors[b] : TINT_INVALID;
			}
		}
		return new GpuTables(blockWords, tintWords, waterIndex, this.biomeKeys.length, waterIndex);
	}

	public int blockCount() { return this.blocks.length; }
	public BlockAttributes block(int index) { return this.blocks[index]; }
	public Integer blockIndex(String key) { return this.blockIndexByKey.get(key); }
	public int biomeCount() { return this.biomeKeys.length; }
	public String biomeKey(int index) { return this.biomeKeys[index]; }
	public IBiomeWrapper biomeWrapper(int index) { return this.biomeWrappers[index]; }
	public IBlockStateWrapper blockWrapper(int index) { return this.blockWrappers[index]; }
	public IClientLevelWrapper levelWrapper() { return this.levelWrapper; }
	public AbstractDhApiRenderDefinition renderDefinition() { return this.renderDefinition; }
}
