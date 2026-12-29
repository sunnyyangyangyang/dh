package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGenerationStep;
import java.util.ArrayList;
import java.util.HashMap;

/**
 * Planner for a partial leaf (detail-0) GLS1 rebuild: existing section + changed chunk
 * RawChunkPayloads -> GLS1 metadata/seed words/output capacity. The GPU shader
 * chunk_lod.slang builds GCL1 scratch for the changed chunks and section_rebuild.slang
 * merges them with the unchanged columns of the existing section.
 */
public final class GpuLodLeafPlanner
{
	private GpuLodLeafPlanner() { }

	public static final int M_CHANGED_MASK = 0;
	public static final int M_HAS_OLD = 1;
	public static final int M_HEIGHT = 2;
	public static final int M_GEN_STEP = 3;
	public static final int M_COMPRESSION = 4;
	public static final int M_OLD_BLOCK_REMAP = 5;
	public static final int M_OLD_BIOME_REMAP = 6;
	public static final int M_CHUNK_TABLE = 8;
	public static final int M_OUTPUT_CAPACITY = 72;

	public static final class Plan
	{
		public final int[] seedWords;
		public final int[] meta;
		public final int capacity;
		public final int[] existingWords;
		public final int[] payloadConcat;
		public final int[] payloadBases;
		public final int[] chunkXs;
		public final int[] chunkZs;
		public final int changedCount;
		public final int height;
		public final int minY;
		public final int sectionX;
		public final int sectionZ;
		public final int changedMask;
		/** Required scratch words per changed chunk (GCL1 fixed capacity). */
		public final int scratchWordsPerChunk;

		Plan(int[] seedWords, int[] meta, int[] existingWords, int[] payloadConcat, int[] payloadBases,
				int[] chunkXs, int[] chunkZs, int changedCount, int height, int minY,
				int sectionX, int sectionZ, int changedMask, int scratchWordsPerChunk)
		{
			this.seedWords = seedWords;
			this.meta = meta;
			this.capacity = seedWords.length;
			this.existingWords = existingWords;
			this.payloadConcat = payloadConcat;
			this.payloadBases = payloadBases;
			this.chunkXs = chunkXs;
			this.chunkZs = chunkZs;
			this.changedCount = changedCount;
			this.height = height;
			this.minY = minY;
			this.sectionX = sectionX;
			this.sectionZ = sectionZ;
			this.changedMask = changedMask;
			this.scratchWordsPerChunk = scratchWordsPerChunk;
		}
	}

