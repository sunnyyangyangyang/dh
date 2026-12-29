package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import java.nio.charset.StandardCharsets;

/** Serializes a chunk into the RawChunkPayload v1 word layout. */
public final class RawChunkPayloadWriter
{
	private RawChunkPayloadWriter() { }

	/**
	 * @param sectionBlocks section index -> 4096 block palette indices (x|(z<<4)|(y<<8)), or null for an all-air section
	 * @param sectionBiomes section index -> 64 biome palette indices (xCell|(zCell<<2)|(yCell<<4))
	 * @param sectionBlockLight / sectionSkyLight section index -> 4096 light values (0..15), same index order as blocks
	 * @param topHeightRel 256 values (x + z*16), relative to minY
	 * @param topBiomeIndex 256 values (x + z*16), biome sampled at y = maxY for the initial scan state
	 */
	public static int[] write(
			int chunkX, int chunkZ, int minY, int height, int contentHash,
			String[] blockKeys, int[] blockFlags, String[] biomeKeys,
			int[] topHeightRel, int[] topBiomeIndex,
			int[][] sectionBlocks, int[][] sectionBiomes, int[][] sectionBlockLight, int[][] sectionSkyLight)
	{
		if (height <= 0 || (height & 15) != 0)
		{
			throw new IllegalArgumentException("height must be a positive multiple of 16: " + height);
		}
		if (blockKeys.length == 0 || blockKeys.length > 65536)
		{
			throw new IllegalArgumentException("invalid block palette size: " + blockKeys.length);
		}
		if (biomeKeys.length == 0 || biomeKeys.length > 65536)
		{
			throw new IllegalArgumentException("invalid biome palette size: " + biomeKeys.length);
		}
		if (blockFlags.length != blockKeys.length)
		{
			throw new IllegalArgumentException("block flags length mismatch");
		}
		if (topHeightRel.length != 256 || topBiomeIndex.length != 256)
		{
			throw new IllegalArgumentException("top height/biome arrays must have 256 entries");
		}
		int sectionCount = height / 16;
		for (int s = 0; s < sectionCount; s++)
		{
			if (sectionBiomes[s] == null || sectionBiomes[s].length != 64)
			{
				throw new IllegalArgumentException("section " + s + " biome array must have 64 entries");
			}
			if (sectionBlockLight[s] == null || sectionBlockLight[s].length != 4096
					|| sectionSkyLight[s] == null || sectionSkyLight[s].length != 4096)
			{
				throw new IllegalArgumentException("section " + s + " light arrays must have 4096 entries");
			}
			if (sectionBlocks[s] != null && sectionBlocks[s].length != 4096)
			{
				throw new IllegalArgumentException("section " + s + " block array must have 4096 entries or be null");
			}
		}

		int blockBits = bitsFor(blockKeys.length);
		int biomeBits = bitsFor(biomeKeys.length);
		int blockWordsPerSection = (4096 * blockBits + 31) >>> 5;
		int biomeWordsPerSection = (64 * biomeBits + 31) >>> 5;

		int pos = RawChunkPayload.TOP_BIOMES_OFFSET + RawChunkPayload.TOP_BIOME_WORDS;
		int blockFlagsOffset = pos;
		pos += blockKeys.length;
		int blockStringsOffset = pos;
		pos += stringWords(blockKeys);
		int biomeStringsOffset = pos;
		pos += stringWords(biomeKeys);
		int sectionTableOffset = pos;
		pos += sectionCount * RawChunkPayload.SECTION_TABLE_WORDS;

		int[] blockOffsets = new int[sectionCount];
		int[] biomeOffsets = new int[sectionCount];
		int[] blockLightOffsets = new int[sectionCount];
		int[] skyLightOffsets = new int[sectionCount];
		for (int s = 0; s < sectionCount; s++)
		{
			blockOffsets[s] = (sectionBlocks[s] == null) ? RawChunkPayload.ABSENT : pos;
			if (sectionBlocks[s] != null)
			{
				pos += blockWordsPerSection;
			}
			biomeOffsets[s] = pos;
			pos += biomeWordsPerSection;
			blockLightOffsets[s] = pos;
			pos += RawChunkPayload.LIGHT_WORDS_PER_SECTION;
			skyLightOffsets[s] = pos;
			pos += RawChunkPayload.LIGHT_WORDS_PER_SECTION;
		}
		int totalWords = pos;
		int[] words = new int[totalWords];

		words[RawChunkPayload.H_MAGIC] = RawChunkPayload.MAGIC;
		words[RawChunkPayload.H_VERSION] = RawChunkPayload.VERSION;
		words[RawChunkPayload.H_FLAGS] = 0;
		words[RawChunkPayload.H_CHUNK_X] = chunkX;
		words[RawChunkPayload.H_CHUNK_Z] = chunkZ;
		words[RawChunkPayload.H_MIN_Y] = minY;
		words[RawChunkPayload.H_HEIGHT] = height;
		words[RawChunkPayload.H_SECTION_COUNT] = sectionCount;
		words[RawChunkPayload.H_BLOCK_PALETTE_COUNT] = blockKeys.length;
		words[RawChunkPayload.H_BIOME_PALETTE_COUNT] = biomeKeys.length;
		words[RawChunkPayload.H_BLOCK_BITS] = blockBits;
		words[RawChunkPayload.H_BIOME_BITS] = biomeBits;
		words[RawChunkPayload.H_BLOCK_FLAGS_OFFSET] = blockFlagsOffset;
		words[RawChunkPayload.H_BLOCK_STRINGS_OFFSET] = blockStringsOffset;
		words[RawChunkPayload.H_BIOME_STRINGS_OFFSET] = biomeStringsOffset;
		words[RawChunkPayload.H_SECTION_TABLE_OFFSET] = sectionTableOffset;
		words[RawChunkPayload.H_TOP_HEIGHTS_OFFSET] = RawChunkPayload.TOP_HEIGHTS_OFFSET;
		words[RawChunkPayload.H_TOP_BIOMES_OFFSET] = RawChunkPayload.TOP_BIOMES_OFFSET;
		words[RawChunkPayload.H_TOTAL_WORDS] = totalWords;
		words[RawChunkPayload.H_CONTENT_HASH] = contentHash;

		writeU16Pairs(words, RawChunkPayload.TOP_HEIGHTS_OFFSET, topHeightRel);
		writeU16Pairs(words, RawChunkPayload.TOP_BIOMES_OFFSET, topBiomeIndex);
		System.arraycopy(blockFlags, 0, words, blockFlagsOffset, blockFlags.length);
		writeStrings(words, blockStringsOffset, blockKeys);
		writeStrings(words, biomeStringsOffset, biomeKeys);

		for (int s = 0; s < sectionCount; s++)
		{
			int table = sectionTableOffset + s * RawChunkPayload.SECTION_TABLE_WORDS;
			words[table + RawChunkPayload.SECTION_BLOCK_OFFSET] = blockOffsets[s];
			words[table + RawChunkPayload.SECTION_BIOME_OFFSET] = biomeOffsets[s];
			words[table + RawChunkPayload.SECTION_BLOCK_LIGHT_OFFSET] = blockLightOffsets[s];
			words[table + RawChunkPayload.SECTION_SKY_LIGHT_OFFSET] = skyLightOffsets[s];
			if (sectionBlocks[s] != null)
			{
				writePacked(words, blockOffsets[s], blockBits, sectionBlocks[s], 4096);
			}
			writePacked(words, biomeOffsets[s], biomeBits, sectionBiomes[s], 64);
			writeLights(words, blockLightOffsets[s], sectionBlockLight[s]);
			writeLights(words, skyLightOffsets[s], sectionSkyLight[s]);
		}
		return words;
	}

