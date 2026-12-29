package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import java.nio.charset.StandardCharsets;

/** GLS1: one 64x64 detail-0 LOD section with section-local palettes and a compact point pool. */
public final class GpuLodSection
{
	private GpuLodSection() { }

	public static final int MAGIC = 0x31534C47; // ASCII "GLS1"
	public static final int VERSION = 1;
	public static final int HEADER_WORDS = 32;

	public static final int H_MAGIC = 0;
	public static final int H_VERSION = 1;
	public static final int H_FLAGS = 2;
	public static final int H_DETAIL = 3;
	public static final int H_SECTION_X = 4;
	public static final int H_SECTION_Z = 5;
	public static final int H_MIN_Y = 6;
	public static final int H_HEIGHT = 7;
	public static final int H_COLUMN_COUNT = 8;
	public static final int H_POINT_COUNT = 9;
	public static final int H_BLOCK_PALETTE_COUNT = 10;
	public static final int H_BIOME_PALETTE_COUNT = 11;
	public static final int H_BLOCK_FLAGS_OFFSET = 12;
	public static final int H_BLOCK_STRINGS_OFFSET = 13;
	public static final int H_BIOME_STRINGS_OFFSET = 14;
	public static final int H_COLUMN_TABLE_OFFSET = 15;
	public static final int H_POINTS_OFFSET = 16;
	public static final int H_TOTAL_WORDS = 17;
	public static final int H_GEN_STEP = 18;
	public static final int H_COMPRESSION_MODE = 19;

	public static final int SECTION_WIDTH = 64;
	public static final int COLUMN_COUNT = SECTION_WIDTH * SECTION_WIDTH;
	public static final int COLUMN_WORDS = 2;
	public static final int POINT_WORDS = 2;
	public static final int FLAG_EMPTY = 1;
	public static final int FLAG_APPLY_TO_PARENT = 2;
	public static final int FLAG_APPLY_TO_CHILDREN = 4;
	public static final int FLAG_REGENERATE_LEAF = 8;
	public static final int PROPAGATION_FLAGS = FLAG_APPLY_TO_PARENT | FLAG_APPLY_TO_CHILDREN | FLAG_REGENERATE_LEAF;

	public static boolean isSection(int[] words)
	{
		return words != null && words.length >= HEADER_WORDS
				&& words[H_MAGIC] == MAGIC && words[H_VERSION] == VERSION;
	}

	public static int header(int[] words, int index) { return words[index]; }
	public static int detail(int[] words) { return words[H_DETAIL]; }
	public static int sectionX(int[] words) { return words[H_SECTION_X]; }
	public static int sectionZ(int[] words) { return words[H_SECTION_Z]; }
	public static int minY(int[] words) { return words[H_MIN_Y]; }
	public static int height(int[] words) { return words[H_HEIGHT]; }
	public static int pointCount(int[] words) { return words[H_POINT_COUNT]; }
	public static int totalWords(int[] words) { return words[H_TOTAL_WORDS]; }
	public static int blockPaletteCount(int[] words) { return words[H_BLOCK_PALETTE_COUNT]; }
	public static int biomePaletteCount(int[] words) { return words[H_BIOME_PALETTE_COUNT]; }
	public static int columnCountHeader(int[] words) { return words[H_COLUMN_COUNT]; }
	public static int columnTableOffset(int[] words) { return words[H_COLUMN_TABLE_OFFSET]; }
	public static int pointsOffset(int[] words) { return words[H_POINTS_OFFSET]; }
	public static int genStep(int[] words) { return words[H_GEN_STEP]; }
	public static int compressionMode(int[] words) { return words[H_COMPRESSION_MODE]; }
	public static boolean hasFlag(int[] words, int flag) { return (words[H_FLAGS] & flag) != 0; }
	public static void setFlag(int[] words, int flag, boolean enabled)
	{
		if (enabled) { words[H_FLAGS] |= flag; }
		else { words[H_FLAGS] &= ~flag; }
	}

	public static int blockFlagsAt(int[] words, int index)
	{
		return words[words[H_BLOCK_FLAGS_OFFSET] + index];
	}
	public static String blockKey(int[] words, int index)
	{
		return readString(words, words[H_BLOCK_STRINGS_OFFSET], index);
	}
	public static String biomeKey(int[] words, int index)
	{
		return readString(words, words[H_BIOME_STRINGS_OFFSET], index);
	}
	private static String readString(int[] words, int base, int index)
	{
		int pos = base;
		for (int i = 0; i < index; i++)
		{
			int length = words[pos];
			pos += 1 + ((length + 3) >>> 2);
		}
		int length = words[pos++];
		byte[] bytes = new byte[length];
		for (int i = 0; i < length; i += 4)
		{
			int word = words[pos++];
			for (int j = 0; j < 4 && i + j < length; j++)
			{
				bytes[i + j] = (byte) (word >>> (j * 8));
			}
		}
		return new String(bytes, StandardCharsets.UTF_8);
	}

	public static int columnPointStart(int[] words, int column)
	{
		return words[words[H_COLUMN_TABLE_OFFSET] + column * COLUMN_WORDS];
	}
	public static int columnCount(int[] words, int column)
	{
		return words[words[H_COLUMN_TABLE_OFFSET] + column * COLUMN_WORDS + 1] & 0xFFFF;
	}
	public static int columnWord1(int[] words, int column)
	{
		return words[words[H_COLUMN_TABLE_OFFSET] + column * COLUMN_WORDS + 1];
	}
}
