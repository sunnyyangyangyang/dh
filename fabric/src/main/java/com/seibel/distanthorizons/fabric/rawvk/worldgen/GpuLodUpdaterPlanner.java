package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * GPU job planners for parent/child GLS1 updates: build the palette union/remaps,
 * seeded output header/palettes/strings, meta buffer and an exact upper-bound output
 * capacity without doing the CPU reference column merge. Mirrors the palette order and
 * meta layout of GpuLodSectionParentUpdater / GpuLodSectionChildUpdater.
 */
public final class GpuLodUpdaterPlanner
{
	private GpuLodUpdaterPlanner() { }

	public static final class Plan
	{
		public final int[] seedWords;
		public final int[] meta;
		public final int capacity;
		public final int[] existingWords;
		public final int[] sourceWords;
		public final int detail;
		public final int sectionX;
		public final int sectionZ;
		public final int minY;
		public final int height;
		/** Parent update: child offset inside the parent (0 or 32). */
		public final int offsetX;
		public final int offsetZ;
		/** Child update: child index 0..3 and parent offset (0 or 32). */
		public final int childIndex;
		public final int parentOffsetX;
		public final int parentOffsetZ;
		public final boolean anyEmptyChild;

		Plan(int[] seedWords, int[] meta, int[] existingWords, int[] sourceWords,
				int detail, int sectionX, int sectionZ, int minY, int height,
				int offsetX, int offsetZ, int childIndex, int parentOffsetX, int parentOffsetZ,
				boolean anyEmptyChild)
		{
			this.seedWords = seedWords;
			this.meta = meta;
			this.capacity = seedWords.length;
			this.existingWords = existingWords;
			this.sourceWords = sourceWords;
			this.detail = detail;
			this.sectionX = sectionX;
			this.sectionZ = sectionZ;
			this.minY = minY;
			this.height = height;
			this.offsetX = offsetX;
			this.offsetZ = offsetZ;
			this.childIndex = childIndex;
			this.parentOffsetX = parentOffsetX;
			this.parentOffsetZ = parentOffsetZ;
			this.anyEmptyChild = anyEmptyChild;
		}
	}

	private static final class Palettes
	{
		final String[] blockKeys;
		final int[] blockFlags;
		final String[] biomeKeys;
		final int[] firstBlockRemap;
		final int[] firstBiomeRemap;
		final int[] secondBlockRemap;
		final int[] secondBiomeRemap;

		Palettes(String[] blockKeys, int[] blockFlags, String[] biomeKeys,
				int[] firstBlockRemap, int[] firstBiomeRemap,
				int[] secondBlockRemap, int[] secondBiomeRemap)
		{
			this.blockKeys = blockKeys;
			this.blockFlags = blockFlags;
			this.biomeKeys = biomeKeys;
			this.firstBlockRemap = firstBlockRemap;
			this.firstBiomeRemap = firstBiomeRemap;
			this.secondBlockRemap = secondBlockRemap;
			this.secondBiomeRemap = secondBiomeRemap;
		}
	}

