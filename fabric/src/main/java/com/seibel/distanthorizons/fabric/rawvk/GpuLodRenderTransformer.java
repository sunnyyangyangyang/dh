package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.api.enums.config.EDhApiBlocksToAvoid;
import com.seibel.distanthorizons.api.enums.rendering.EDhApiBlockMaterial;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.api.interfaces.render.renderDef.AbstractDhApiRenderDefinition;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.dataObjects.render.ColumnRenderSource;
import com.seibel.distanthorizons.core.dataObjects.render.columnViews.ColumnRenderView;
import com.seibel.distanthorizons.core.dataObjects.render.textures.BlockRenderRegistry;
import com.seibel.distanthorizons.core.enums.EDhDirection;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.util.LodUtil;
import com.seibel.distanthorizons.core.util.RenderDataPointReducingList;
import com.seibel.distanthorizons.core.util.RenderDataPointUtil;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IClientLevelWrapper;
import com.seibel.distanthorizons.coreapi.util.ColorUtil;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSection;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.function.LongPredicate;

/**
 * CPU reference for the Stage 4 GPU path: turns a GLS1 section plus the
 * attribute tables into the same {@link ColumnRenderSource} that
 * FullDataToRenderDataTransformer produces. Mirrors setRenderColumnView /
 * applyTopBlockData / vertical reduction rules exactly.
 */
public final class GpuLodRenderTransformer
{
	private GpuLodRenderTransformer() { }

	public static final class Context
	{
		final IClientLevelWrapper level;
		final AbstractDhApiRenderDefinition renderDefinition;
		final GpuTerrainAttributeTables table;
		final int[] section;
		final int detail;
		final int minHeight;
		final int radius;
		final boolean modelsDrawn;
		final boolean ignoreNonColliding;
		final boolean colorBelowWithAvoidedBlocks;
		final boolean caveCullingEnabled;
		final int caveCullingMaxY;

		Context(IClientLevelWrapper level, AbstractDhApiRenderDefinition renderDefinition,
				GpuTerrainAttributeTables table, int[] section)
		{
			this.level = level;
			this.renderDefinition = renderDefinition;
			this.table = table;
			this.section = section;
			this.detail = GpuLodSection.detail(section);
			this.minHeight = level.getMinHeight();
			this.radius = Config.Client.Advanced.Graphics.Quality.lodBiomeBlending.get();
			this.modelsDrawn = BlockRenderRegistry.modelsDrawnAtDetailLevel((byte) this.detail, renderDefinition);
			this.ignoreNonColliding = Config.Client.Advanced.Graphics.Culling.blocksToIgnore.get() == EDhApiBlocksToAvoid.NON_COLLIDING;
			this.colorBelowWithAvoidedBlocks = Config.Client.Advanced.Graphics.Culling.tintWithAvoidedBlocks.get();
			this.caveCullingMaxY = Config.Client.Advanced.Graphics.Culling.caveCullingHeight.get() - this.minHeight;
			this.caveCullingEnabled = Config.Client.Advanced.Graphics.Culling.enableCaveCulling.get()
					&& !level.hasCeiling() && !level.getDimensionType().isTheEnd();
		}
	}

