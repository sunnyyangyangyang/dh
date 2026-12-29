package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import java.nio.charset.StandardCharsets;

/**
 * RawChunkPayload v1: CPU-extracted raw chunk data consumed by the GPU finest-LOD builder.
 * Pure data over an int[] word array (see RawChunkPayloadWriter for the producer side).
 */
public final class RawChunkPayload
{
	private RawChunkPayload() { }

	public static final int MAGIC = 0x31504352; // ASCII "RCP1"
	public static final int VERSION = 1;
	public static final int HEADER_WORDS = 32;

	public static final int H_MAGIC = 0;
	public static final int H_VERSION = 1;
	public static final int H_FLAGS = 2;
	public static final int H_CHUNK_X = 3;
	public static final int H_CHUNK_Z = 4;
	public static final int H_MIN_Y = 5;
	public static final int H_HEIGHT = 6;
	public static final int H_SECTION_COUNT = 7;
	public static final int H_BLOCK_PALETTE_COUNT = 8;
	public static final int H_BIOME_PALETTE_COUNT = 9;
	public static final int H_BLOCK_BITS = 10;
	public static final int H_BIOME_BITS = 11;
	public static final int H_BLOCK_FLAGS_OFFSET = 12;
	public static final int H_BLOCK_STRINGS_OFFSET = 13;
	public static final int H_BIOME_STRINGS_OFFSET = 14;
	public static final int H_SECTION_TABLE_OFFSET = 15;
	public static final int H_TOP_HEIGHTS_OFFSET = 16;
	public static final int H_TOP_BIOMES_OFFSET = 17;
	public static final int H_TOTAL_WORDS = 18;
	public static final int H_CONTENT_HASH = 19;

	public static final int TOP_HEIGHTS_OFFSET = 32;
	public static final int TOP_HEIGHT_WORDS = 128; // 256 u16
	public static final int TOP_BIOMES_OFFSET = 160;
	public static final int TOP_BIOME_WORDS = 128; // 256 u16
	public static final int SECTION_TABLE_WORDS = 4;

	public static final int SECTION_BLOCK_OFFSET = 0;
	public static final int SECTION_BIOME_OFFSET = 1;
	public static final int SECTION_BLOCK_LIGHT_OFFSET = 2;
	public static final int SECTION_SKY_LIGHT_OFFSET = 3;

	public static final int ABSENT = 0xFFFFFFFF;
	public static final int LIGHT_WORDS_PER_SECTION = 512;

	public static final int BLOCK_FLAG_AIR = 1;
	public static final int BLOCK_FLAG_SOLID = 2;
	public static final int BLOCK_FLAG_LIQUID = 4;
	public static final int BLOCK_FLAG_FULL_BLOCK = 0x20;
	public static final int BLOCK_OPACITY_SHIFT = 8;
	public static final int BLOCK_OPACITY_MASK = 0x1F; // opacity is 0..16 (LodUtil.BLOCK_FULLY_OPAQUE = 16)

	public static boolean isPayload(int[] words)
	{
		return words != null && words.length >= HEADER_WORDS
				&& words[H_MAGIC] == MAGIC && words[H_VERSION] == VERSION;
	}

	public static int chunkX(int[] words) { return words[H_CHUNK_X]; }
	public static int chunkZ(int[] words) { return words[H_CHUNK_Z]; }
	public static int minY(int[] words) { return words[H_MIN_Y]; }
	public static int height(int[] words) { return words[H_HEIGHT]; }
	public static int sectionCount(int[] words) { return words[H_SECTION_COUNT]; }
	public static int blockPaletteCount(int[] words) { return words[H_BLOCK_PALETTE_COUNT]; }
	public static int biomePaletteCount(int[] words) { return words[H_BIOME_PALETTE_COUNT]; }
	public static int blockBits(int[] words) { return words[H_BLOCK_BITS]; }
	public static int biomeBits(int[] words) { return words[H_BIOME_BITS]; }
	public static int contentHash(int[] words) { return words[H_CONTENT_HASH]; }

