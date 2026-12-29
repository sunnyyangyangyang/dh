package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;

/**
 * CPU reference for one child update GLS1(d+1) -> GLS1(d), mirroring
 * FullDataSourceV2.downsampleFromOneAboveDetailLevel via updateFromDataSource.
 * Existing child columns with data are preserved; empty child columns copy the mapped
 * parent column. Every child column gets genStep=DOWN_SAMPLED and the parent column's
 * compression. dataChanged is true iff any child column was empty, which triggers
 * VISUALLY_EQUAL occlusion culling. Also builds the GPU job metadata.
 */
public final class GpuLodSectionChildUpdater
{
	private GpuLodSectionChildUpdater() { }

	public static final int M_HAS_CHILD = 0;
	public static final int M_PARENT_OFFSET_X = 1;
	public static final int M_PARENT_OFFSET_Z = 2;
	public static final int M_HEIGHT = 3;
	public static final int M_MIN_Y = 4;
	public static final int M_WORLD_COMPRESSION = 5;
	public static final int M_OLD_CHILD_BLOCK_COUNT = 6;
	public static final int M_OLD_CHILD_BIOME_COUNT = 7;
	public static final int M_PARENT_BLOCK_COUNT = 8;
	public static final int M_PARENT_BIOME_COUNT = 9;
	public static final int M_NEW_BLOCK_COUNT = 10;
	public static final int M_NEW_BIOME_COUNT = 11;
	public static final int M_OLD_CHILD_BLOCK_REMAP = 12;
	public static final int M_OLD_CHILD_BIOME_REMAP = 13;
	public static final int M_PARENT_BLOCK_REMAP = 14;
	public static final int M_PARENT_BIOME_REMAP = 15;
	public static final int M_NEW_BLOCK_FLAGS = 16;
	public static final int M_OUTPUT_CAPACITY = 17;
	public static final int M_HEADER_WORDS = 18;

	private static final int[] EMPTY = new int[0];
	private static final int DOWN_SAMPLED_BYTE = -1;

	public static final class Result
	{
		public final int[] words;
		public final int[] meta;
		public final boolean dataChanged;
		public final int childDetail;
		public final int childSectionX;
		public final int childSectionZ;
		public final int minY;
		public final int height;

		Result(int[] words, int[] meta, boolean dataChanged, int childDetail,
				int childSectionX, int childSectionZ, int minY, int height)
		{
			this.words = words;
			this.meta = meta;
			this.dataChanged = dataChanged;
			this.childDetail = childDetail;
			this.childSectionX = childSectionX;
			this.childSectionZ = childSectionZ;
			this.minY = minY;
			this.height = height;
		}
	}