	public static ColumnRenderSource transform(IClientLevelWrapper level, AbstractDhApiRenderDefinition renderDefinition,
			GpuTerrainAttributeTables table, int[] section)
	{
		int detail = GpuLodSection.detail(section);
		int sectionX = GpuLodSection.sectionX(section);
		int sectionZ = GpuLodSection.sectionZ(section);
		long pos = DhSectionPos.encode((byte) (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + detail), sectionX, sectionZ);
		int maxSlices = Config.Client.Advanced.Graphics.Quality.verticalQuality.get()
				.calculateMaxNumberOfVerticalSlicesAtDetailLevel((byte) detail);
		ColumnRenderSource source = ColumnRenderSource.createEmpty(pos, maxSlices, level.getMinHeight(), renderDefinition, null);
		if (GpuLodSection.hasFlag(section, GpuLodSection.FLAG_EMPTY))
		{
			return source;
		}
		source.markNotEmpty();
		Context ctx = new Context(level, renderDefinition, table, section);
		int baseX = sectionX << (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + detail);
		int baseZ = sectionZ << (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + detail);
		RenderDataPointReducingList reducingList = new RenderDataPointReducingList();
		try (ColumnRenderView view = ColumnRenderView.getPooled())
		{
			int[] blockIdx = new int[1];
			int[] biomeIdx = new int[1];
			int[] bottomY = new int[1];
			int[] height = new int[1];
			int[] sky = new int[1];
			int[] blockLight = new int[1];
			for (int x = 0; x < GpuLodSection.SECTION_WIDTH; x++)
			{
				for (int z = 0; z < GpuLodSection.SECTION_WIDTH; z++)
				{
					int column = x + z * GpuLodSection.SECTION_WIDTH;
					int count = GpuLodSection.columnCount(section, column);
					int genStep = (GpuLodSection.columnWord1(section, column) >>> 16) & 0xFF;
					boolean modelsInThisColumn = ctx.modelsDrawn && genStep >= EDhApiWorldGenerationStep.FEATURES.value;
					if (!modelsInThisColumn)
					{
						source.disableModelsInColumn(x, z);
					}
					if (count == 0)
					{
						continue;
					}
					int start = GpuLodSection.columnPointStart(section, column);
					if (blockIdx.length < count)
					{
						blockIdx = new int[count];
						biomeIdx = new int[count];
						bottomY = new int[count];
						height = new int[count];
						sky = new int[count];
						blockLight = new int[count];
					}
					for (int i = 0; i < count; i++)
					{
						int word0 = section[start + i * 2];
						int word1 = section[start + i * 2 + 1];
						blockIdx[i] = word0 & 0xFFFF;
						biomeIdx[i] = (word0 >>> 16) & 0xFFFF;
						height[i] = word1 & 0xFFF;
						bottomY[i] = (word1 >>> 12) & 0xFFF;
						sky[i] = (word1 >>> 24) & 0xF;
						blockLight[i] = (word1 >>> 28) & 0xF;
					}
					source.populateColumnView(view, x, z);
					int blockX = baseX + (x << detail);
					int blockZ = baseZ + (z << detail);
					if (count <= maxSlices)
					{
						transformColumn(ctx, x, z, modelsInThisColumn, view, blockIdx, biomeIdx, bottomY, height, sky, blockLight, count);
					}
					else
					{
						LongArrayList data = new LongArrayList(count);
						for (int i = 0; i < count; i++) { data.add(0L); }
						LongArrayList voidData = new LongArrayList(1);
						voidData.add(0L);
						try (ColumnRenderView temp = ColumnRenderView.getPooled())
						{
							temp.populate(data, voidData, count, 0, 0, count);
							transformColumn(ctx, x, z, modelsInThisColumn, temp, blockIdx, biomeIdx, bottomY, height, sky, blockLight, count);
							final int[] fBottom = bottomY;
							final int[] fHeight = height;
							final int[] fBlock = blockIdx;
							LongPredicate pointIsModel = modelsInThisColumn
									? (renderData) -> usesModelAtY(ctx.table, fBlock, fBottom, fHeight, count, RenderDataPointUtil.getYMax(renderData) - 1)
									: (renderData) -> false;
							view.changeVerticalSizeFrom(temp, reducingList, pointIsModel);
						}
					}
					applyTopBlockData(ctx, x, z, modelsInThisColumn, view, blockIdx, bottomY, height, count, source);
				}
			}
		}
		return source;
	}

	private static GpuTerrainAttributeTables.BlockAttributes attrsOf(Context ctx, int blockId)
	{
		return blockId < 0 ? ctx.table.water : ctx.table.block(blockId);
	}

