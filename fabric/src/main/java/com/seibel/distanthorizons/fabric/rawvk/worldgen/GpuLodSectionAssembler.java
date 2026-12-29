package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import java.util.ArrayList;
import java.util.HashMap;

/** CPU reference: assemble 16 finest-LOD chunk payloads (4x4 chunks) into one compact GLS1 GpuLodSection. */
public final class GpuLodSectionAssembler
{
	private GpuLodSectionAssembler() { }

	public static final class Result
	{
		public final int[] words;
		public final int[][] blockRemaps;
		public final int[][] biomeRemaps;
		public final int sectionX;
		public final int sectionZ;
		public final int minY;
		public final int height;

		Result(int[] words, int[][] blockRemaps, int[][] biomeRemaps,
				int sectionX, int sectionZ, int minY, int height)
		{
			this.words = words;
			this.blockRemaps = blockRemaps;
			this.biomeRemaps = biomeRemaps;
			this.sectionX = sectionX;
			this.sectionZ = sectionZ;
			this.minY = minY;
			this.height = height;
		}
	}

	/** payloads[ci] is chunk local (ci & 3, ci >> 2) of one detail-0 section. */
	public static Result assemble(int[][] payloads, int genStep, int compressionMode)
	{
		if (payloads == null || payloads.length != 16)
		{
			throw new IllegalArgumentException("expected 16 chunk payloads");
		}
		int[] first = payloads[0];
		if (!RawChunkPayload.isPayload(first))
		{
			throw new IllegalArgumentException("not a RawChunkPayload v1");
		}
		int sectionX = RawChunkPayload.chunkX(first) >> 2;
		int sectionZ = RawChunkPayload.chunkZ(first) >> 2;
		int minY = RawChunkPayload.minY(first);
		int height = RawChunkPayload.height(first);
		for (int ci = 0; ci < 16; ci++)
		{
			int[] payload = payloads[ci];
			if (!RawChunkPayload.isPayload(payload)
					|| RawChunkPayload.chunkX(payload) != sectionX * 4 + (ci & 3)
					|| RawChunkPayload.chunkZ(payload) != sectionZ * 4 + (ci >> 2))
			{
				throw new IllegalArgumentException("payload " + ci + " is not from the expected section/chunk slot");
			}
			if (RawChunkPayload.minY(payload) != minY || RawChunkPayload.height(payload) != height)
			{
				throw new IllegalArgumentException("payload " + ci + " has a different minY/height");
			}
		}

		ArrayList<String> blockKeyList = new ArrayList<>();
		ArrayList<Integer> blockFlagList = new ArrayList<>();
		HashMap<String, Integer> blockIndexByKey = new HashMap<>();
		ArrayList<String> biomeKeyList = new ArrayList<>();
		HashMap<String, Integer> biomeIndexByKey = new HashMap<>();
		int[][] blockRemaps = new int[16][];
		int[][] biomeRemaps = new int[16][];
		for (int ci = 0; ci < 16; ci++)
		{
			int[] payload = payloads[ci];
			int blockCount = RawChunkPayload.blockPaletteCount(payload);
			blockRemaps[ci] = new int[blockCount];
			for (int i = 0; i < blockCount; i++)
			{
				String key = RawChunkPayload.blockKey(payload, i);
				Integer index = blockIndexByKey.get(key);
				if (index == null)
				{
					index = blockKeyList.size();
					blockKeyList.add(key);
					blockFlagList.add(RawChunkPayload.blockFlagsAt(payload, i));
					blockIndexByKey.put(key, index);
				}
				blockRemaps[ci][i] = index;
			}
			int biomeCount = RawChunkPayload.biomePaletteCount(payload);
			biomeRemaps[ci] = new int[biomeCount];
			for (int i = 0; i < biomeCount; i++)
			{
				String key = RawChunkPayload.biomeKey(payload, i);
				Integer index = biomeIndexByKey.get(key);
				if (index == null)
				{
					index = biomeKeyList.size();
					biomeKeyList.add(key);
					biomeIndexByKey.put(key, index);
				}
				biomeRemaps[ci][i] = index;
			}
		}
		if (blockKeyList.size() > 65536 || biomeKeyList.size() > 65536)
		{
			throw new IllegalArgumentException("section palette exceeds 16-bit indices");
		}
		String[] blockKeys = blockKeyList.toArray(new String[0]);
		String[] biomeKeys = biomeKeyList.toArray(new String[0]);
		int[] blockFlags = new int[blockFlagList.size()];
		for (int i = 0; i < blockFlags.length; i++) { blockFlags[i] = blockFlagList.get(i); }

		int capacity = GpuChunkColumns.pointCapacity(height);
		int[] chunkCounts = new int[GpuLodSection.COLUMN_COUNT];
		int[][] chunkOutputs = new int[16][];
		for (int ci = 0; ci < 16; ci++)
		{
			int[] payload = payloads[ci];
			int[] out = new int[GpuChunkColumns.wordsForHeight(height)];
			GpuChunkColumns.writeHeader(out, RawChunkPayload.chunkX(payload), RawChunkPayload.chunkZ(payload), minY, height);
			GpuChunkColumnBuilder.build(payload, out);
			chunkOutputs[ci] = out;
		}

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

		int totalPoints = 0;
		for (int column = 0; column < GpuLodSection.COLUMN_COUNT; column++)
		{
			int cx = column & 63;
			int cz = column >>> 6;
			int ci = (cx >> 4) + ((cz >> 4) << 2);
			int localColumn = (cx & 15) + ((cz & 15) << 4);
			int chunkBase = GpuChunkColumns.columnBase(capacity, localColumn);
			int count = chunkOutputs[ci][chunkBase];
			chunkCounts[column] = count;
			totalPoints += count;
		}
		int totalWords = pointsOffset + totalPoints * 2;
		int[] words = new int[totalWords];
		words[GpuLodSection.H_MAGIC] = GpuLodSection.MAGIC;
		words[GpuLodSection.H_VERSION] = GpuLodSection.VERSION;
		words[GpuLodSection.H_FLAGS] = (totalPoints == 0) ? GpuLodSection.FLAG_EMPTY : 0;
		words[GpuLodSection.H_DETAIL] = 0;
		words[GpuLodSection.H_SECTION_X] = sectionX;
		words[GpuLodSection.H_SECTION_Z] = sectionZ;
		words[GpuLodSection.H_MIN_Y] = minY;
		words[GpuLodSection.H_HEIGHT] = height;
		words[GpuLodSection.H_COLUMN_COUNT] = GpuLodSection.COLUMN_COUNT;
		words[GpuLodSection.H_POINT_COUNT] = totalPoints;
		words[GpuLodSection.H_BLOCK_PALETTE_COUNT] = blockKeys.length;
		words[GpuLodSection.H_BIOME_PALETTE_COUNT] = biomeKeys.length;
		words[GpuLodSection.H_BLOCK_FLAGS_OFFSET] = blockFlagsOffset;
		words[GpuLodSection.H_BLOCK_STRINGS_OFFSET] = blockStringsOffset;
		words[GpuLodSection.H_BIOME_STRINGS_OFFSET] = biomeStringsOffset;
		words[GpuLodSection.H_COLUMN_TABLE_OFFSET] = columnTableOffset;
		words[GpuLodSection.H_POINTS_OFFSET] = pointsOffset;
		words[GpuLodSection.H_TOTAL_WORDS] = totalWords;
		words[GpuLodSection.H_GEN_STEP] = genStep & 0xFF;
		words[GpuLodSection.H_COMPRESSION_MODE] = compressionMode & 0xFF;
		System.arraycopy(blockFlags, 0, words, blockFlagsOffset, blockFlags.length);
		RawChunkPayloadWriter.writeStrings(words, blockStringsOffset, blockKeys);
		RawChunkPayloadWriter.writeStrings(words, biomeStringsOffset, biomeKeys);

		int pointCursor = 0;
		for (int column = 0; column < GpuLodSection.COLUMN_COUNT; column++)
		{
			int cx = column & 63;
			int cz = column >>> 6;
			int ci = (cx >> 4) + ((cz >> 4) << 2);
			int localColumn = (cx & 15) + ((cz & 15) << 4);
			int chunkBase = GpuChunkColumns.columnBase(capacity, localColumn);
			int[] chunkOut = chunkOutputs[ci];
			int count = chunkCounts[column];
			int table = columnTableOffset + column * GpuLodSection.COLUMN_WORDS;
			words[table] = pointsOffset + pointCursor * 2;
			words[table + 1] = (count & 0xFFFF) | ((genStep & 0xFF) << 16) | ((compressionMode & 0xFF) << 24);
			int[] blockRemap = blockRemaps[ci];
			int[] biomeRemap = biomeRemaps[ci];
			for (int i = 0; i < count; i++)
			{
				int word0 = chunkOut[chunkBase + 1 + i * 2];
				int word1 = chunkOut[chunkBase + 2 + i * 2];
				int blockIndex = word0 & 0xFFFF;
				int biomeIndex = (word0 >>> 16) & 0xFFFF;
				int outPos = pointsOffset + (pointCursor + i) * 2;
				words[outPos] = (blockRemap[blockIndex] & 0xFFFF) | ((biomeRemap[biomeIndex] & 0xFFFF) << 16);
				words[outPos + 1] = word1;
			}
			pointCursor += count;
		}
		return new Result(words, blockRemaps, biomeRemaps, sectionX, sectionZ, minY, height);
	}
}