	private static int bitsFor(int count)
	{
		return Math.max(1, 32 - Integer.numberOfLeadingZeros(Math.max(1, count - 1)));
	}

	private static int stringWords(String[] keys)
	{
		int words = 0;
		for (String key : keys)
		{
			int bytes = key.getBytes(StandardCharsets.UTF_8).length;
			words += 1 + ((bytes + 3) >>> 2);
		}
		return words;
	}

	private static void writeStrings(int[] words, int base, String[] keys)
	{
		int pos = base;
		for (String key : keys)
		{
			byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
			words[pos++] = bytes.length;
			for (int i = 0; i < bytes.length; i += 4)
			{
				int value = 0;
				for (int j = 0; j < 4 && i + j < bytes.length; j++)
				{
					value |= (bytes[i + j] & 0xFF) << (j * 8);
				}
				words[pos++] = value;
			}
		}
	}

	private static void writeU16Pairs(int[] words, int offset, int[] values)
	{
		for (int i = 0; i < values.length; i += 2)
		{
			int low = values[i] & 0xFFFF;
			int high = values[i + 1] & 0xFFFF;
			words[offset + (i >>> 1)] = low | (high << 16);
		}
	}

	private static void writePacked(int[] words, int base, int bits, int[] values, int count)
	{
		int mask = (1 << bits) - 1;
		for (int i = 0; i < count; i++)
		{
			int value = values[i] & mask;
			int bit = i * bits;
			int wordIndex = base + (bit >>> 5);
			int bitOffset = bit & 31;
			words[wordIndex] |= value << bitOffset;
			if (bitOffset + bits > 32)
			{
				words[wordIndex + 1] |= value >>> (32 - bitOffset);
			}
		}
	}

	private static void writeLights(int[] words, int base, int[] light)
	{
		for (int z = 0; z < 16; z++)
		{
			for (int x = 0; x < 16; x++)
			{
				long value = 0L;
				for (int y = 0; y < 16; y++)
				{
					int level = light[(x & 15) | ((z & 15) << 4) | (y << 8)] & 15;
					value |= ((long) level) << (y * 4);
				}
				int slice = z * 16 + x;
				words[base + slice * 2] = (int) value;
				words[base + slice * 2 + 1] = (int) (value >>> 32);
			}
		}
	}
}
