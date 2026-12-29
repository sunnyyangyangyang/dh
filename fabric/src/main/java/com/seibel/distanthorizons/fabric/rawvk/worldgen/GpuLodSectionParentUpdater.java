package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;

/**
 * CPU reference for one parent update GLS1(d-1) -> GLS1(d), mirroring
 * FullDataSourceV2.updateFromDataSource(parent input = one child section).
 * Handles palette union/remap, 2x2 merge, genStep/compression, placeholder skip,
 * and VISUALLY_EQUAL occlusion culling, and builds the GPU job metadata.
 */
public final class GpuLodSectionParentUpdater
{
	private GpuLodSectionParentUpdater() { }

	public static final int M_HAS_PARENT = 0;
	public static final int M_CHILD_OFFSET_X = 1;
	public static final int M_CHILD_OFFSET_Z = 2;
	public static final int M_HEIGHT = 3;
	public static final int M_MIN_Y = 4;
	public static final int M_WORLD_COMPRESSION = 5;
	public static final int M_OLD_BLOCK_COUNT = 6;
	public static final int M_OLD_BIOME_COUNT = 7;
	public static final int M_CHILD_BLOCK_COUNT = 8;
	public static final int M_CHILD_BIOME_COUNT = 9;
	public static final int M_NEW_BLOCK_COUNT = 10;
	public static final int M_NEW_BIOME_COUNT = 11;
	public static final int M_OLD_BLOCK_REMAP = 12;
	public static final int M_OLD_BIOME_REMAP = 13;
	public static final int M_CHILD_BLOCK_REMAP = 14;
	public static final int M_CHILD_BIOME_REMAP = 15;
	public static final int M_NEW_BLOCK_FLAGS = 16;
	public static final int M_OUTPUT_CAPACITY = 17;
	public static final int M_HEADER_WORDS = 18;

	private static final int[] EMPTY = new int[0];

	public static final class Result
	{
		public final int[] words;
		public final int[] meta;
		public final int parentDetail;
		public final int parentSectionX;
		public final int parentSectionZ;
		public final int childOffsetX;
		public final int childOffsetZ;
		public final int minY;
		public final int height;

		Result(int[] words, int[] meta, int parentDetail, int parentSectionX, int parentSectionZ,
				int childOffsetX, int childOffsetZ, int minY, int height)
		{
			this.words = words;
			this.meta = meta;
			this.parentDetail = parentDetail;
			this.parentSectionX = parentSectionX;
			this.parentSectionZ = parentSectionZ;
			this.childOffsetX = childOffsetX;
			this.childOffsetZ = childOffsetZ;
			this.minY = minY;
			this.height = height;
		}
	}