	private static boolean isDrawnAsModel(Context ctx, int blockId, boolean modelsInThisColumn)
	{
		return modelsInThisColumn && blockId != -2 && attrsOf(ctx, blockId).usesModel;
	}

	private static boolean isFaceFull(Context ctx, int blockId, EDhDirection dir)
	{
		return (attrsOf(ctx, blockId).fullFaceMask & (1 << dir.faceIndex)) != 0;
	}

	private static boolean isReplacedWithWater(Context ctx, boolean modelsInThisColumn, int[] blockIdx, int fullIndex, int count)
	{
		int id = blockIdx[fullIndex];
		if (modelsInThisColumn && ctx.table.block(id).usesModel) { return false; }
		if ((ctx.table.block(id).flags & GpuTerrainAttributeTables.F_WATER_SUBSURFACE) == 0) { return false; }
		if (fullIndex == 0) { return true; }
		int aboveFlags = ctx.table.block(blockIdx[fullIndex - 1]).flags;
		return (aboveFlags & GpuTerrainAttributeTables.F_AIR) != 0
				|| (aboveFlags & GpuTerrainAttributeTables.F_WATER_SURFACE) != 0;
	}

	private static int resolveColumnColor(Context ctx, int x, int z, GpuTerrainAttributeTables.BlockAttributes attrs,
			int biomeIdx, int topYRel)
	{
		return GpuTerrainAttributeTables.resolveColor(ctx.section, x, z, attrs, biomeIdx, topYRel, ctx.radius);
	}

