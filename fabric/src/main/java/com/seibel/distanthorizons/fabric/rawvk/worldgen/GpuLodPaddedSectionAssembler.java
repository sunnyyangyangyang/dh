package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import java.util.ArrayList;
import java.util.HashMap;

/** CPU assembler for GPS1: center GLS1 + 8 optional same-detail neighbor GLS1 sections -> 66x66 padded grid. */
public final class GpuLodPaddedSectionAssembler
{
	private GpuLodPaddedSectionAssembler() { }

	public static final int WEST = 0;
	public static final int EAST = 1;
	public static final int NORTH = 2;
	public static final int SOUTH = 3;
	public static final int NORTH_WEST = 4;
	public static final int NORTH_EAST = 5;
	public static final int SOUTH_WEST = 6;
	public static final int SOUTH_EAST = 7;

	public static final class Result
	{
		public final int[] words;
		public final boolean[] neighborUsable;
		public final int[][] blockRemaps;
		public final int[][] biomeRemaps;

		Result(int[] words, boolean[] neighborUsable, int[][] blockRemaps, int[][] biomeRemaps)
		{
			this.words = words;
			this.neighborUsable = neighborUsable;
			this.blockRemaps = blockRemaps;
			this.biomeRemaps = biomeRemaps;
		}
	}