	private static Palettes unionPalettes(int[] first, int[] second)
	{
		ArrayList<String> blockKeys = new ArrayList<>();
		ArrayList<Integer> flagsList = new ArrayList<>();
		HashMap<String, Integer> blockIndex = new HashMap<>();
		ArrayList<String> biomeKeys = new ArrayList<>();
		HashMap<String, Integer> biomeIndex = new HashMap<>();
		int firstBlockCount = first == null ? 0 : GpuLodSection.blockPaletteCount(first);
		int[] firstBlockRemap = new int[firstBlockCount];
		for (int i = 0; i < firstBlockCount; i++)
		{
			firstBlockRemap[i] = internBlock(GpuLodSection.blockKey(first, i),
					GpuLodSection.blockFlagsAt(first, i), blockKeys, flagsList, blockIndex);
		}
		int firstBiomeCount = first == null ? 0 : GpuLodSection.biomePaletteCount(first);
		int[] firstBiomeRemap = new int[firstBiomeCount];
		for (int i = 0; i < firstBiomeCount; i++)
		{
			firstBiomeRemap[i] = internBiome(GpuLodSection.biomeKey(first, i), biomeKeys, biomeIndex);
		}
		int secondBlockCount = GpuLodSection.blockPaletteCount(second);
		int[] secondBlockRemap = new int[secondBlockCount];
		for (int i = 0; i < secondBlockCount; i++)
		{
			secondBlockRemap[i] = internBlock(GpuLodSection.blockKey(second, i),
					GpuLodSection.blockFlagsAt(second, i), blockKeys, flagsList, blockIndex);
		}
		int secondBiomeCount = GpuLodSection.biomePaletteCount(second);
		int[] secondBiomeRemap = new int[secondBiomeCount];
		for (int i = 0; i < secondBiomeCount; i++)
		{
			secondBiomeRemap[i] = internBiome(GpuLodSection.biomeKey(second, i), biomeKeys, biomeIndex);
		}
		if (blockKeys.size() > 65536 || biomeKeys.size() > 65536)
		{
			throw new IllegalArgumentException("section palette exceeds 16-bit indices");
		}
		int[] blockFlags = new int[flagsList.size()];
		for (int i = 0; i < blockFlags.length; i++) { blockFlags[i] = flagsList.get(i); }
		return new Palettes(blockKeys.toArray(new String[0]), blockFlags, biomeKeys.toArray(new String[0]),
				firstBlockRemap, firstBiomeRemap, secondBlockRemap, secondBiomeRemap);
	}

	private static int layoutSeed(int[] words, int[] blockFlags, String[] blockKeys, String[] biomeKeys,
			int detail, int sectionX, int sectionZ, int minY, int height, int flags)
	{
		int pos = GpuLodSection.HEADER_WORDS;
		int blockFlagsOffset = pos;
		pos += blockKeys.length;
		int blockStringsOffset = pos;
		pos += RawChunkPayloadWriter.stringWords(blockKeys);
		int biomeStringsOffset = pos;
		pos += RawChunkPayloadWriter.stringWords(biomeKeys);
		int columnTableOffset = pos;
		pos += GpuLodSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		int pointsOffset = pos;
		words[GpuLodSection.H_MAGIC] = GpuLodSection.MAGIC;
		words[GpuLodSection.H_VERSION] = GpuLodSection.VERSION;
		words[GpuLodSection.H_FLAGS] = flags;
		words[GpuLodSection.H_DETAIL] = detail;
		words[GpuLodSection.H_SECTION_X] = sectionX;
		words[GpuLodSection.H_SECTION_Z] = sectionZ;
		words[GpuLodSection.H_MIN_Y] = minY;
		words[GpuLodSection.H_HEIGHT] = height;
		words[GpuLodSection.H_COLUMN_COUNT] = GpuLodSection.COLUMN_COUNT;
		words[GpuLodSection.H_POINT_COUNT] = 0;
		words[GpuLodSection.H_BLOCK_PALETTE_COUNT] = blockKeys.length;
		words[GpuLodSection.H_BIOME_PALETTE_COUNT] = biomeKeys.length;
		words[GpuLodSection.H_BLOCK_FLAGS_OFFSET] = blockFlagsOffset;
		words[GpuLodSection.H_BLOCK_STRINGS_OFFSET] = blockStringsOffset;
		words[GpuLodSection.H_BIOME_STRINGS_OFFSET] = biomeStringsOffset;
		words[GpuLodSection.H_COLUMN_TABLE_OFFSET] = columnTableOffset;
		words[GpuLodSection.H_POINTS_OFFSET] = pointsOffset;
		words[GpuLodSection.H_TOTAL_WORDS] = 0;
		words[GpuLodSection.H_GEN_STEP] = 0;
		words[GpuLodSection.H_COMPRESSION_MODE] = 0;
		System.arraycopy(blockFlags, 0, words, blockFlagsOffset, blockFlags.length);
		RawChunkPayloadWriter.writeStrings(words, blockStringsOffset, blockKeys);
		RawChunkPayloadWriter.writeStrings(words, biomeStringsOffset, biomeKeys);
		return pointsOffset;
	}

