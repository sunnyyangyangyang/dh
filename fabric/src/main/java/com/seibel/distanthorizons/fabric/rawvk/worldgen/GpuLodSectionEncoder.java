package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import com.seibel.distanthorizons.core.dataObjects.fullData.FullDataPointIdMap;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.util.FullDataPointUtil;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.IBiomeWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * CPU adapter: encodes a FullDataSourceV2 section into the compact GLS1 format.
 * Used for CPU fallback (API overrides / unsupported modes) and for offline test-world
 * data preparation; the runtime GPU path produces the same format from RawChunkPayloads.
 */
public final class GpuLodSectionEncoder
{
	private GpuLodSectionEncoder() { }

	public static int[] encode(FullDataSourceV2 ds, ILevelWrapper levelWrapper)
	{
		long pos = ds.getPos();
		int detail = ds.getDataDetailLevel();
		int sectionX = DhSectionPos.getX(pos);
		int sectionZ = DhSectionPos.getZ(pos);
		int minY = levelWrapper.getMinHeight();
		int height = levelWrapper.getMaxHeight();
		if (height <= 0 || height > 0xFFF)
		{
			throw new IllegalArgumentException("unsupported level height " + height);
		}

		ArrayList<String> blockKeys = new ArrayList<>();
		ArrayList<Integer> blockFlags = new ArrayList<>();
		HashMap<String, Integer> blockIndexByKey = new HashMap<>();
		ArrayList<String> biomeKeys = new ArrayList<>();
		HashMap<String, Integer> biomeIndexByKey = new HashMap<>();
		FullDataPointIdMap mapping = ds.mapping;

		int[] counts = new int[GpuLodSection.COLUMN_COUNT];
		int[][] columnPoints = new int[GpuLodSection.COLUMN_COUNT][];
		int[] genSteps = new int[GpuLodSection.COLUMN_COUNT];
		int[] compressions = new int[GpuLodSection.COLUMN_COUNT];
		int totalPoints = 0;
		for (int cz = 0; cz < GpuLodSection.SECTION_WIDTH; cz++)
		{
			for (int cx = 0; cx < GpuLodSection.SECTION_WIDTH; cx++)
			{
				int column = cx + cz * GpuLodSection.SECTION_WIDTH;
				int cpuIndex = cx * FullDataSourceV2.WIDTH + cz;
				genSteps[column] = (byte) ds.columnGenerationSteps.getByte(cpuIndex);
				compressions[column] = (byte) ds.columnWorldCompressionMode.getByte(cpuIndex);
				LongArrayList source = ds.getColumnAtRelPos(cx, cz);
				if (source == null || source.isEmpty())
				{
					continue;
				}
				int count = 0;
				int[] points = new int[source.size() * 2];
				for (int i = 0; i < source.size(); i++)
				{
					long dp = source.getLong(i);
					if (dp == FullDataPointUtil.EMPTY_DATA_POINT)
					{
						continue;
					}
					int id = FullDataPointUtil.getId(dp);
					IBlockStateWrapper block = mapping.getBlockStateWrapper(id);
					IBiomeWrapper biome = mapping.getBiomeWrapper(id);
					int blockIdx = internBlock(block.getSerialString(), block, blockKeys, blockFlags, blockIndexByKey);
					int biomeIdx = internBiome(biome.getSerialString(), biomeKeys, biomeIndexByKey);
					int word1 = (FullDataPointUtil.getHeight(dp) & 0xFFF)
							| ((FullDataPointUtil.getBottomY(dp) & 0xFFF) << 12)
							| ((FullDataPointUtil.getSkyLight(dp) & 0xF) << 24)
							| ((FullDataPointUtil.getBlockLight(dp) & 0xF) << 28);
					points[count * 2] = (blockIdx & 0xFFFF) | ((biomeIdx & 0xFFFF) << 16);
					points[count * 2 + 1] = word1;
					count++;
				}
				if (count == 0)
				{
					continue;
				}
				counts[column] = count;
				columnPoints[column] = points;
				totalPoints += count;
			}
		}
		if (blockKeys.size() > 65536 || biomeKeys.size() > 65536)
		{
			throw new IllegalArgumentException("section palette exceeds 16-bit indices");
		}
		String[] blockKeysOut = blockKeys.toArray(new String[0]);
		String[] biomeKeysOut = biomeKeys.toArray(new String[0]);
		int[] blockFlagsOut = new int[blockFlags.size()];
		for (int i = 0; i < blockFlagsOut.length; i++) { blockFlagsOut[i] = blockFlags.get(i); }

		int cursor = GpuLodSection.HEADER_WORDS;
		int blockFlagsOffset = cursor;
		cursor += blockKeysOut.length;
		int blockStringsOffset = cursor;
		cursor += RawChunkPayloadWriter.stringWords(blockKeysOut);
		int biomeStringsOffset = cursor;
		cursor += RawChunkPayloadWriter.stringWords(biomeKeysOut);
		int columnTableOffset = cursor;
		cursor += GpuLodSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		int pointsOffset = cursor;
		int totalWords = pointsOffset + totalPoints * 2;
		int[] words = new int[totalWords];
		int minGen = Integer.MAX_VALUE;
		int maxComp = 0;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int gen = genSteps[c];
			int comp = compressions[c];
			if (gen < minGen) { minGen = gen; }
			if (comp > maxComp) { maxComp = comp; }
		}
		if (minGen == Integer.MAX_VALUE) { minGen = 0; }
		int flags = (totalPoints == 0) ? GpuLodSection.FLAG_EMPTY : 0;
		if (Boolean.TRUE.equals(ds.applyToParent)) { flags |= GpuLodSection.FLAG_APPLY_TO_PARENT; }
		if (Boolean.TRUE.equals(ds.applyToChildren)) { flags |= GpuLodSection.FLAG_APPLY_TO_CHILDREN; }
		if (Boolean.TRUE.equals(ds.regenerateLeaf)) { flags |= GpuLodSection.FLAG_REGENERATE_LEAF; }
		words[GpuLodSection.H_MAGIC] = GpuLodSection.MAGIC;
		words[GpuLodSection.H_VERSION] = GpuLodSection.VERSION;
		words[GpuLodSection.H_FLAGS] = flags;
		words[GpuLodSection.H_DETAIL] = detail;
		words[GpuLodSection.H_SECTION_X] = sectionX;
		words[GpuLodSection.H_SECTION_Z] = sectionZ;
		words[GpuLodSection.H_MIN_Y] = minY;
		words[GpuLodSection.H_HEIGHT] = height;
		words[GpuLodSection.H_COLUMN_COUNT] = GpuLodSection.COLUMN_COUNT;
		words[GpuLodSection.H_POINT_COUNT] = totalPoints;
		words[GpuLodSection.H_BLOCK_PALETTE_COUNT] = blockKeysOut.length;
		words[GpuLodSection.H_BIOME_PALETTE_COUNT] = biomeKeysOut.length;
		words[GpuLodSection.H_BLOCK_FLAGS_OFFSET] = blockFlagsOffset;
		words[GpuLodSection.H_BLOCK_STRINGS_OFFSET] = blockStringsOffset;
		words[GpuLodSection.H_BIOME_STRINGS_OFFSET] = biomeStringsOffset;
		words[GpuLodSection.H_COLUMN_TABLE_OFFSET] = columnTableOffset;
		words[GpuLodSection.H_POINTS_OFFSET] = pointsOffset;
		words[GpuLodSection.H_TOTAL_WORDS] = totalWords;
		words[GpuLodSection.H_GEN_STEP] = minGen & 0xFF;
		words[GpuLodSection.H_COMPRESSION_MODE] = maxComp & 0xFF;
		System.arraycopy(blockFlagsOut, 0, words, blockFlagsOffset, blockFlagsOut.length);
		RawChunkPayloadWriter.writeStrings(words, blockStringsOffset, blockKeysOut);
		RawChunkPayloadWriter.writeStrings(words, biomeStringsOffset, biomeKeysOut);
		int pointCursor = 0;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int table = columnTableOffset + c * GpuLodSection.COLUMN_WORDS;
			words[table] = pointsOffset + pointCursor * 2;
			words[table + 1] = (counts[c] & 0xFFFF)
					| ((genSteps[c] & 0xFF) << 16)
					| ((compressions[c] & 0xFF) << 24);
			int[] pts = columnPoints[c];
			if (pts != null)
			{
				System.arraycopy(pts, 0, words, pointsOffset + pointCursor * 2, counts[c] * 2);
				pointCursor += counts[c];
			}
		}
		return words;
	}

	public static int[] reencodeHeaderOnly(FullDataSourceV2 ds, ILevelWrapper levelWrapper)
	{
		return encode(ds, levelWrapper);
	}

	private static int internBlock(String key, IBlockStateWrapper block, ArrayList<String> keys,
			ArrayList<Integer> flagsList, HashMap<String, Integer> indexByKey)
	{
		Integer index = indexByKey.get(key);
		if (index == null)
		{
			index = keys.size();
			keys.add(key);
			int flags = 0;
			if (block.isAir()) { flags |= RawChunkPayload.BLOCK_FLAG_AIR; }
			if (block.isSolid()) { flags |= RawChunkPayload.BLOCK_FLAG_SOLID; }
			if (block.isLiquid()) { flags |= RawChunkPayload.BLOCK_FLAG_LIQUID; }
			if (block.isFullBlock()) { flags |= RawChunkPayload.BLOCK_FLAG_FULL_BLOCK; }
			flags |= (block.getOpacity() & RawChunkPayload.BLOCK_OPACITY_MASK) << RawChunkPayload.BLOCK_OPACITY_SHIFT;
			flagsList.add(flags);
			indexByKey.put(key, index);
		}
		return index;
	}

	private static int internBiome(String key, ArrayList<String> keys, HashMap<String, Integer> indexByKey)
	{
		Integer index = indexByKey.get(key);
		if (index == null)
		{
			index = keys.size();
			keys.add(key);
			indexByKey.put(key, index);
		}
		return index;
	}
}