	public static Plan plan(int[] existing, int[][] payloadsBySlot, int compressionMode)
	{
		if (payloadsBySlot == null || payloadsBySlot.length != 16)
		{
			throw new IllegalArgumentException("expected 16 chunk payload slots");
		}
		int firstSlot = -1;
		for (int i = 0; i < 16; i++)
		{
			if (payloadsBySlot[i] != null) { firstSlot = i; break; }
		}
		if (firstSlot < 0)
		{
			throw new IllegalArgumentException("no chunk payloads");
		}
		int[] firstPayload = payloadsBySlot[firstSlot];
		if (!RawChunkPayload.isPayload(firstPayload))
		{
			throw new IllegalArgumentException("not a RawChunkPayload v1");
		}
		int height = RawChunkPayload.height(firstPayload);
		int minY = RawChunkPayload.minY(firstPayload);
		int sectionX = RawChunkPayload.chunkX(firstPayload) >> 2;
		int sectionZ = RawChunkPayload.chunkZ(firstPayload) >> 2;
		int changedMask = 0;
		int changedCount = 0;
		for (int slot = 0; slot < 16; slot++)
		{
			int[] payload = payloadsBySlot[slot];
			if (payload == null) { continue; }
			if (!RawChunkPayload.isPayload(payload)
					|| RawChunkPayload.chunkX(payload) != sectionX * 4 + (slot & 3)
					|| RawChunkPayload.chunkZ(payload) != sectionZ * 4 + (slot >> 2)
					|| RawChunkPayload.minY(payload) != minY
					|| RawChunkPayload.height(payload) != height)
			{
				throw new IllegalArgumentException("payload slot " + slot + " does not match section/height");
			}
			changedMask |= 1 << slot;
			changedCount++;
		}
		if (existing != null)
		{
			if (!GpuLodSection.isSection(existing) || GpuLodSection.detail(existing) != 0
					|| GpuLodSection.sectionX(existing) != sectionX || GpuLodSection.sectionZ(existing) != sectionZ
					|| GpuLodSection.minY(existing) != minY || GpuLodSection.height(existing) != height)
			{
				throw new IllegalArgumentException("existing leaf section mismatch");
			}
		}

		ArrayList<String> blockKeys = new ArrayList<>();
		ArrayList<Integer> flagsList = new ArrayList<>();
		HashMap<String, Integer> blockIndex = new HashMap<>();
		ArrayList<String> biomeKeys = new ArrayList<>();
		HashMap<String, Integer> biomeIndex = new HashMap<>();
		int oldBlockCount = existing == null ? 0 : GpuLodSection.blockPaletteCount(existing);
		int[] oldBlockRemap = new int[oldBlockCount];
		for (int i = 0; i < oldBlockCount; i++)
		{
			oldBlockRemap[i] = internBlock(GpuLodSection.blockKey(existing, i),
					GpuLodSection.blockFlagsAt(existing, i), blockKeys, flagsList, blockIndex);
		}
		int oldBiomeCount = existing == null ? 0 : GpuLodSection.biomePaletteCount(existing);
		int[] oldBiomeRemap = new int[oldBiomeCount];
		for (int i = 0; i < oldBiomeCount; i++)
		{
			oldBiomeRemap[i] = internBiome(GpuLodSection.biomeKey(existing, i), biomeKeys, biomeIndex);
		}
		int[][] chunkBlockRemap = new int[16][];
		int[][] chunkBiomeRemap = new int[16][];
		for (int slot = 0; slot < 16; slot++)
		{
			int[] payload = payloadsBySlot[slot];
			if (payload == null) { continue; }
			int blockCount = RawChunkPayload.blockPaletteCount(payload);
			int[] blockRemap = new int[blockCount];
			for (int i = 0; i < blockCount; i++)
			{
				blockRemap[i] = internBlock(RawChunkPayload.blockKey(payload, i),
						RawChunkPayload.blockFlagsAt(payload, i), blockKeys, flagsList, blockIndex);
			}
			int biomeCount = RawChunkPayload.biomePaletteCount(payload);
			int[] biomeRemap = new int[biomeCount];
			for (int i = 0; i < biomeCount; i++)
			{
				biomeRemap[i] = internBiome(RawChunkPayload.biomeKey(payload, i), biomeKeys, biomeIndex);
			}
			chunkBlockRemap[slot] = blockRemap;
			chunkBiomeRemap[slot] = biomeRemap;
		}
		if (blockKeys.size() > 65536 || biomeKeys.size() > 65536)
		{
			throw new IllegalArgumentException("section palette exceeds 16-bit indices");
		}
		String[] blockKeysOut = blockKeys.toArray(new String[0]);
		String[] biomeKeysOut = biomeKeys.toArray(new String[0]);
		int[] blockFlagsOut = new int[flagsList.size()];
		for (int i = 0; i < blockFlagsOut.length; i++) { blockFlagsOut[i] = flagsList.get(i); }

		int pointCap = GpuChunkColumns.pointCapacity(height);
		long maxPoints = 0L;
		for (int c = 0; c < GpuLodSection.COLUMN_COUNT; c++)
		{
			int cx = c & 63;
			int cz = c >>> 6;
			int slot = ((cx >> 4) & 3) | (((cz >> 4) & 3) << 2);
			if (payloadsBySlot[slot] != null)
			{
				maxPoints += pointCap;
			}
			else if (existing != null)
			{
				maxPoints += GpuLodSection.columnCount(existing, c);
			}
		}
		int seedOverhead = GpuLodSection.HEADER_WORDS
				+ blockKeysOut.length
				+ RawChunkPayloadWriter.stringWords(blockKeysOut)
				+ RawChunkPayloadWriter.stringWords(biomeKeysOut)
				+ GpuLodSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		long capacityLong = (long) seedOverhead + maxPoints * 2L;
		if (capacityLong > Integer.MAX_VALUE - 16L)
		{
			throw new IllegalArgumentException("leaf section capacity too large: " + capacityLong);
		}
		int capacity = (int) capacityLong;
		int propagationFlags = existing == null ? 0
				: (existing[GpuLodSection.H_FLAGS] & GpuLodSection.PROPAGATION_FLAGS);
		int[] seedWords = new int[capacity];
		int pos = GpuLodSection.HEADER_WORDS;
		int blockFlagsOffset = pos;
		pos += blockKeysOut.length;
		int blockStringsOffset = pos;
		pos += RawChunkPayloadWriter.stringWords(blockKeysOut);
		int biomeStringsOffset = pos;
		pos += RawChunkPayloadWriter.stringWords(biomeKeysOut);
		int columnTableOffset = pos;
		pos += GpuLodSection.COLUMN_COUNT * GpuLodSection.COLUMN_WORDS;
		int pointsOffset = pos;
		seedWords[GpuLodSection.H_MAGIC] = GpuLodSection.MAGIC;
		seedWords[GpuLodSection.H_VERSION] = GpuLodSection.VERSION;
		seedWords[GpuLodSection.H_FLAGS] = propagationFlags;
		seedWords[GpuLodSection.H_DETAIL] = 0;
		seedWords[GpuLodSection.H_SECTION_X] = sectionX;
		seedWords[GpuLodSection.H_SECTION_Z] = sectionZ;
		seedWords[GpuLodSection.H_MIN_Y] = minY;
		seedWords[GpuLodSection.H_HEIGHT] = height;
		seedWords[GpuLodSection.H_COLUMN_COUNT] = GpuLodSection.COLUMN_COUNT;
		seedWords[GpuLodSection.H_POINT_COUNT] = 0;
		seedWords[GpuLodSection.H_BLOCK_PALETTE_COUNT] = blockKeysOut.length;
		seedWords[GpuLodSection.H_BIOME_PALETTE_COUNT] = biomeKeysOut.length;
		seedWords[GpuLodSection.H_BLOCK_FLAGS_OFFSET] = blockFlagsOffset;
		seedWords[GpuLodSection.H_BLOCK_STRINGS_OFFSET] = blockStringsOffset;
		seedWords[GpuLodSection.H_BIOME_STRINGS_OFFSET] = biomeStringsOffset;
		seedWords[GpuLodSection.H_COLUMN_TABLE_OFFSET] = columnTableOffset;
		seedWords[GpuLodSection.H_POINTS_OFFSET] = pointsOffset;
		seedWords[GpuLodSection.H_TOTAL_WORDS] = 0;
		seedWords[GpuLodSection.H_GEN_STEP] = 0;
		seedWords[GpuLodSection.H_COMPRESSION_MODE] = 0;
		System.arraycopy(blockFlagsOut, 0, seedWords, blockFlagsOffset, blockFlagsOut.length);
		RawChunkPayloadWriter.writeStrings(seedWords, blockStringsOffset, blockKeysOut);
		RawChunkPayloadWriter.writeStrings(seedWords, biomeStringsOffset, biomeKeysOut);

		int scratchWordsPerChunk = GpuChunkColumns.wordsForHeight(height);
		int totalPayloadWords = 0;
		for (int slot = 0; slot < 16; slot++)
		{
			if (payloadsBySlot[slot] != null) { totalPayloadWords += payloadsBySlot[slot].length; }
		}
		int[] payloadConcat = new int[totalPayloadWords];
		int[] payloadBases = new int[changedCount];
		int[] chunkXs = new int[changedCount];
		int[] chunkZs = new int[changedCount];
		int payloadCursor = 0;
		int k = 0;
		for (int slot = 0; slot < 16; slot++)
		{
			int[] payload = payloadsBySlot[slot];
			if (payload == null) { continue; }
			payloadBases[k] = payloadCursor;
			chunkXs[k] = sectionX * 4 + (slot & 3);
			chunkZs[k] = sectionZ * 4 + (slot >> 2);
			System.arraycopy(payload, 0, payloadConcat, payloadCursor, payload.length);
			payloadCursor += payload.length;
			k++;
		}

		int metaSize = M_OUTPUT_CAPACITY + 1 + oldBlockRemap.length + oldBiomeRemap.length;
		for (int slot = 0; slot < 16; slot++)
		{
			if (chunkBlockRemap[slot] != null)
			{
				metaSize += chunkBlockRemap[slot].length + chunkBiomeRemap[slot].length;
			}
		}
		int[] meta = new int[metaSize];
		meta[M_CHANGED_MASK] = changedMask;
		meta[M_HAS_OLD] = (existing == null) ? 0 : 1;
		meta[M_HEIGHT] = height;
		meta[M_GEN_STEP] = EDhApiWorldGenerationStep.LIGHT.value;
		meta[M_COMPRESSION] = compressionMode;
		int cursor = M_OUTPUT_CAPACITY + 1;
		meta[M_OLD_BLOCK_REMAP] = cursor;
		System.arraycopy(oldBlockRemap, 0, meta, cursor, oldBlockRemap.length);
		cursor += oldBlockRemap.length;
		meta[M_OLD_BIOME_REMAP] = cursor;
		System.arraycopy(oldBiomeRemap, 0, meta, cursor, oldBiomeRemap.length);
		cursor += oldBiomeRemap.length;
		int changedIndex = 0;
		for (int slot = 0; slot < 16; slot++)
		{
			int entry = M_CHUNK_TABLE + slot * 4;
			if (chunkBlockRemap[slot] == null)
			{
				continue;
			}
			meta[entry] = changedIndex * scratchWordsPerChunk;
			meta[entry + 1] = cursor;
			System.arraycopy(chunkBlockRemap[slot], 0, meta, cursor, chunkBlockRemap[slot].length);
			cursor += chunkBlockRemap[slot].length;
			meta[entry + 2] = cursor;
			System.arraycopy(chunkBiomeRemap[slot], 0, meta, cursor, chunkBiomeRemap[slot].length);
			cursor += chunkBiomeRemap[slot].length;
			changedIndex++;
		}
		meta[M_OUTPUT_CAPACITY] = capacity;
		return new Plan(seedWords, meta, existing, payloadConcat, payloadBases, chunkXs, chunkZs,
				changedCount, height, minY, sectionX, sectionZ, changedMask, scratchWordsPerChunk);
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