	public static Result apply(int[] existingParent, int[] child, int worldCompressionMode)
	{
		if (child == null || !GpuLodSection.isSection(child))
		{
			throw new IllegalArgumentException("not a GpuLodSection v1 child");
		}
		int childDetail = GpuLodSection.detail(child);
		int parentDetail = childDetail + 1;
		int childX = GpuLodSection.sectionX(child);
		int childZ = GpuLodSection.sectionZ(child);
		int parentX = childX >> 1;
		int parentZ = childZ >> 1;
		int offX = (childX & 1) * 32;
		int offZ = (childZ & 1) * 32;
		int minY = GpuLodSection.minY(child);
		int height = GpuLodSection.height(child);
		if (height <= 0 || height > 0xFFF)
		{
			throw new IllegalArgumentException("unsupported section height " + height);
		}
		if (existingParent != null)
		{
			if (!GpuLodSection.isSection(existingParent)
					|| GpuLodSection.detail(existingParent) != parentDetail
					|| GpuLodSection.sectionX(existingParent) != parentX
					|| GpuLodSection.sectionZ(existingParent) != parentZ
					|| GpuLodSection.minY(existingParent) != minY
					|| GpuLodSection.height(existingParent) != height)
			{
				throw new IllegalArgumentException("existing parent section mismatch");
			}
		}

		// union palettes: keep existing parent order first, then append new child keys
		ArrayList<String> blockKeys = new ArrayList<>();
		ArrayList<Integer> blockFlagsList = new ArrayList<>();
		HashMap<String, Integer> blockIndex = new HashMap<>();
		ArrayList<String> biomeKeys = new ArrayList<>();
		HashMap<String, Integer> biomeIndex = new HashMap<>();

		int oldBlockCount = (existingParent == null) ? 0 : GpuLodSection.blockPaletteCount(existingParent);
		int[] oldBlockRemap = new int[oldBlockCount];
		for (int i = 0; i < oldBlockCount; i++)
		{
			oldBlockRemap[i] = internBlock(GpuLodSection.blockKey(existingParent, i),
					GpuLodSection.blockFlagsAt(existingParent, i), blockKeys, blockFlagsList, blockIndex);
		}
		int oldBiomeCount = (existingParent == null) ? 0 : GpuLodSection.biomePaletteCount(existingParent);
		int[] oldBiomeRemap = new int[oldBiomeCount];
		for (int i = 0; i < oldBiomeCount; i++)
		{
			oldBiomeRemap[i] = internBiome(GpuLodSection.biomeKey(existingParent, i), biomeKeys, biomeIndex);
		}
		int childBlockCount = GpuLodSection.blockPaletteCount(child);
		int[] childBlockRemap = new int[childBlockCount];
		for (int i = 0; i < childBlockCount; i++)
		{
			childBlockRemap[i] = internBlock(GpuLodSection.blockKey(child, i),
					GpuLodSection.blockFlagsAt(child, i), blockKeys, blockFlagsList, blockIndex);
		}
		int childBiomeCount = GpuLodSection.biomePaletteCount(child);
		int[] childBiomeRemap = new int[childBiomeCount];
		for (int i = 0; i < childBiomeCount; i++)
		{
			childBiomeRemap[i] = internBiome(GpuLodSection.biomeKey(child, i), biomeKeys, biomeIndex);
		}
		int newBlockCount = blockKeys.size();
		int newBiomeCount = biomeKeys.size();
		if (newBlockCount > 65536 || newBiomeCount > 65536)
		{
			throw new IllegalArgumentException("section palette exceeds 16-bit indices");
		}
		int[] newBlockFlags = new int[newBlockCount];
		for (int i = 0; i < newBlockCount; i++) { newBlockFlags[i] = blockFlagsList.get(i); }

		int[][] columns = new int[GpuLodSection.COLUMN_COUNT][];
		int[] genSteps = new int[GpuLodSection.COLUMN_COUNT];
		int[] compressions = new int[GpuLodSection.COLUMN_COUNT];
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			if (existingParent == null)
			{
				columns[c] = EMPTY;
				continue;
			}
			int count = GpuLodSection.columnCount(existingParent, c);
			if (count == 0)
			{
				columns[c] = EMPTY;
			}
			else
			{
				int start = GpuLodSection.columnPointStart(existingParent, c);
				int[] pts = new int[count * 2];
				for (int p = 0; p < count; p++)
				{
					int word0 = existingParent[start + p * 2];
					int blockIdx = word0 & 0xFFFF;
					int biomeIdx = (word0 >>> 16) & 0xFFFF;
					pts[p * 2] = (oldBlockRemap[blockIdx] & 0xFFFF) | ((oldBiomeRemap[biomeIdx] & 0xFFFF) << 16);
					pts[p * 2 + 1] = existingParent[start + p * 2 + 1];
				}
				columns[c] = pts;
			}
			int word1 = GpuLodSection.columnWord1(existingParent, c);
			genSteps[c] = signedByte((word1 >>> 16) & 0xFF);
			compressions[c] = (word1 >>> 24) & 0xFF;
		}