	/** childIndex 0..3: bit0 = child X offset, bit1 = child Z offset. */
	public static Result apply(int[] existingChild, int[] parent, int childIndex, int worldCompressionMode)
	{
		if (parent == null || !GpuLodSection.isSection(parent))
		{
			throw new IllegalArgumentException("not a GpuLodSection v1 parent");
		}
		if (childIndex < 0 || childIndex > 3)
		{
			throw new IllegalArgumentException("childIndex must be 0..3");
		}
		int parentDetail = GpuLodSection.detail(parent);
		int childDetail = parentDetail - 1;
		if (childDetail < 0)
		{
			throw new IllegalArgumentException("parent section is already at leaf detail");
		}
		int parentX = GpuLodSection.sectionX(parent);
		int parentZ = GpuLodSection.sectionZ(parent);
		int childX = parentX * 2 + (childIndex & 1);
		int childZ = parentZ * 2 + (childIndex >> 1);
		int offsetX = (childIndex & 1) * 32;
		int offsetZ = (childIndex >> 1) * 32;
		int minY = GpuLodSection.minY(parent);
		int height = GpuLodSection.height(parent);
		if (height <= 0 || height > 0xFFF)
		{
			throw new IllegalArgumentException("unsupported section height " + height);
		}
		if (existingChild != null)
		{
			if (!GpuLodSection.isSection(existingChild)
					|| GpuLodSection.detail(existingChild) != childDetail
					|| GpuLodSection.sectionX(existingChild) != childX
					|| GpuLodSection.sectionZ(existingChild) != childZ
					|| GpuLodSection.minY(existingChild) != minY
					|| GpuLodSection.height(existingChild) != height)
			{
				throw new IllegalArgumentException("existing child section mismatch");
			}
		}

		// union palettes: existing child order first, then append parent keys
		ArrayList<String> blockKeys = new ArrayList<>();
		ArrayList<Integer> blockFlagsList = new ArrayList<>();
		HashMap<String, Integer> blockIndex = new HashMap<>();
		ArrayList<String> biomeKeys = new ArrayList<>();
		HashMap<String, Integer> biomeIndex = new HashMap<>();

		int oldBlockCount = (existingChild == null) ? 0 : GpuLodSection.blockPaletteCount(existingChild);
		int[] oldBlockRemap = new int[oldBlockCount];
		for (int i = 0; i < oldBlockCount; i++)
		{
			oldBlockRemap[i] = internBlock(GpuLodSection.blockKey(existingChild, i),
					GpuLodSection.blockFlagsAt(existingChild, i), blockKeys, blockFlagsList, blockIndex);
		}
		int oldBiomeCount = (existingChild == null) ? 0 : GpuLodSection.biomePaletteCount(existingChild);
		int[] oldBiomeRemap = new int[oldBiomeCount];
		for (int i = 0; i < oldBiomeCount; i++)
		{
			oldBiomeRemap[i] = internBiome(GpuLodSection.biomeKey(existingChild, i), biomeKeys, biomeIndex);
		}
		int parentBlockCount = GpuLodSection.blockPaletteCount(parent);
		int[] parentBlockRemap = new int[parentBlockCount];
		for (int i = 0; i < parentBlockCount; i++)
		{
			parentBlockRemap[i] = internBlock(GpuLodSection.blockKey(parent, i),
					GpuLodSection.blockFlagsAt(parent, i), blockKeys, blockFlagsList, blockIndex);
		}
		int parentBiomeCount = GpuLodSection.biomePaletteCount(parent);
		int[] parentBiomeRemap = new int[parentBiomeCount];
		for (int i = 0; i < parentBiomeCount; i++)
		{
			parentBiomeRemap[i] = internBiome(GpuLodSection.biomeKey(parent, i), biomeKeys, biomeIndex);
		}
		int newBlockCount = blockKeys.size();
		int newBiomeCount = biomeKeys.size();
		if (newBlockCount > 65536 || newBiomeCount > 65536)
		{
			throw new IllegalArgumentException("section palette exceeds 16-bit indices");
		}
		int[] newBlockFlags = new int[newBlockCount];
		for (int i = 0; i < newBlockCount; i++) { newBlockFlags[i] = blockFlagsList.get(i); }

		int[][] childColumns = new int[GpuLodSection.COLUMN_COUNT][];
		if (existingChild == null)
		{
			Arrays.fill(childColumns, EMPTY);
		}
		else
		{
			for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
			{
				int count = GpuLodSection.columnCount(existingChild, c);
				if (count == 0)
				{
					childColumns[c] = EMPTY;
					continue;
				}
				int start = GpuLodSection.columnPointStart(existingChild, c);
				int[] pts = new int[count * 2];
				for (int p = 0; p < count; p++)
				{
					int word0 = existingChild[start + p * 2];
					pts[p * 2] = (oldBlockRemap[word0 & 0xFFFF] & 0xFFFF)
							| ((oldBiomeRemap[(word0 >>> 16) & 0xFFFF] & 0xFFFF) << 16);
					pts[p * 2 + 1] = existingChild[start + p * 2 + 1];
				}
				childColumns[c] = pts;
			}
		}

		int[][] parentColumns = new int[GpuLodSection.COLUMN_COUNT][];
		int[] parentCompressions = new int[GpuLodSection.COLUMN_COUNT];
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int count = GpuLodSection.columnCount(parent, c);
			if (count == 0)
			{
				parentColumns[c] = EMPTY;
			}
			else
			{
				int start = GpuLodSection.columnPointStart(parent, c);
				int[] pts = new int[count * 2];
				for (int p = 0; p < count; p++)
				{
					int word0 = parent[start + p * 2];
					pts[p * 2] = (parentBlockRemap[word0 & 0xFFFF] & 0xFFFF)
							| ((parentBiomeRemap[(word0 >>> 16) & 0xFFFF] & 0xFFFF) << 16);
					pts[p * 2 + 1] = parent[start + p * 2 + 1];
				}
				parentColumns[c] = pts;
			}
			parentCompressions[c] = (GpuLodSection.columnWord1(parent, c) >>> 24) & 0xFF;
		}