	private static void transformColumn(Context ctx, int x, int z, boolean modelsInThisColumn, ColumnRenderView renderColumnData,
			int[] blockIdx, int[] biomeIdxArr, int[] bottomYArr, int[] heightArr, int[] skyArr, int[] blockLightArr, int count)
	{
		GpuTerrainAttributeTables table = ctx.table;
		boolean ignoreNonCollidingBlocks = ctx.ignoreNonColliding;
		boolean colorBelowWithAvoidedBlocks = ctx.colorBelowWithAvoidedBlocks;
		int caveCullingMaxY = ctx.caveCullingMaxY;
		boolean caveCullingEnabled = ctx.caveCullingEnabled;
		boolean isColumnVoid = true;
		int lastColor = 0;
		int lastBottom = -10_000;
		int lastBlockId = -2;
		int lastBlockFlags = 0;
		int lastBlockMaterial = 0;
		boolean airAfterLastBlock = false;
		int colorToApplyToNextBlock = -1;
		int skylightToApplyToNextBlock = -1;
		int blocklightToApplyToNextBlock = -1;
		int renderDataIndex = 0;
		for (int fullDataIndex = 0; fullDataIndex < count; fullDataIndex++)
		{
			int bottomY = bottomYArr[fullDataIndex];
			int blockHeight = heightArr[fullDataIndex];
			int topY = bottomY + blockHeight;
			int biomeIdx = biomeIdxArr[fullDataIndex];
			int blockLight = blockLightArr[fullDataIndex];
			int skyLight = skyArr[fullDataIndex];
			boolean replacedWithWater = isReplacedWithWater(ctx, modelsInThisColumn, blockIdx, fullDataIndex, count);
			int blockId = blockIdx[fullDataIndex];
			GpuTerrainAttributeTables.BlockAttributes attrs = attrsOf(ctx, blockId);
			int blockFlags = attrs.flags;
			int blockMaterial = attrs.materialId;
			if ((blockFlags & GpuTerrainAttributeTables.F_AIR) != 0)
			{
				colorToApplyToNextBlock = -1;
				skylightToApplyToNextBlock = -1;
				blocklightToApplyToNextBlock = -1;
				airAfterLastBlock = true;
			}
			if (blockMaterial == EDhApiBlockMaterial.WATER.index
					&& lastBlockId != -2
					&& (lastBlockFlags & GpuTerrainAttributeTables.F_ICE) != 0
					&& !airAfterLastBlock)
			{
				blockId = lastBlockId;
				attrs = attrsOf(ctx, blockId);
				blockFlags = lastBlockFlags;
				blockMaterial = lastBlockMaterial;
			}
			int replacedBlockColor = 0;
			if (replacedWithWater)
			{
				replacedBlockColor = resolveColumnColor(ctx, x, z, attrs, biomeIdx, topY);
				blockId = -1;
				attrs = table.water;
				blockFlags = attrs.flags;
				blockMaterial = attrs.materialId;
			}
			boolean ignoreBlock = (blockFlags & GpuTerrainAttributeTables.F_IGNORED) != 0;
			boolean caveBlock = (blockFlags & GpuTerrainAttributeTables.F_CAVE_IGNORED) != 0;
			if (caveBlock
					|| (blockFlags & GpuTerrainAttributeTables.F_SOLID) == 0
					|| (blockFlags & GpuTerrainAttributeTables.F_LIQUID) != 0
					|| (blockFlags & GpuTerrainAttributeTables.F_OPAQUE) == 0
					|| isDrawnAsModel(ctx, blockId, modelsInThisColumn))
			{
				if (caveCullingEnabled
						&& skyLight == LodUtil.MIN_MC_LIGHT
						&& topY < caveCullingMaxY
						&& renderDataIndex != 0 && fullDataIndex != 0
						&& (fullDataIndex + 1) < count)
				{
					int nextSkyLight = skyArr[fullDataIndex + 1];
					if (nextSkyLight == LodUtil.MIN_MC_LIGHT
							&& ColorUtil.getAlpha(lastColor) == 255
							&& !isDrawnAsModel(ctx, lastBlockId, modelsInThisColumn))
					{
						long columnData = renderColumnData.get(renderDataIndex - 1);
						columnData = RenderDataPointUtil.setYMin(columnData, bottomY);
						renderColumnData.set(renderDataIndex - 1, columnData);
					}
					continue;
				}
				if (ignoreBlock)
				{
					if (fullDataIndex == count - 1)
					{
						setVoidAir(renderColumnData, renderDataIndex, bottomY, blockHeight, skyLight, blockLight);
					}
					continue;
				}
			}
			else if (ignoreBlock)
			{
				skylightToApplyToNextBlock = skyLight;
				continue;
			}
			boolean drawnAsModel = isDrawnAsModel(ctx, blockId, modelsInThisColumn);
			boolean ignoreNonSolidBlock = ignoreNonCollidingBlocks
					&& (blockFlags & GpuTerrainAttributeTables.F_SOLID) == 0
					&& (blockFlags & GpuTerrainAttributeTables.F_LIQUID) == 0
					&& (blockFlags & GpuTerrainAttributeTables.F_OPAQUE) == 0
					&& !drawnAsModel;
			boolean isSnowLayer = (blockFlags & GpuTerrainAttributeTables.F_SNOW) != 0 && !drawnAsModel;
			boolean isWaterSurfaceReplacement = (blockFlags & GpuTerrainAttributeTables.F_WATER_SURFACE) != 0 && !drawnAsModel;
			if (isSnowLayer || isWaterSurfaceReplacement)
			{
				int surfaceBlockColor = 0;
				if (isWaterSurfaceReplacement)
				{
					surfaceBlockColor = resolveColumnColor(ctx, x, z, attrs, biomeIdx, topY);
					blockId = -1;
					attrs = table.water;
					blockFlags = attrs.flags;
					blockMaterial = attrs.materialId;
				}
				blockHeight -= 1;
				if (blockHeight == 0)
				{
					ignoreNonSolidBlock = true;
					if (isSnowLayer)
					{
						int snowColor = resolveColumnColor(ctx, x, z, attrs, biomeIdx, topY);
						colorToApplyToNextBlock = ColorUtil.setAlpha(snowColor, 255);
					}
					else
					{
						int waterColor = resolveColumnColor(ctx, x, z, attrs, biomeIdx, topY);
						colorToApplyToNextBlock = tintWaterColor(waterColor, surfaceBlockColor);
					}
				}
			}
			if (ignoreNonSolidBlock)
			{
				int ignoredColor = resolveColumnColor(ctx, x, z, attrs, biomeIdx, topY);
				int ignoredAlpha = ColorUtil.getAlpha(ignoredColor);
				if (colorBelowWithAvoidedBlocks && !isWaterSurfaceReplacement)
				{
					if (ignoredAlpha != 0)
					{
						colorToApplyToNextBlock = ColorUtil.setAlpha(ignoredColor, 255);
					}
				}
				if (ignoredAlpha != 0)
				{
					skylightToApplyToNextBlock = skyLight;
					blocklightToApplyToNextBlock = blockLight;
				}
				if (fullDataIndex == count - 1)
				{
					setVoidAir(renderColumnData, renderDataIndex, bottomY, blockHeight, skyLight, blockLight);
				}
				continue;
			}
			int color;
			if (colorToApplyToNextBlock == -1)
			{
				int colorBlockId = (drawnAsModel && (blockFlags & GpuTerrainAttributeTables.F_WATERLOGGED) != 0) ? -1 : blockId;
				color = resolveColumnColor(ctx, x, z, attrsOf(ctx, colorBlockId), biomeIdx, topY);
				if (replacedBlockColor != 0)
				{
					color = tintWaterColor(color, replacedBlockColor);
				}
				if (skylightToApplyToNextBlock != -1)
				{
					skyLight = skylightToApplyToNextBlock;
					skylightToApplyToNextBlock = -1;
				}
				if (blocklightToApplyToNextBlock != -1)
				{
					blockLight = blocklightToApplyToNextBlock;
					blocklightToApplyToNextBlock = -1;
				}
			}
			else
			{
				color = colorToApplyToNextBlock;
				colorToApplyToNextBlock = -1;
				if (skylightToApplyToNextBlock != -1)
				{
					skyLight = skylightToApplyToNextBlock;
					skylightToApplyToNextBlock = -1;
				}
				if (blocklightToApplyToNextBlock != -1)
				{
					blockLight = blocklightToApplyToNextBlock;
					blocklightToApplyToNextBlock = -1;
				}
			}
			if (skyLight == LodUtil.MIN_MC_LIGHT && isDrawnAsModel(ctx, blockId, modelsInThisColumn))
			{
				int blockX = (GpuLodSection.sectionX(ctx.section) << (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + ctx.detail)) + (x << ctx.detail);
				int blockZ = (GpuLodSection.sectionZ(ctx.section) << (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + ctx.detail)) + (z << ctx.detail);
				skyLight = getSideSkyLight(ctx, attrs, blockX, blockZ, topY - 1);
			}
			boolean canMerge = blockId == lastBlockId
					|| (!isDrawnAsModel(ctx, blockId, modelsInThisColumn) && !isDrawnAsModel(ctx, lastBlockId, modelsInThisColumn));
			if (color == lastColor
					&& bottomY + blockHeight == lastBottom
					&& renderDataIndex > 0
					&& canMerge)
			{
				long columnData = renderColumnData.get(renderDataIndex - 1);
				columnData = RenderDataPointUtil.setYMin(columnData, bottomY);
				renderColumnData.set(renderDataIndex - 1, columnData);
			}
			else
			{
				isColumnVoid = false;
				long columnData = RenderDataPointUtil.createDataPoint(bottomY + blockHeight, bottomY, color, skyLight, blockLight, blockMaterial);
				renderColumnData.set(renderDataIndex, columnData);
				renderDataIndex++;
			}
			lastBottom = bottomY;
			lastColor = color;
			lastBlockId = blockId;
			lastBlockFlags = blockFlags;
			lastBlockMaterial = blockMaterial;
			airAfterLastBlock = false;
			if (isDrawnAsModel(ctx, blockId, modelsInThisColumn) && !isFaceFull(ctx, blockId, EDhDirection.DOWN))
			{
				skylightToApplyToNextBlock = skyLight;
				blocklightToApplyToNextBlock = blockLight;
			}
		}
		if (isColumnVoid)
		{
			renderColumnData.set(0, RenderDataPointUtil.EMPTY_DATA);
		}
	}