		// decode child columns once, remapped into the output palette
		int[][] childCols = new int[GpuLodSection.COLUMN_COUNT][];
		int[] childGen = new int[GpuLodSection.COLUMN_COUNT];
		int[] childComp = new int[GpuLodSection.COLUMN_COUNT];
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int count = GpuLodSection.columnCount(child, c);
			if (count == 0)
			{
				childCols[c] = EMPTY;
			}
			else
			{
				int start = GpuLodSection.columnPointStart(child, c);
				int[] pts = new int[count * 2];
				for (int p = 0; p < count; p++)
				{
					int word0 = child[start + p * 2];
					int blockIdx = word0 & 0xFFFF;
					int biomeIdx = (word0 >>> 16) & 0xFFFF;
					pts[p * 2] = (childBlockRemap[blockIdx] & 0xFFFF) | ((childBiomeRemap[biomeIdx] & 0xFFFF) << 16);
					pts[p * 2 + 1] = child[start + p * 2 + 1];
				}
				childCols[c] = pts;
			}
			int word1 = GpuLodSection.columnWord1(child, c);
			childGen[c] = signedByte((word1 >>> 16) & 0xFF);
			childComp[c] = (word1 >>> 24) & 0xFF;
		}

		int capacity = height + 2;
		boolean dataChanged = false;
		for (int qx = 0; qx < 32; qx++)
		{
			for (int qz = 0; qz < 32; qz++)
			{
				int cx = qx * 2;
				int cz = qz * 2;
				int c0 = cx + cz * 64;
				int c1 = cx + (cz + 1) * 64;
				int c2 = (cx + 1) + cz * 64;
				int c3 = (cx + 1) + (cz + 1) * 64;
				int minGen = Math.min(Math.min(childGen[c0], childGen[c1]), Math.min(childGen[c2], childGen[c3]));
				int maxComp = Math.max(Math.max(childComp[c0], childComp[c1]), Math.max(childComp[c2], childComp[c3]));
				int recipient = (qx + offX) + (qz + offZ) * 64;
				if (minGen == -1 && genSteps[recipient] > 0)
				{
					// DOWN_SAMPLED placeholder must not replace already generated parent data
					continue;
				}
				int[] merged = mergeColumns(childCols[c0], childCols[c1], childCols[c2], childCols[c3],
						height, capacity, newBlockFlags);
				if (!Arrays.equals(columns[recipient], merged))
				{
					dataChanged = true;
				}
				columns[recipient] = merged;
				genSteps[recipient] = minGen;
				compressions[recipient] = maxComp;
			}
		}

		if (dataChanged && worldCompressionMode != 0)
		{
			cullHiddenDatapoints(columns, newBlockFlags);
		}

		// pack GLS1
		int[] blockFlagsOut = new int[newBlockCount];
		for (int i = 0; i < newBlockCount; i++) { blockFlagsOut[i] = blockFlagsList.get(i); }
		String[] blockKeysOut = blockKeys.toArray(new String[0]);
		String[] biomeKeysOut = biomeKeys.toArray(new String[0]);
		int pos = GpuLodSection.HEADER_WORDS;
		int blockFlagsOffset = pos;
		pos += newBlockCount;
		int blockStringsOffset = pos;
		pos += RawChunkPayloadWriter.stringWords(blockKeysOut);
		int biomeStringsOffset = pos;
		pos += RawChunkPayloadWriter.stringWords(biomeKeysOut);
		int columnTableOffset = pos;
		pos += GpuLodSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		int pointsOffset = pos;
		int totalPoints = 0;
		int headerMinGen = Integer.MAX_VALUE;
		int headerMaxComp = 0;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			totalPoints += columns[c].length / 2;
			headerMinGen = Math.min(headerMinGen, genSteps[c]);
			headerMaxComp = Math.max(headerMaxComp, compressions[c]);
		}
		int totalWords = pointsOffset + totalPoints * 2;
		int[] words = new int[totalWords];
		words[GpuLodSection.H_MAGIC] = GpuLodSection.MAGIC;
		words[GpuLodSection.H_VERSION] = GpuLodSection.VERSION;
		words[GpuLodSection.H_FLAGS] = (totalPoints == 0) ? GpuLodSection.FLAG_EMPTY : 0;
		words[GpuLodSection.H_DETAIL] = parentDetail;
		words[GpuLodSection.H_SECTION_X] = parentX;
		words[GpuLodSection.H_SECTION_Z] = parentZ;
		words[GpuLodSection.H_MIN_Y] = minY;
		words[GpuLodSection.H_HEIGHT] = height;
		words[GpuLodSection.H_COLUMN_COUNT] = GpuLodSection.COLUMN_COUNT;
		words[GpuLodSection.H_POINT_COUNT] = totalPoints;
		words[GpuLodSection.H_BLOCK_PALETTE_COUNT] = newBlockCount;
		words[GpuLodSection.H_BIOME_PALETTE_COUNT] = newBiomeCount;
		words[GpuLodSection.H_BLOCK_FLAGS_OFFSET] = blockFlagsOffset;
		words[GpuLodSection.H_BLOCK_STRINGS_OFFSET] = blockStringsOffset;
		words[GpuLodSection.H_BIOME_STRINGS_OFFSET] = biomeStringsOffset;
		words[GpuLodSection.H_COLUMN_TABLE_OFFSET] = columnTableOffset;
		words[GpuLodSection.H_POINTS_OFFSET] = pointsOffset;
		words[GpuLodSection.H_TOTAL_WORDS] = totalWords;
		words[GpuLodSection.H_GEN_STEP] = headerMinGen & 0xFF;
		words[GpuLodSection.H_COMPRESSION_MODE] = headerMaxComp & 0xFF;
		System.arraycopy(blockFlagsOut, 0, words, blockFlagsOffset, blockFlagsOut.length);
		RawChunkPayloadWriter.writeStrings(words, blockStringsOffset, blockKeysOut);
		RawChunkPayloadWriter.writeStrings(words, biomeStringsOffset, biomeKeysOut);
		int pointCursor = 0;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int count = columns[c].length / 2;
			int table = columnTableOffset + c * GpuLodSection.COLUMN_WORDS;
			words[table] = pointsOffset + pointCursor * 2;
			words[table + 1] = (count & 0xFFFF)
					| ((genSteps[c] & 0xFF) << 16)
					| ((compressions[c] & 0xFF) << 24);
			System.arraycopy(columns[c], 0, words, pointsOffset + pointCursor * 2, count * 2);
			pointCursor += count;
		}

		// GPU job metadata
		int metaSize = M_HEADER_WORDS + oldBlockRemap.length + oldBiomeRemap.length
				+ childBlockRemap.length + childBiomeRemap.length + newBlockCount;
		int[] meta = new int[metaSize];
		meta[M_HAS_PARENT] = (existingParent == null) ? 0 : 1;
		meta[M_CHILD_OFFSET_X] = offX;
		meta[M_CHILD_OFFSET_Z] = offZ;
		meta[M_HEIGHT] = height;
		meta[M_MIN_Y] = minY;
		meta[M_WORLD_COMPRESSION] = worldCompressionMode;
		meta[M_OLD_BLOCK_COUNT] = oldBlockRemap.length;
		meta[M_OLD_BIOME_COUNT] = oldBiomeRemap.length;
		meta[M_CHILD_BLOCK_COUNT] = childBlockRemap.length;
		meta[M_CHILD_BIOME_COUNT] = childBiomeRemap.length;
		meta[M_NEW_BLOCK_COUNT] = newBlockCount;
		meta[M_NEW_BIOME_COUNT] = newBiomeCount;
		int cursor = M_HEADER_WORDS;
		meta[M_OLD_BLOCK_REMAP] = cursor;
		System.arraycopy(oldBlockRemap, 0, meta, cursor, oldBlockRemap.length);
		cursor += oldBlockRemap.length;
		meta[M_OLD_BIOME_REMAP] = cursor;
		System.arraycopy(oldBiomeRemap, 0, meta, cursor, oldBiomeRemap.length);
		cursor += oldBiomeRemap.length;
		meta[M_CHILD_BLOCK_REMAP] = cursor;
		System.arraycopy(childBlockRemap, 0, meta, cursor, childBlockRemap.length);
		cursor += childBlockRemap.length;
		meta[M_CHILD_BIOME_REMAP] = cursor;
		System.arraycopy(childBiomeRemap, 0, meta, cursor, childBiomeRemap.length);
		cursor += childBiomeRemap.length;
		meta[M_NEW_BLOCK_FLAGS] = cursor;
		System.arraycopy(blockFlagsOut, 0, meta, cursor, blockFlagsOut.length);
		meta[M_OUTPUT_CAPACITY] = totalWords;
		return new Result(words, meta, parentDetail, parentX, parentZ, offX, offZ, minY, height);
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

	private static int signedByte(int value)
	{
		value &= 0xFF;
		return (value >= 128) ? value - 256 : value;
	}

	private static int pointBottom(int word1) { return (word1 >>> 12) & 0xFFF; }
	private static int pointHeight(int word1) { return word1 & 0xFFF; }

	private static boolean isAirId(int id, int[] blockFlags)
	{
		return (blockFlags[id & 0xFFFF] & RawChunkPayload.BLOCK_FLAG_AIR) != 0;
	}

	private static int mostCommon(int[] ids, int[] blockFlags)
	{
		int value0 = ids[0], value1 = ids[1], value2 = ids[2], value3 = ids[3];
		int count0 = 0, count1 = 0, count2 = 0, count3 = 0;
		for (int i = 0; i < 4; i++)
		{
			int value = ids[i];
			if (isAirId(value, blockFlags))
			{
				continue;
			}
			if (value == value0) { count0++; }
			else if (value == value1) { count1++; }
			else if (value == value2) { count2++; }
			else { count3++; }
		}
		int maxCount = Math.max(count0, Math.max(count1, Math.max(count2, count3)));
		if (maxCount == count0) { return value0; }
		else if (maxCount == count1) { return value1; }
		else if (maxCount == count2) { return value2; }
		else { return value3; }
	}

	private static int averageWithId(int[] slice, int[] ids, int winningId)
	{
		int sum = 0;
		int count = 0;
		for (int i = 0; i < 4; i++)
		{
			if (ids[i] == winningId)
			{
				sum += slice[i];
				count++;
			}
		}
		if (count == 0)
		{
			return (slice[0] + slice[1] + slice[2] + slice[3]) / 4;
		}
		return sum / count;
	}

	private static int[] mergeColumns(int[] col0, int[] col1, int[] col2, int[] col3,
			int height, int capacity, int[] blockFlags)
	{
		int[][] cols = { col0, col1, col2, col3 };
		int startY = Integer.MAX_VALUE;
		int endY = Integer.MIN_VALUE;
		for (int i = 0; i < 4; i++)
		{
			int[] col = cols[i];
			for (int p = 0; p < col.length / 2; p++)
			{
				int word1 = col[p * 2 + 1];
				int bottom = pointBottom(word1);
				int top = bottom + pointHeight(word1);
				if (bottom < startY) { startY = bottom; }
				if (top > endY) { endY = top; }
			}
		}
		if (startY == Integer.MAX_VALUE || endY <= startY)
		{
			return EMPTY;
		}
		int[] indices = new int[4];
		for (int i = 0; i < 4; i++) { indices[i] = cols[i].length / 2 - 1; }
		int[] ids = new int[4];
		int[] blockLights = new int[4];
		int[] skyLights = new int[4];
		int[] temp = new int[2 * capacity];
		int outCount = 0;
		int lastId = 0;
		int lastBlockLight = 0;
		int lastSkyLight = 0;
		int currentMinY = 0;
		int accumulatedHeight = 0;
		for (int y = startY; y < endY; y++)
		{
			Arrays.fill(ids, 0);
			Arrays.fill(blockLights, 0);
			Arrays.fill(skyLights, 0);
			for (int i = 0; i < 4; i++)
			{
				int[] col = cols[i];
				int j = indices[i];
				while (j >= 0)
				{
					int word1 = col[j * 2 + 1];
					int bottom = pointBottom(word1);
					int top = bottom + pointHeight(word1);
					if (y >= top)
					{
						j--;
						continue;
					}
					if (y >= bottom && y < top)
					{
						ids[i] = col[j * 2];
						blockLights[i] = (word1 >>> 28) & 0xF;
						skyLights[i] = (word1 >>> 24) & 0xF;
					}
					break;
				}
				indices[i] = j;
			}
			int id = mostCommon(ids, blockFlags);
			int blockLight = averageWithId(blockLights, ids, id);
			int skyLight = averageWithId(skyLights, ids, id);
			if (accumulatedHeight == 0)
			{
				lastId = id;
				lastBlockLight = blockLight;
				lastSkyLight = skyLight;
				currentMinY = y;
				accumulatedHeight = 1;
			}
			else if (id != lastId || blockLight != lastBlockLight || skyLight != lastSkyLight)
			{
				if (outCount >= capacity)
				{
					throw new IllegalStateException("parent column capacity exceeded");
				}
				temp[outCount * 2] = lastId;
				temp[outCount * 2 + 1] = encodePoint(accumulatedHeight, currentMinY, lastBlockLight, lastSkyLight);
				outCount++;
				lastId = id;
				lastBlockLight = blockLight;
				lastSkyLight = skyLight;
				currentMinY = y;
				accumulatedHeight = 1;
			}
			else
			{
				accumulatedHeight++;
			}
		}
		if (accumulatedHeight > 0)
		{
			if (outCount >= capacity)
			{
				throw new IllegalStateException("parent column capacity exceeded");
			}
			temp[outCount * 2] = lastId;
			temp[outCount * 2 + 1] = encodePoint(accumulatedHeight, currentMinY, lastBlockLight, lastSkyLight);
			outCount++;
		}
		int[] result = new int[outCount * 2];
		for (int i = 0; i < outCount; i++)
		{
			int src = (outCount - 1 - i) * 2;
			result[i * 2] = temp[src];
			result[i * 2 + 1] = temp[src + 1];
		}
		return result;
	}

	private static int encodePoint(int height, int minYRel, int blockLight, int skyLight)
	{
		return (height & 0xFFF)
				| ((minYRel & 0xFFF) << 12)
				| ((skyLight & 0xF) << 24)
				| ((blockLight & 0xF) << 28);
	}

	private static boolean isSeeThrough(int word0, int[] blockFlags)
	{
		int flags = blockFlags[word0 & 0xFFFF];
		int opacity = (flags >>> RawChunkPayload.BLOCK_OPACITY_SHIFT) & RawChunkPayload.BLOCK_OPACITY_MASK;
		return opacity < 16 || (flags & RawChunkPayload.BLOCK_FLAG_FULL_BLOCK) == 0;
	}

	private static int checkOcclusion(int centerWord0, int centerWord1, int[] adjacent, int adjacentIndex,
			int[] blockFlags)
	{
		int adjacentCount = adjacent.length / 2;
		if (adjacentCount == 0)
		{
			return ~adjacentIndex;
		}
		if (adjacentCount == 1 && adjacent[0] == 0 && adjacent[1] == 0)
		{
			return ~adjacentIndex;
		}
		int bottomOfCenter = pointBottom(centerWord1);
		int topOfCenter = bottomOfCenter + pointHeight(centerWord1);
		for (; adjacentIndex >= 0; adjacentIndex--)
		{
			int adjacentWord0 = adjacent[adjacentIndex * 2];
			int adjacentWord1 = adjacent[adjacentIndex * 2 + 1];
			int topOfAdjacent = pointBottom(adjacentWord1) + pointHeight(adjacentWord1);
			if (topOfAdjacent <= bottomOfCenter)
			{
				continue;
			}
			else if (isSeeThrough(adjacentWord0, blockFlags))
			{
				return ~adjacentIndex;
			}
			else if (topOfAdjacent >= topOfCenter)
			{
				return adjacentIndex;
			}
		}
		return ~adjacentIndex;
	}

	private static void cullHiddenDatapoints(int[][] columns, int[] blockFlags)
	{
		for (int x = 0; x < 64; x++)
		{
			for (int z = 0; z < 64; z++)
			{
				int centerIdx = x + z * 64;
				int[] center = columns[centerIdx];
				int centerCount = center.length / 2;
				if (centerCount <= 1)
				{
					continue;
				}
				if (x == 0 || x == 63 || z == 0 || z == 63)
				{
					continue;
				}
				int posXIdx = (x + 1) + z * 64;
				int negXIdx = (x - 1) + z * 64;
				int posZIdx = x + (z + 1) * 64;
				int negZIdx = x + (z - 1) * 64;
				if (columns[posXIdx].length == 0 || columns[negXIdx].length == 0
						|| columns[posZIdx].length == 0 || columns[negZIdx].length == 0)
				{
					continue;
				}
				int[] posXColumn = columns[posXIdx];
				int[] negXColumn = columns[negXIdx];
				int[] posZColumn = columns[posZIdx];
				int[] negZColumn = columns[negZIdx];
				int posXIndex = posXColumn.length / 2 - 1;
				int negXIndex = negXColumn.length / 2 - 1;
				int posZIndex = posZColumn.length / 2 - 1;
				int negZIndex = negZColumn.length / 2 - 1;
				for (int centerIndex = centerCount - 1; centerIndex >= 0; centerIndex--)
				{
					int currentWord0 = center[centerIndex * 2];
					int currentWord1 = center[centerIndex * 2 + 1];
					if (isSeeThrough(currentWord0, blockFlags))
					{
						continue;
					}
					if (centerIndex == 0 || isSeeThrough(center[(centerIndex - 1) * 2], blockFlags))
					{
						continue;
					}
					if (centerIndex + 1 < centerCount && isSeeThrough(center[(centerIndex + 1) * 2], blockFlags))
					{
						continue;
					}
					if (centerIndex + 1 == centerCount)
					{
						continue;
					}
					posXIndex = checkOcclusion(currentWord0, currentWord1, posXColumn, posXIndex, blockFlags);
					if (posXIndex < 0) { posXIndex = ~posXIndex; continue; }
					negXIndex = checkOcclusion(currentWord0, currentWord1, negXColumn, negXIndex, blockFlags);
					if (negXIndex < 0) { negXIndex = ~negXIndex; continue; }
					posZIndex = checkOcclusion(currentWord0, currentWord1, posZColumn, posZIndex, blockFlags);
					if (posZIndex < 0) { posZIndex = ~posZIndex; continue; }
					negZIndex = checkOcclusion(currentWord0, currentWord1, negZColumn, negZIndex, blockFlags);
					if (negZIndex < 0) { negZIndex = ~negZIndex; continue; }
					int removedBottom = pointBottom(currentWord1);
					int removedHeight = pointHeight(currentWord1);
					int[] newColumn = new int[center.length - 2];
					System.arraycopy(center, 0, newColumn, 0, centerIndex * 2);
					System.arraycopy(center, (centerIndex + 1) * 2, newColumn, centerIndex * 2,
							(centerCount - centerIndex - 1) * 2);
					int above = (centerIndex - 1) * 2;
					int aboveWord1 = newColumn[above + 1];
					int newHeight = removedHeight + pointHeight(aboveWord1);
					newColumn[above + 1] = (newHeight & 0xFFF)
							| ((removedBottom & 0xFFF) << 12)
							| (aboveWord1 & 0xFF000000);
					columns[centerIdx] = newColumn;
					center = newColumn;
					centerCount--;
				}
			}
		}
	}
}