	public static Plan planParent(int[] existingParent, int[] child, int worldCompressionMode)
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
		Palettes pal = unionPalettes(existingParent, child);
		int propagationFlags = existingParent == null ? 0
				: (existingParent[GpuLodSection.H_FLAGS] & GpuLodSection.PROPAGATION_FLAGS);
		long maxPoints = 0L;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int x = c & 63;
			int z = c >>> 6;
			boolean inQuadrant = x >= offX && x < offX + 32 && z >= offZ && z < offZ + 32;
			if (!inQuadrant)
			{
				if (existingParent != null) { maxPoints += GpuLodSection.columnCount(existingParent, c); }
				continue;
			}
			int cx = (x - offX) * 2;
			int cz = (z - offZ) * 2;
			int c0 = cx + cz * 64;
			int c1 = cx + (cz + 1) * 64;
			int c2 = (cx + 1) + cz * 64;
			int c3 = (cx + 1) + (cz + 1) * 64;
			int w1a = GpuLodSection.columnWord1(child, c0);
			int w1b = GpuLodSection.columnWord1(child, c1);
			int w1c = GpuLodSection.columnWord1(child, c2);
			int w1d = GpuLodSection.columnWord1(child, c3);
			int minGen = Math.min(Math.min(signedByte(w1a >>> 16), signedByte(w1b >>> 16)),
					Math.min(signedByte(w1c >>> 16), signedByte(w1d >>> 16)));
			int oldGen = existingParent == null ? 0 : signedByte(GpuLodSection.columnWord1(existingParent, c) >>> 16);
			if (minGen == -1 && oldGen > 0)
			{
				if (existingParent != null) { maxPoints += GpuLodSection.columnCount(existingParent, c); }
			}
			else
			{
				// Merging four child columns at different surfaces can split runs (air/block alternation),
				// so the merged count can exceed the sum of child counts (up to 2*sum+1), bounded by section height.
				long childSum = (long) GpuLodSection.columnCount(child, c0) + GpuLodSection.columnCount(child, c1)
						+ GpuLodSection.columnCount(child, c2) + GpuLodSection.columnCount(child, c3);
				maxPoints += Math.min((long) height + 2L, 2L * childSum + 1L);
			}
		}
		int tempSeedProbe = GpuLodSection.HEADER_WORDS + pal.blockKeys.length + pal.biomeKeys.length
				+ GpuLodSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		int seedOverhead = GpuLodSection.HEADER_WORDS
				+ pal.blockKeys.length
				+ RawChunkPayloadWriter.stringWords(pal.blockKeys)
				+ RawChunkPayloadWriter.stringWords(pal.biomeKeys)
				+ GpuLodSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		long capacityLong = (long) seedOverhead + maxPoints * 2L;
		if (capacityLong > Integer.MAX_VALUE - 16L)
		{
			throw new IllegalArgumentException("parent section capacity too large: " + capacityLong);
		}
		int capacity = (int) capacityLong;
		int[] seedWords = new int[capacity];
		layoutSeed(seedWords, pal.blockFlags, pal.blockKeys, pal.biomeKeys,
				parentDetail, parentX, parentZ, minY, height, propagationFlags);
		int metaSize = GpuLodSectionParentUpdater.M_HEADER_WORDS
				+ pal.firstBlockRemap.length + pal.firstBiomeRemap.length
				+ pal.secondBlockRemap.length + pal.secondBiomeRemap.length + pal.blockFlags.length;
		int[] meta = new int[metaSize];
		meta[GpuLodSectionParentUpdater.M_HAS_PARENT] = (existingParent == null) ? 0 : 1;
		meta[GpuLodSectionParentUpdater.M_CHILD_OFFSET_X] = offX;
		meta[GpuLodSectionParentUpdater.M_CHILD_OFFSET_Z] = offZ;
		meta[GpuLodSectionParentUpdater.M_HEIGHT] = height;
		meta[GpuLodSectionParentUpdater.M_MIN_Y] = minY;
		meta[GpuLodSectionParentUpdater.M_WORLD_COMPRESSION] = worldCompressionMode;
		meta[GpuLodSectionParentUpdater.M_OLD_BLOCK_COUNT] = pal.firstBlockRemap.length;
		meta[GpuLodSectionParentUpdater.M_OLD_BIOME_COUNT] = pal.firstBiomeRemap.length;
		meta[GpuLodSectionParentUpdater.M_CHILD_BLOCK_COUNT] = pal.secondBlockRemap.length;
		meta[GpuLodSectionParentUpdater.M_CHILD_BIOME_COUNT] = pal.secondBiomeRemap.length;
		meta[GpuLodSectionParentUpdater.M_NEW_BLOCK_COUNT] = pal.blockKeys.length;
		meta[GpuLodSectionParentUpdater.M_NEW_BIOME_COUNT] = pal.biomeKeys.length;
		int cursor = GpuLodSectionParentUpdater.M_HEADER_WORDS;
		meta[GpuLodSectionParentUpdater.M_OLD_BLOCK_REMAP] = cursor;
		System.arraycopy(pal.firstBlockRemap, 0, meta, cursor, pal.firstBlockRemap.length);
		cursor += pal.firstBlockRemap.length;
		meta[GpuLodSectionParentUpdater.M_OLD_BIOME_REMAP] = cursor;
		System.arraycopy(pal.firstBiomeRemap, 0, meta, cursor, pal.firstBiomeRemap.length);
		cursor += pal.firstBiomeRemap.length;
		meta[GpuLodSectionParentUpdater.M_CHILD_BLOCK_REMAP] = cursor;
		System.arraycopy(pal.secondBlockRemap, 0, meta, cursor, pal.secondBlockRemap.length);
		cursor += pal.secondBlockRemap.length;
		meta[GpuLodSectionParentUpdater.M_CHILD_BIOME_REMAP] = cursor;
		System.arraycopy(pal.secondBiomeRemap, 0, meta, cursor, pal.secondBiomeRemap.length);
		cursor += pal.secondBiomeRemap.length;
		meta[GpuLodSectionParentUpdater.M_NEW_BLOCK_FLAGS] = cursor;
		System.arraycopy(pal.blockFlags, 0, meta, cursor, pal.blockFlags.length);
		meta[GpuLodSectionParentUpdater.M_OUTPUT_CAPACITY] = capacity;
		return new Plan(seedWords, meta, existingParent, child, parentDetail, parentX, parentZ,
				minY, height, offX, offZ, 0, 0, 0, false);
	}

	public static Plan planChild(int[] existingChild, int[] parent, int childIndex, int worldCompressionMode)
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
		Palettes pal = unionPalettes(existingChild, parent);
		long maxPoints = 0L;
		boolean anyEmpty = false;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			if (isColumnEmpty(existingChild, c))
			{
				anyEmpty = true;
				int x = c & 63;
				int z = c >>> 6;
				int parentCol = ((x >> 1) + offsetX) + ((z >> 1) + offsetZ) * 64;
				maxPoints += GpuLodSection.columnCount(parent, parentCol);
			}
			else
			{
				maxPoints += GpuLodSection.columnCount(existingChild, c);
			}
		}
		int seedOverhead = GpuLodSection.HEADER_WORDS
				+ pal.blockKeys.length
				+ RawChunkPayloadWriter.stringWords(pal.blockKeys)
				+ RawChunkPayloadWriter.stringWords(pal.biomeKeys)
				+ GpuLodSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		long capacityLong = (long) seedOverhead + maxPoints * 2L;
		if (capacityLong > Integer.MAX_VALUE - 16L)
		{
			throw new IllegalArgumentException("child section capacity too large: " + capacityLong);
		}
		int capacity = (int) capacityLong;
		int propagationFlags = existingChild == null ? 0
				: (existingChild[GpuLodSection.H_FLAGS] & GpuLodSection.PROPAGATION_FLAGS);
		int[] seedWords = new int[capacity];
		layoutSeed(seedWords, pal.blockFlags, pal.blockKeys, pal.biomeKeys,
				childDetail, childX, childZ, minY, height, propagationFlags);
		int metaSize = GpuLodSectionChildUpdater.M_HEADER_WORDS
				+ pal.firstBlockRemap.length + pal.firstBiomeRemap.length
				+ pal.secondBlockRemap.length + pal.secondBiomeRemap.length + pal.blockFlags.length;
		int[] meta = new int[metaSize];
		meta[GpuLodSectionChildUpdater.M_HAS_CHILD] = (existingChild == null) ? 0 : 1;
		meta[GpuLodSectionChildUpdater.M_PARENT_OFFSET_X] = offsetX;
		meta[GpuLodSectionChildUpdater.M_PARENT_OFFSET_Z] = offsetZ;
		meta[GpuLodSectionChildUpdater.M_HEIGHT] = height;
		meta[GpuLodSectionChildUpdater.M_MIN_Y] = minY;
		meta[GpuLodSectionChildUpdater.M_WORLD_COMPRESSION] = worldCompressionMode;
		meta[GpuLodSectionChildUpdater.M_OLD_CHILD_BLOCK_COUNT] = pal.firstBlockRemap.length;
		meta[GpuLodSectionChildUpdater.M_OLD_CHILD_BIOME_COUNT] = pal.firstBiomeRemap.length;
		meta[GpuLodSectionChildUpdater.M_PARENT_BLOCK_COUNT] = pal.secondBlockRemap.length;
		meta[GpuLodSectionChildUpdater.M_PARENT_BIOME_COUNT] = pal.secondBiomeRemap.length;
		meta[GpuLodSectionChildUpdater.M_NEW_BLOCK_COUNT] = pal.blockKeys.length;
		meta[GpuLodSectionChildUpdater.M_NEW_BIOME_COUNT] = pal.biomeKeys.length;
		int cursor = GpuLodSectionChildUpdater.M_HEADER_WORDS;
		meta[GpuLodSectionChildUpdater.M_OLD_CHILD_BLOCK_REMAP] = cursor;
		System.arraycopy(pal.firstBlockRemap, 0, meta, cursor, pal.firstBlockRemap.length);
		cursor += pal.firstBlockRemap.length;
		meta[GpuLodSectionChildUpdater.M_OLD_CHILD_BIOME_REMAP] = cursor;
		System.arraycopy(pal.firstBiomeRemap, 0, meta, cursor, pal.firstBiomeRemap.length);
		cursor += pal.firstBiomeRemap.length;
		meta[GpuLodSectionChildUpdater.M_PARENT_BLOCK_REMAP] = cursor;
		System.arraycopy(pal.secondBlockRemap, 0, meta, cursor, pal.secondBlockRemap.length);
		cursor += pal.secondBlockRemap.length;
		meta[GpuLodSectionChildUpdater.M_PARENT_BIOME_REMAP] = cursor;
		System.arraycopy(pal.secondBiomeRemap, 0, meta, cursor, pal.secondBiomeRemap.length);
		cursor += pal.secondBiomeRemap.length;
		meta[GpuLodSectionChildUpdater.M_NEW_BLOCK_FLAGS] = cursor;
		System.arraycopy(pal.blockFlags, 0, meta, cursor, pal.blockFlags.length);
		meta[GpuLodSectionChildUpdater.M_OUTPUT_CAPACITY] = capacity;
		return new Plan(seedWords, meta, existingChild, parent, childDetail, childX, childZ,
				minY, height, 0, 0, childIndex, offsetX, offsetZ, anyEmpty);
	}

	/** Mirrors the parent updater's dataChanged check for the updated quadrant. */
	public static boolean parentDataChanged(int[] oldParent, int[] newParent, int offX, int offZ)
	{
		for (int x = offX; x < offX + 32; x++)
		{
			for (int z = offZ; z < offZ + 32; z++)
			{
				int c = x + z * 64;
				int oldCount = oldParent == null ? 0 : GpuLodSection.columnCount(oldParent, c);
				int newCount = GpuLodSection.columnCount(newParent, c);
				if (oldCount != newCount)
				{
					return true;
				}
				int oldStart = oldCount == 0 ? 0 : GpuLodSection.columnPointStart(oldParent, c);
				int newStart = newCount == 0 ? 0 : GpuLodSection.columnPointStart(newParent, c);
				for (int p = 0; p < oldCount; p++)
				{
					if (oldParent[oldStart + p * 2] != newParent[newStart + p * 2]
							|| oldParent[oldStart + p * 2 + 1] != newParent[newStart + p * 2 + 1])
					{
						return true;
					}
				}
			}
		}
		return false;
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

	private static int signedByte(int value)
	{
		value &= 0xFF;
		return (value >= 128) ? value - 256 : value;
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
