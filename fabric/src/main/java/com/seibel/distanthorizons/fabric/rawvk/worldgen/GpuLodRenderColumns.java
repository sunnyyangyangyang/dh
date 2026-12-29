package com.seibel.distanthorizons.fabric.rawvk.worldgen;

/** GRS1: 66x66 padded render-column grid produced by the GPU render transform. */
public final class GpuLodRenderColumns
{
	private GpuLodRenderColumns() { }

	public static final int MAGIC = 0x31535247; // ASCII "GRS1"
	public static final int VERSION = 1;
	public static final int HEADER_WORDS = 32;
	public static final int WIDTH = GpuLodPaddedSection.WIDTH;
	public static final int COLUMN_COUNT = WIDTH * WIDTH;
	public static final int COLUMN_TABLE_WORDS = 4;
	public static final int POINT_WORDS = 4;

	public static final int H_MAGIC = 0;
	public static final int H_VERSION = 1;
	public static final int H_FLAGS = 2;
	public static final int H_DETAIL = 3;
	public static final int H_SECTION_X = 4;
	public static final int H_SECTION_Z = 5;
	public static final int H_MIN_Y = 6;
	public static final int H_HEIGHT = 7;
	public static final int H_WIDTH = 8;
	public static final int H_COLUMN_COUNT = 9;
	public static final int H_VERTICAL_SLICES = 10;
	public static final int H_TOTAL_WORDS = 11;
	public static final int H_COLUMN_TABLE_OFFSET = 12;
	public static final int H_POINTS_OFFSET = 13;

	public static final int FLAG_EMPTY = 1;
	public static final int FLAG_HAS_SET_IDS = 2;
	public static final int FLAG_USES_TEXTURES = 4;
	public static final int FLAG_ERROR = 8;
	public static final int FLAG_MODELS_DRAWN = 16;

	public static final int COLUMN_FLAG_PRESENT = 1;
	public static final int COLUMN_FLAG_MODELS = 2;

	public static int wordsFor(int verticalSlices)
	{
		return HEADER_WORDS + COLUMN_COUNT * COLUMN_TABLE_WORDS + COLUMN_COUNT * verticalSlices * POINT_WORDS;
	}

	public static boolean isRenderColumns(int[] words)
	{
		return words != null && words.length >= HEADER_WORDS
				&& words[H_MAGIC] == MAGIC && words[H_VERSION] == VERSION;
	}

	public static int flags(int[] words) { return words[H_FLAGS]; }
	public static int detail(int[] words) { return words[H_DETAIL]; }
	public static int sectionX(int[] words) { return words[H_SECTION_X]; }
	public static int sectionZ(int[] words) { return words[H_SECTION_Z]; }
	public static int minY(int[] words) { return words[H_MIN_Y]; }
	public static int height(int[] words) { return words[H_HEIGHT]; }
	public static int verticalSlices(int[] words) { return words[H_VERTICAL_SLICES]; }
	public static int columnTableOffset(int[] words) { return words[H_COLUMN_TABLE_OFFSET]; }
	public static int pointsOffset(int[] words) { return words[H_POINTS_OFFSET]; }

	public static int columnIndex(int gx, int gz) { return gx + gz * WIDTH; }
	public static int columnBase(int[] words, int gx, int gz) { return columnTableOffset(words) + columnIndex(gx, gz) * COLUMN_TABLE_WORDS; }
	public static boolean columnPresent(int[] words, int gx, int gz) { return (words[columnBase(words, gx, gz) + 2] & COLUMN_FLAG_PRESENT) != 0; }
	public static boolean columnModels(int[] words, int gx, int gz) { return (words[columnBase(words, gx, gz) + 2] & COLUMN_FLAG_MODELS) != 0; }
	public static long columnVoid(int[] words, int gx, int gz)
	{
		int base = columnBase(words, gx, gz);
		return (words[base] & 0xFFFFFFFFL) | ((long) words[base + 1] << 32);
	}
	public static int pointBase(int[] words, int gx, int gz, int slice)
	{
		return pointsOffset(words) + (columnIndex(gx, gz) * verticalSlices(words) + slice) * POINT_WORDS;
	}
	public static long pointData(int[] words, int gx, int gz, int slice)
	{
		int base = pointBase(words, gx, gz, slice);
		return (words[base] & 0xFFFFFFFFL) | ((long) words[base + 1] << 32);
	}
	public static int pointBlockId(int[] words, int gx, int gz, int slice) { return words[pointBase(words, gx, gz, slice) + 2]; }
	public static int pointSetId(int[] words, int gx, int gz, int slice) { return words[pointBase(words, gx, gz, slice) + 3] & 0xFFFF; }
	public static int pointFluidAmount(int[] words, int gx, int gz, int slice) { return (words[pointBase(words, gx, gz, slice) + 3] >>> 16) & 0xF; }
	public static boolean pointWaterlogged(int[] words, int gx, int gz, int slice) { return (words[pointBase(words, gx, gz, slice) + 3] & (1 << 20)) != 0; }
}