	private static void applyTopBlockData(Context ctx, int x, int z, boolean modelsInThisColumn,
			ColumnRenderView view, int[] blockIdx, int[] bottomYArr, int[] heightArr, int count, ColumnRenderSource source)
	{
		for (int renderIndex = 0; renderIndex < view.size; renderIndex++)
		{
			long renderData = view.get(renderIndex);
			if (!RenderDataPointUtil.doesDataPointExist(renderData) || RenderDataPointUtil.hasZeroHeight(renderData))
			{
				break;
			}
			int topBlockY = RenderDataPointUtil.getYMax(renderData) - 1;
			int materialId = RenderDataPointUtil.getBlockMaterialId(renderData);
			short setId = BlockRenderRegistry.FLAT_SET_ID;
			int blockIdOut = 0;
			int fluidAmount = RenderDataPointUtil.isFluid(renderData) ? LodUtil.MAX_FLUID_AMOUNT : LodUtil.NO_FLUID_AMOUNT;
			boolean waterlogged = false;
			for (int fullIndex = 0; fullIndex < count; fullIndex++)
			{
				int bottomY = bottomYArr[fullIndex];
				if (bottomY > topBlockY)
				{
					continue;
				}
				if (topBlockY < bottomY + heightArr[fullIndex])
				{
					int block = blockIdx[fullIndex];
					GpuTerrainAttributeTables.BlockAttributes attrs = ctx.table.block(block);
					int blockMaterial = attrs.materialId;
					if (materialId == EDhApiBlockMaterial.SNOW.index && blockMaterial != materialId && fullIndex > 0)
					{
						int aboveIdx = blockIdx[fullIndex - 1];
						GpuTerrainAttributeTables.BlockAttributes above = ctx.table.block(aboveIdx);
						if ((above.flags & GpuTerrainAttributeTables.F_AIR) == 0)
						{
							block = aboveIdx;
							attrs = above;
							blockMaterial = above.materialId;
						}
					}
					boolean replacedWithWater = isReplacedWithWater(ctx, modelsInThisColumn, blockIdx, fullIndex, count);
					int blockCacheId = block;
					if (replacedWithWater)
					{
						blockCacheId = -1;
						attrs = ctx.table.water;
					}
					if (source.hasSetIds())
					{
						setId = attrs.setId;
					}
					blockIdOut = attrs.blockId;
					int blockFluidAmount = blockCacheId >= 0 ? attrs.fluidAmount : ctx.table.water.fluidAmount;
					if (blockFluidAmount != LodUtil.NO_FLUID_AMOUNT)
					{
						fluidAmount = blockFluidAmount;
					}
					waterlogged = (attrs.flags & GpuTerrainAttributeTables.F_WATERLOGGED) != 0
							&& !isDrawnAsModel(ctx, blockCacheId, modelsInThisColumn);
				}
				break;
			}
			source.setDataPointAttributes(x, z, renderIndex, setId, blockIdOut, fluidAmount, waterlogged);
		}
	}