	public static Result assemble(int[] center,
			int[] west, int[] east, int[] north, int[] south,
			int[] northWest, int[] northEast, int[] southWest, int[] southEast)
	{
		if (center == null || !GpuLodSection.isSection(center))
		{
			throw new IllegalArgumentException("not a GpuLodSection v1 center");
		}
		int[][] neighbors = { west, east, north, south, northWest, northEast, southWest, southEast };
		int detail = GpuLodSection.detail(center);
		int cx = GpuLodSection.sectionX(center);
		int cz = GpuLodSection.sectionZ(center);
		int minY = GpuLodSection.minY(center);
		int height = GpuLodSection.height(center);
		int[][] expected = {
				{ cx - 1, cz }, { cx + 1, cz }, { cx, cz - 1 }, { cx, cz + 1 },
				{ cx - 1, cz - 1 }, { cx + 1, cz - 1 }, { cx - 1, cz + 1 }, { cx + 1, cz + 1 }
		};
		boolean[] usable = new boolean[8];
		for (int i = 0; i < 8; i++)
		{
			int[] n = neighbors[i];
			usable[i] = n != null && GpuLodSection.isSection(n)
					&& GpuLodSection.detail(n) == detail
					&& GpuLodSection.minY(n) == minY
					&& GpuLodSection.height(n) == height
					&& GpuLodSection.sectionX(n) == expected[i][0]
					&& GpuLodSection.sectionZ(n) == expected[i][1];
		}

		ArrayList<String> blockKeys = new ArrayList<>();
		ArrayList<Integer> blockFlagsList = new ArrayList<>();
		HashMap<String, Integer> blockIndex = new HashMap<>();
		ArrayList<String> biomeKeys = new ArrayList<>();
		HashMap<String, Integer> biomeIndex = new HashMap<>();
		int centerBlockCount = GpuLodSection.blockPaletteCount(center);
		for (int i = 0; i < centerBlockCount; i++)
		{
			internBlock(GpuLodSection.blockKey(center, i), GpuLodSection.blockFlagsAt(center, i),
					blockKeys, blockFlagsList, blockIndex);
		}
		int centerBiomeCount = GpuLodSection.biomePaletteCount(center);
		for (int i = 0; i < centerBiomeCount; i++)
		{
			internBiome(GpuLodSection.biomeKey(center, i), biomeKeys, biomeIndex);
		}
		int[][] blockRemaps = new int[8][];
		int[][] biomeRemaps = new int[8][];
		for (int i = 0; i < 8; i++)
		{
			if (!usable[i])
			{
				blockRemaps[i] = new int[0];
				biomeRemaps[i] = new int[0];
				continue;
			}
			int[] n = neighbors[i];
			int bc = GpuLodSection.blockPaletteCount(n);
			blockRemaps[i] = new int[bc];
			for (int b = 0; b < bc; b++)
			{
				blockRemaps[i][b] = internBlock(GpuLodSection.blockKey(n, b), GpuLodSection.blockFlagsAt(n, b),
						blockKeys, blockFlagsList, blockIndex);
			}
			int mc = GpuLodSection.biomePaletteCount(n);
			biomeRemaps[i] = new int[mc];
			for (int b = 0; b < mc; b++)
			{
				biomeRemaps[i][b] = internBiome(GpuLodSection.biomeKey(n, b), biomeKeys, biomeIndex);
			}
		}
		if (blockKeys.size() > 65536 || biomeKeys.size() > 65536)
		{
			throw new IllegalArgumentException("padded palette exceeds 16-bit indices");
		}

		int totalPoints = 0;
		for (int gz = 0; gz < GpuLodPaddedSection.WIDTH; gz++)
		{
			for (int gx = 0; gx < GpuLodPaddedSection.WIDTH; gx++)
			{
				int rx = gx - 1;
				int rz = gz - 1;
				int[] src = center;
				int col = 0;
				if (rx >= 0 && rx < 64 && rz >= 0 && rz < 64)
				{
					col = rx + rz * 64;
				}
				else
				{
					int neighbor = -1;
					if (rx == -1 && rz >= 0 && rz < 64) { neighbor = WEST; col = 63 + rz * 64; }
					else if (rx == 64 && rz >= 0 && rz < 64) { neighbor = EAST; col = 0 + rz * 64; }
					else if (rz == -1 && rx >= 0 && rx < 64) { neighbor = NORTH; col = rx + 63 * 64; }
					else if (rz == 64 && rx >= 0 && rx < 64) { neighbor = SOUTH; col = rx; }
					else if (rx == -1 && rz == -1) { neighbor = NORTH_WEST; col = 63 + 63 * 64; }
					else if (rx == 64 && rz == -1) { neighbor = NORTH_EAST; col = 0 + 63 * 64; }
					else if (rx == -1 && rz == 64) { neighbor = SOUTH_WEST; col = 63; }
					else if (rx == 64 && rz == 64) { neighbor = SOUTH_EAST; col = 0; }
					if (neighbor < 0 || !usable[neighbor])
					{
						continue;
					}
					src = neighbors[neighbor];
				}
				totalPoints += GpuLodSection.columnCount(src, col);
			}
		}

		String[] blockKeysOut = blockKeys.toArray(new String[0]);
		String[] biomeKeysOut = biomeKeys.toArray(new String[0]);
		int[] blockFlagsOut = new int[blockFlagsList.size()];
		for (int i = 0; i < blockFlagsOut.length; i++) { blockFlagsOut[i] = blockFlagsList.get(i); }
		int pos = GpuLodPaddedSection.HEADER_WORDS;
		int blockFlagsOffset = pos;
		pos += blockKeysOut.length;
		int blockStringsOffset = pos;
		pos += RawChunkPayloadWriter.stringWords(blockKeysOut);
		int biomeStringsOffset = pos;
		pos += RawChunkPayloadWriter.stringWords(biomeKeysOut);
		int columnTableOffset = pos;
		pos += GpuLodPaddedSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		int pointsOffset = pos;
		int totalWords = pointsOffset + totalPoints * 2;
		int[] words = new int[totalWords];
		words[GpuLodSection.H_MAGIC] = GpuLodPaddedSection.MAGIC;
		words[GpuLodSection.H_VERSION] = GpuLodPaddedSection.VERSION;
		words[GpuLodSection.H_FLAGS] = (totalPoints == 0) ? GpuLodSection.FLAG_EMPTY : 0;
		words[GpuLodSection.H_DETAIL] = detail;
		words[GpuLodSection.H_SECTION_X] = cx;
		words[GpuLodSection.H_SECTION_Z] = cz;
		words[GpuLodSection.H_MIN_Y] = minY;
		words[GpuLodSection.H_HEIGHT] = height;
		words[GpuLodSection.H_COLUMN_COUNT] = GpuLodPaddedSection.COLUMN_COUNT;
		words[GpuLodSection.H_POINT_COUNT] = totalPoints;
		words[GpuLodSection.H_BLOCK_PALETTE_COUNT] = blockKeysOut.length;
		words[GpuLodSection.H_BIOME_PALETTE_COUNT] = biomeKeysOut.length;
		words[GpuLodSection.H_BLOCK_FLAGS_OFFSET] = blockFlagsOffset;
		words[GpuLodSection.H_BLOCK_STRINGS_OFFSET] = blockStringsOffset;
		words[GpuLodSection.H_BIOME_STRINGS_OFFSET] = biomeStringsOffset;
		words[GpuLodSection.H_COLUMN_TABLE_OFFSET] = columnTableOffset;
		words[GpuLodSection.H_POINTS_OFFSET] = pointsOffset;
		words[GpuLodSection.H_TOTAL_WORDS] = totalWords;
		words[GpuLodSection.H_GEN_STEP] = GpuLodSection.genStep(center);
		words[GpuLodSection.H_COMPRESSION_MODE] = GpuLodSection.compressionMode(center);
		int neighborMask = 0;
		for (int i = 0; i < 8; i++) { if (usable[i]) neighborMask |= 1 << i; }
		words[GpuLodPaddedSection.H_NEIGHBOR_MASK] = neighborMask;
		System.arraycopy(blockFlagsOut, 0, words, blockFlagsOffset, blockFlagsOut.length);
		RawChunkPayloadWriter.writeStrings(words, blockStringsOffset, blockKeysOut);
		RawChunkPayloadWriter.writeStrings(words, biomeStringsOffset, biomeKeysOut);

		int pointCursor = 0;
		for (int gz = 0; gz < GpuLodPaddedSection.WIDTH; gz++)
		{
			for (int gx = 0; gx < GpuLodPaddedSection.WIDTH; gx++)
			{
				int rx = gx - 1;
				int rz = gz - 1;
				int padded = gx + gz * GpuLodPaddedSection.WIDTH;
				int table = columnTableOffset + padded * 2;
				int[] src = center;
				int col = 0;
				int neighbor = -1;
				if (rx >= 0 && rx < 64 && rz >= 0 && rz < 64)
				{
					col = rx + rz * 64;
				}
				else
				{
					if (rx == -1 && rz >= 0 && rz < 64) { neighbor = WEST; col = 63 + rz * 64; }
					else if (rx == 64 && rz >= 0 && rz < 64) { neighbor = EAST; col = 0 + rz * 64; }
					else if (rz == -1 && rx >= 0 && rx < 64) { neighbor = NORTH; col = rx + 63 * 64; }
					else if (rz == 64 && rx >= 0 && rx < 64) { neighbor = SOUTH; col = rx; }
					else if (rx == -1 && rz == -1) { neighbor = NORTH_WEST; col = 63 + 63 * 64; }
					else if (rx == 64 && rz == -1) { neighbor = NORTH_EAST; col = 0 + 63 * 64; }
					else if (rx == -1 && rz == 64) { neighbor = SOUTH_WEST; col = 63; }
					else if (rx == 64 && rz == 64) { neighbor = SOUTH_EAST; col = 0; }
					if (neighbor < 0 || !usable[neighbor])
					{
						words[table] = pointsOffset + pointCursor * 2;
						words[table + 1] = 0;
						continue;
					}
					src = neighbors[neighbor];
				}
				int count = GpuLodSection.columnCount(src, col);
				int word1 = GpuLodSection.columnWord1(src, col);
				words[table] = pointsOffset + pointCursor * 2;
				words[table + 1] = (count & 0xFFFF) | (word1 & 0xFFFF0000);
				if (count > 0)
				{
					int start = GpuLodSection.columnPointStart(src, col);
					int[] blockRemap = neighbor < 0 ? null : blockRemaps[neighbor];
					int[] biomeRemap = neighbor < 0 ? null : biomeRemaps[neighbor];
					for (int p = 0; p < count; p++)
					{
						int word0 = src[start + p * 2];
						if (neighbor >= 0)
						{
							word0 = (blockRemap[word0 & 0xFFFF] & 0xFFFF)
									| ((biomeRemap[(word0 >>> 16) & 0xFFFF] & 0xFFFF) << 16);
						}
						int outPos = pointsOffset + (pointCursor + p) * 2;
						words[outPos] = word0;
						words[outPos + 1] = src[start + p * 2 + 1];
					}
				}
				pointCursor += count;
			}
		}
		return new Result(words, usable, blockRemaps, biomeRemaps);
	}

	private static int internBlock(String key, int flags, ArrayList<String> keys,
			ArrayList<Integer> flagsList, HashMap<String, Integer> indexByKey)
	{
		Integer index = indexByKey.get(key);
		if (index == null)
		{
			index = keys.size();
			keys.add(key);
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