	public static int blockFlagsAt(int[] words, int blockIndex)
	{
		return words[words[H_BLOCK_FLAGS_OFFSET] + blockIndex];
	}
	public static boolean isAir(int[] words, int blockIndex)
	{
		return (blockFlagsAt(words, blockIndex) & BLOCK_FLAG_AIR) != 0;
	}
	public static boolean isSolid(int[] words, int blockIndex)
	{
		return (blockFlagsAt(words, blockIndex) & BLOCK_FLAG_SOLID) != 0;
	}
	public static boolean isLiquid(int[] words, int blockIndex)
	{
		return (blockFlagsAt(words, blockIndex) & BLOCK_FLAG_LIQUID) != 0;
	}
	public static boolean isFullBlock(int[] words, int blockIndex)
	{
		return (blockFlagsAt(words, blockIndex) & BLOCK_FLAG_FULL_BLOCK) != 0;
	}
	public static int opacity(int[] words, int blockIndex)
	{
		return (blockFlagsAt(words, blockIndex) >>> BLOCK_OPACITY_SHIFT) & BLOCK_OPACITY_MASK;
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

	public static int topHeightRel(int[] words, int column)
	{
		int word = words[words[H_TOP_HEIGHTS_OFFSET] + (column >>> 1)];
		return ((column & 1) == 0) ? (word & 0xFFFF) : (word >>> 16);
	}
	public static int topBiome(int[] words, int column)
	{
		int word = words[words[H_TOP_BIOMES_OFFSET] + (column >>> 1)];
		return ((column & 1) == 0) ? (word & 0xFFFF) : (word >>> 16);
	}

	public static int sectionOffset(int[] words, int section, int slot)
	{
		return words[words[H_SECTION_TABLE_OFFSET] + section * SECTION_TABLE_WORDS + slot];
	}

	/** LSB-first packed palette indices; bits must be 1..16. */
	public static int readPacked(int[] words, int baseWord, int bits, int index)
	{
		int bit = index * bits;
		int wordIndex = baseWord + (bit >>> 5);
		int bitOffset = bit & 31;
		int value = words[wordIndex] >>> bitOffset;
		if (bitOffset + bits > 32)
		{
			value |= words[wordIndex + 1] << (32 - bitOffset);
		}
		return value & ((1 << bits) - 1);
	}

	/** Absolute y; out of range returns air (palette index 0). */
	public static int blockIndex(int[] words, int x, int y, int z)
	{
		int minY = minY(words);
		int maxY = minY + height(words);
		if (y < minY || y >= maxY)
		{
			return 0;
		}
		int rel = y - minY;
		int section = rel >>> 4;
		int localY = rel & 15;
		int offset = sectionOffset(words, section, SECTION_BLOCK_OFFSET);
		if (offset == ABSENT)
		{
			return 0;
		}
		int index = (x & 15) | ((z & 15) << 4) | (localY << 8);
		return readPacked(words, offset, blockBits(words), index);
	}

	/** Absolute y; at/above maxY returns the per-column top biome, mirroring the CPU's initial biome lookup. */
	public static int biomeIndex(int[] words, int x, int y, int z)
	{
		int minY = minY(words);
		int maxY = minY + height(words);
		int column = (x & 15) + ((z & 15) << 4);
		if (y >= maxY || y < minY)
		{
			return topBiome(words, column);
		}
		// MC 26.4.1 ChunkWrapper.getBiome passes quart coordinates to ChunkAccess.getBiome,
		// which expects block coordinates. Reproduce that lookup exactly (section from y>>6,
		// cell Y from (y>>2)&3) so CPU reference and GPU match LodDataBuilder.
		int qy = y >> 2;
		if (qy < minY) { qy = minY; }
		if (qy > maxY - 1) { qy = maxY - 1; }
		int section = (qy >> 4) - (minY >> 4);
		int cellY = qy & 3;
		int offset = sectionOffset(words, section, SECTION_BIOME_OFFSET);
		if (offset == ABSENT)
		{
			return 0;
		}
		int cellIndex = ((x & 15) >> 2) | (((z & 15) >> 2) << 2) | (cellY << 4);
		return readPacked(words, offset, biomeBits(words), cellIndex);
	}

	/** Absolute y. Above maxY: block 0 / sky 15. Below minY: 0. */
	public static int light(int[] words, int x, int y, int z, boolean blockLight)
	{
		int minY = minY(words);
		int maxY = minY + height(words);
		if (y >= maxY)
		{
			return blockLight ? 0 : 15;
		}
		if (y < minY)
		{
			return 0;
		}
		int rel = y - minY;
		int section = rel >>> 4;
		int localY = rel & 15;
		int offset = sectionOffset(words, section, blockLight
				? SECTION_BLOCK_LIGHT_OFFSET : SECTION_SKY_LIGHT_OFFSET);
		if (offset == ABSENT)
		{
			return 0;
		}
		int slice = (z & 15) * 16 + (x & 15);
		int word = words[offset + slice * 2 + (localY >>> 3)];
		return (word >>> ((localY & 7) * 4)) & 15;
	}
}