	private static boolean usesModelAtY(GpuTerrainAttributeTables table, int[] blockIdx, int[] bottomYArr, int[] heightArr,
			int count, int blockY)
	{
		int low = 0, high = count - 1;
		while (low <= high)
		{
			int middle = (low + high) >>> 1;
			int bottomY = bottomYArr[middle];
			if (blockY < bottomY)
			{
				low = middle + 1;
			}
			else if (blockY >= bottomY + heightArr[middle])
			{
				high = middle - 1;
			}
			else
			{
				return table.block(blockIdx[middle]).usesModel;
			}
		}
		return false;
	}

	private static int getSideSkyLight(Context ctx, GpuTerrainAttributeTables.BlockAttributes attrs, int blockX, int blockZ, int blockY)
	{
		int relX = blockX & (GpuLodSection.SECTION_WIDTH - 1);
		int relZ = blockZ & (GpuLodSection.SECTION_WIDTH - 1);
		int brightestLight = LodUtil.MIN_MC_LIGHT;
		for (EDhDirection direction : EDhDirection.CARDINAL_COMPASS)
		{
			if ((attrs.fullFaceMask & (1 << direction.faceIndex)) != 0)
			{
				continue;
			}
			int ax = relX + direction.normal.x;
			int az = relZ + direction.normal.z;
			if (ax < 0 || ax >= GpuLodSection.SECTION_WIDTH || az < 0 || az >= GpuLodSection.SECTION_WIDTH)
			{
				continue;
			}
			int column = ax + az * GpuLodSection.SECTION_WIDTH;
			int count = GpuLodSection.columnCount(ctx.section, column);
			int start = GpuLodSection.columnPointStart(ctx.section, column);
			int adjBlock = blockAtY(ctx.section, start, count, blockY);
			if (adjBlock < 0 || ctx.table.block(adjBlock).opacity != LodUtil.BLOCK_FULLY_TRANSPARENT)
			{
				continue;
			}
			for (int i = 0; i < count; i++)
			{
				int word1 = ctx.section[start + i * 2 + 1];
				int bottomY = (word1 >>> 12) & 0xFFF;
				if (bottomY <= blockY)
				{
					int sky = (word1 >>> 24) & 0xF;
					brightestLight = Math.max(brightestLight, sky - 1);
					break;
				}
			}
		}
		return brightestLight;
	}