		int[][] columns = childColumns;
		int[] genSteps = new int[GpuLodSection.COLUMN_COUNT];
		int[] compressions = new int[GpuLodSection.COLUMN_COUNT];
		boolean dataChanged = false;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int x = c & 63;
			int z = c >>> 6;
			int parentCol = ((x >> 1) + offsetX) + ((z >> 1) + offsetZ) * 64;
			if (isColumnEmpty(existingChild, c))
			{
				columns[c] = parentColumns[parentCol].clone();
				dataChanged = true;
			}
			genSteps[c] = DOWN_SAMPLED_BYTE;
			compressions[c] = parentCompressions[parentCol];
		}

		if (dataChanged && worldCompressionMode != 0)
		{
			GpuLodSectionOcclusion.cullHiddenDatapoints(columns, newBlockFlags);
		}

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
		int propagationFlags = (existingChild == null) ? 0
				: (existingChild[GpuLodSection.H_FLAGS] & GpuLodSection.PROPAGATION_FLAGS);
		words[GpuLodSection.H_MAGIC] = GpuLodSection.MAGIC;
		words[GpuLodSection.H_VERSION] = GpuLodSection.VERSION;
		words[GpuLodSection.H_FLAGS] = propagationFlags | ((totalPoints == 0) ? GpuLodSection.FLAG_EMPTY : 0);
		words[GpuLodSection.H_DETAIL] = childDetail;
		words[GpuLodSection.H_SECTION_X] = childX;
		words[GpuLodSection.H_SECTION_Z] = childZ;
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

		int metaSize = M_HEADER_WORDS + oldBlockRemap.length + oldBiomeRemap.length
				+ parentBlockRemap.length + parentBiomeRemap.length + newBlockCount;
		int[] meta = new int[metaSize];
		meta[M_HAS_CHILD] = (existingChild == null) ? 0 : 1;
		meta[M_PARENT_OFFSET_X] = offsetX;
		meta[M_PARENT_OFFSET_Z] = offsetZ;
		meta[M_HEIGHT] = height;
		meta[M_MIN_Y] = minY;
		meta[M_WORLD_COMPRESSION] = worldCompressionMode;
		meta[M_OLD_CHILD_BLOCK_COUNT] = oldBlockRemap.length;
		meta[M_OLD_CHILD_BIOME_COUNT] = oldBiomeRemap.length;
		meta[M_PARENT_BLOCK_COUNT] = parentBlockRemap.length;
		meta[M_PARENT_BIOME_COUNT] = parentBiomeRemap.length;
		meta[M_NEW_BLOCK_COUNT] = newBlockCount;
		meta[M_NEW_BIOME_COUNT] = newBiomeCount;
		int cursor = M_HEADER_WORDS;
		meta[M_OLD_CHILD_BLOCK_REMAP] = cursor;
		System.arraycopy(oldBlockRemap, 0, meta, cursor, oldBlockRemap.length);
		cursor += oldBlockRemap.length;
		meta[M_OLD_CHILD_BIOME_REMAP] = cursor;
		System.arraycopy(oldBiomeRemap, 0, meta, cursor, oldBiomeRemap.length);
		cursor += oldBiomeRemap.length;
		meta[M_PARENT_BLOCK_REMAP] = cursor;
		System.arraycopy(parentBlockRemap, 0, meta, cursor, parentBlockRemap.length);
		cursor += parentBlockRemap.length;
		meta[M_PARENT_BIOME_REMAP] = cursor;
		System.arraycopy(parentBiomeRemap, 0, meta, cursor, parentBiomeRemap.length);
		cursor += parentBiomeRemap.length;
		meta[M_NEW_BLOCK_FLAGS] = cursor;
		System.arraycopy(blockFlagsOut, 0, meta, cursor, blockFlagsOut.length);
		meta[M_OUTPUT_CAPACITY] = totalWords;
		return new Result(words, meta, dataChanged, childDetail, childX, childZ, minY, height);
	}

	private static boolean isColumnEmpty(int[] section, int column)
	{
		if (section == null)
		{
			return true;
		}
		int count = GpuLodSection.columnCount(section, column);
		if (count == 0)
		{
			return true;
		}
		int start = GpuLodSection.columnPointStart(section, column);
		for (int p = 0; p < count; p++)
		{
			if (section[start + p * 2] != 0 || section[start + p * 2 + 1] != 0)
			{
				return false;
			}
		}
		return true;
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
