package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import com.seibel.distanthorizons.common.wrappers.block.BiomeWrapper;
import com.seibel.distanthorizons.common.wrappers.block.BlockStateWrapper;
import com.seibel.distanthorizons.common.wrappers.chunk.ChunkWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.block.IBlockStateWrapper;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** Extracts a RawChunkPayload v1 from a wrapped Minecraft chunk. Mode: read-only, no DH globals. */
public final class RawChunkPayloadExtractor
{
	private RawChunkPayloadExtractor() { }
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static int debugBiomeCount = 0;

	/** Direct ChunkAccess biome lookup (block coords); ChunkWrapper.getBiome shifts coords on MC 26.4.1. */
	private static String biomeKey(ILevelWrapper levelWrapper, ChunkAccess chunk, int relX, int y, int relZ)
	{
		return BiomeWrapper.getBiomeWrapper(chunk.getBiome(relX, y, relZ), levelWrapper).getSerialString();
	}

	public static int[] extract(ILevelWrapper levelWrapper, IChunkWrapper chunkWrapper)
	{
		if (!(chunkWrapper instanceof ChunkWrapper cw))
		{
			throw new IllegalArgumentException("expected common ChunkWrapper, got " + chunkWrapper);
		}
		ChunkAccess chunk = cw.getChunk();
		int minY = cw.getInclusiveMinBuildHeight();
		int height = cw.getHeight();
		if (height <= 0 || (height & 15) != 0)
		{
			throw new IllegalArgumentException("chunk height is not a positive multiple of 16: " + height);
		}
		int sectionCount = height / 16;
		LevelChunkSection[] sections = chunk.getSections();
		if (sections.length < sectionCount)
		{
			throw new IllegalArgumentException("chunk sections " + sections.length + " < " + sectionCount);
		}

		ArrayList<String> blockKeys = new ArrayList<>();
		ArrayList<Integer> blockFlags = new ArrayList<>();
		HashMap<String, Integer> blockIndexByKey = new HashMap<>();
		IBlockStateWrapper air = BlockStateWrapper.AIR;
		blockKeys.add(air.getSerialString());
		blockFlags.add(flags(air));
		blockIndexByKey.put(air.getSerialString(), 0);

		ArrayList<String> biomeKeys = new ArrayList<>();
		HashMap<String, Integer> biomeIndexByKey = new HashMap<>();

		int[][] sectionBlocks = new int[sectionCount][];
		int[][] sectionBiomes = new int[sectionCount][];
		int[][] sectionBlockLight = new int[sectionCount][];
		int[][] sectionSkyLight = new int[sectionCount][];
		IdentityHashMap<BlockState, Integer> blockIndexByState = new IdentityHashMap<>();

		for (int s = 0; s < sectionCount; s++)
		{
			LevelChunkSection section = sections[s];
			int baseY = minY + s * 16;

			int[] biomes = new int[64];
			for (int yc = 0; yc < 4; yc++)
			{
				for (int zc = 0; zc < 4; zc++)
				{
					for (int xc = 0; xc < 4; xc++)
					{
						// Sample the actual biome container cell (s, yc); the 4x Y factor makes
						// QuartPos.fromBlock inside ChunkWrapper.getBiome land on block Y = minY + 16*s + yc.
						String key = biomeKey(levelWrapper, chunk, xc << 2, minY + s * 16 + (yc << 2), zc << 2);
						biomes[(xc) | (zc << 2) | (yc << 4)] = biomeIndex(key, biomeKeys, biomeIndexByKey);
					}
				}
			}
			sectionBiomes[s] = biomes;

			if (!section.hasOnlyAir())
			{
				int[] blocks = new int[4096];
				for (int ly = 0; ly < 16; ly++)
				{
					for (int lz = 0; lz < 16; lz++)
					{
						for (int lx = 0; lx < 16; lx++)
						{
							BlockState state = section.getBlockState(lx, ly, lz);
							Integer index = blockIndexByState.get(state);
							if (index == null)
							{
								IBlockStateWrapper wrapper = BlockStateWrapper.fromBlockState(state, levelWrapper);
								String key = wrapper.getSerialString();
								index = blockIndexByKey.get(key);
								if (index == null)
								{
									index = blockKeys.size();
									blockKeys.add(key);
									blockFlags.add(flags(wrapper));
									blockIndexByKey.put(key, index);
								}
								blockIndexByState.put(state, index);
							}
							blocks[lx | (lz << 4) | (ly << 8)] = index;
						}
					}
				}
				sectionBlocks[s] = blocks;
			}

			int[] blockLight = new int[4096];
			int[] skyLight = new int[4096];
			for (int ly = 0; ly < 16; ly++)
			{
				for (int lz = 0; lz < 16; lz++)
				{
					for (int lx = 0; lx < 16; lx++)
					{
						int y = baseY + ly;
						int index = lx | (lz << 4) | (ly << 8);
						blockLight[index] = cw.getDhBlockLight(lx, y, lz);
						skyLight[index] = cw.getDhSkyLight(lx, y, lz);
					}
				}
			}
			sectionBlockLight[s] = blockLight;
			sectionSkyLight[s] = skyLight;
		}

		int[] topHeightRel = new int[256];
		int[] topBiome = new int[256];
		int maxY = minY + height;
		for (int z = 0; z < 16; z++)
		{
			for (int x = 0; x < 16; x++)
			{
				int column = x + (z << 4);
				int rel = cw.getNonAirHeightMapValue(x, z) - minY;
				if (rel < 0) { rel = 0; }
				if (rel > 0xFFFF) { rel = 0xFFFF; }
				topHeightRel[column] = rel;
				String key = biomeKey(levelWrapper, chunk, x, maxY - 1, z);
				topBiome[column] = biomeIndex(key, biomeKeys, biomeIndexByKey);
			}
		}

		int[] flags = new int[blockFlags.size()];
		for (int i = 0; i < flags.length; i++) { flags[i] = blockFlags.get(i); }
		return RawChunkPayloadWriter.write(
				cw.getChunkPos().getX(), cw.getChunkPos().getZ(), minY, height, cw.getBlockBiomeHashCode(),
				blockKeys.toArray(new String[0]), flags, biomeKeys.toArray(new String[0]),
				topHeightRel, topBiome,
				sectionBlocks, sectionBiomes, sectionBlockLight, sectionSkyLight);
	}

	private static int flags(IBlockStateWrapper wrapper)
	{
		int flags = 0;
		if (wrapper.isAir()) { flags |= RawChunkPayload.BLOCK_FLAG_AIR; }
		if (wrapper.isSolid()) { flags |= RawChunkPayload.BLOCK_FLAG_SOLID; }
		if (wrapper.isLiquid()) { flags |= RawChunkPayload.BLOCK_FLAG_LIQUID; }
		if (wrapper.isFullBlock()) { flags |= RawChunkPayload.BLOCK_FLAG_FULL_BLOCK; }
		flags |= (wrapper.getOpacity() & RawChunkPayload.BLOCK_OPACITY_MASK) << RawChunkPayload.BLOCK_OPACITY_SHIFT;
		return flags;
	}

	private static int biomeIndex(String key, ArrayList<String> keys, HashMap<String, Integer> indexByKey)
	{
		Integer index = indexByKey.get(key);
		if (index != null)
		{
			return index;
		}
		int newIndex = keys.size();
		keys.add(key);
		indexByKey.put(key, newIndex);
		return newIndex;
	}
}