	private static int blockAtY(int[] section, int start, int count, int blockY)
	{
		int low = 0, high = count - 1;
		while (low <= high)
		{
			int middle = (low + high) >>> 1;
			int word0 = section[start + middle * 2];
			int word1 = section[start + middle * 2 + 1];
			int bottomY = (word1 >>> 12) & 0xFFF;
			int height = word1 & 0xFFF;
			if (blockY < bottomY)
			{
				low = middle + 1;
			}
			else if (blockY >= bottomY + height)
			{
				high = middle - 1;
			}
			else
			{
				return word0 & 0xFFFF;
			}
		}
		return -1;
	}

	private static int tintWaterColor(int waterColor, int blockColor)
	{
		if (ColorUtil.getAlpha(blockColor) == 0)
		{
			return waterColor;
		}
		return ColorUtil.argbToInt(ColorUtil.getAlpha(waterColor),
				(ColorUtil.getRed(blockColor) + ColorUtil.getRed(waterColor)) / 2,
				(ColorUtil.getGreen(blockColor) + ColorUtil.getGreen(waterColor)) / 2,
				(ColorUtil.getBlue(blockColor) + ColorUtil.getBlue(waterColor)) / 2);
	}

	private static void setVoidAir(ColumnRenderView renderColumnData, int renderDataIndex,
			int bottomY, int blockHeight, int skyLight, int blockLight)
	{
		long lastDatapoint = RenderDataPointUtil.EMPTY_DATA;
		if (renderDataIndex > 0)
		{
			lastDatapoint = renderColumnData.get(renderDataIndex - 1);
		}
		int maxY = (bottomY + blockHeight);
		if (lastDatapoint != RenderDataPointUtil.EMPTY_DATA)
		{
			maxY = RenderDataPointUtil.getYMin(lastDatapoint);
		}
		long columnData = RenderDataPointUtil.createDataPoint(
				maxY, 0, ColorUtil.INVISIBLE, skyLight, blockLight, EDhApiBlockMaterial.AIR.index);
		renderColumnData.setVoid(columnData);
	}
}
