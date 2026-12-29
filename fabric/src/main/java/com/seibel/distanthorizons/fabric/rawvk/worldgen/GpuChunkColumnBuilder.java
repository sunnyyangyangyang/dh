package com.seibel.distanthorizons.fabric.rawvk.worldgen;

/** Pure-Java reference implementation of the GPU finest-LOD column builder (mirrors LodDataBuilder.createFromChunk). */
public final class GpuChunkColumnBuilder
{
	private GpuChunkColumnBuilder() { }

	public static void build(int[] payload, int[] out)
	{
		if (!RawChunkPayload.isPayload(payload))
		{
			throw new IllegalArgumentException("not a RawChunkPayload v1");
		}
		int minY = RawChunkPayload.minY(payload);
		int height = RawChunkPayload.height(payload);
		int maxY = minY + height;
		int capacity = GpuChunkColumns.pointCapacity(height);
		if (out.length < GpuChunkColumns.wordsForHeight(height))
		{
			throw new IllegalArgumentException("output buffer too small");
		}

		for (int z = 0; z < 16; z++)
		{
			for (int x = 0; x < 16; x++)
			{
				int column = x + (z << 4);
				int base = GpuChunkColumns.columnBase(capacity, column);
				int count = 0;

				int y = minY + RawChunkPayload.topHeightRel(payload, column);
				int block = RawChunkPayload.blockIndex(payload, x, y, z);
				while (!RawChunkPayload.isAir(payload, block) && y < maxY)
				{
					y++;
					block = RawChunkPayload.blockIndex(payload, x, y, z);
				}

				int currentBlock = 0;
				int currentBiome = RawChunkPayload.topBiome(payload, column);
				int blockLight = 0;
				int skyLight = 15;
				int lastY = maxY;
				boolean forceSingleBlock = false;

				for (; y >= minY; y--)
				{
					int newBiome = RawChunkPayload.biomeIndex(payload, x, y, z);
					int newBlock = RawChunkPayload.blockIndex(payload, x, y, z);
					int newBlockLight = RawChunkPayload.light(payload, x, y + 1, z, true);
					int newSkyLight = RawChunkPayload.light(payload, x, y + 1, z, false);
					if (newBiome != currentBiome || newBlock != currentBlock || forceSingleBlock)
					{
						forceSingleBlock = !RawChunkPayload.isAir(payload, currentBlock)
								&& !RawChunkPayload.isSolid(payload, currentBlock)
								&& !RawChunkPayload.isLiquid(payload, currentBlock)
								&& RawChunkPayload.opacity(payload, currentBlock) != 16;
						count = writePoint(out, base, capacity, count, currentBlock, currentBiome,
								lastY - y, y + 1 - minY, blockLight, skyLight);
						currentBiome = newBiome;
						currentBlock = newBlock;
						blockLight = newBlockLight;
						skyLight = newSkyLight;
						lastY = y;
					}
				}
				count = writePoint(out, base, capacity, count, currentBlock, currentBiome,
						lastY - y, y + 1 - minY, blockLight, skyLight);
				out[base] = count;
			}
		}
	}

	private static int writePoint(int[] out, int base, int capacity, int count,
			int blockIndex, int biomeIndex, int height, int minYRel, int blockLight, int skyLight)
	{
		if (count >= capacity)
		{
			throw new IllegalStateException("column point capacity exceeded: " + capacity);
		}
		int pos = base + 1 + count * GpuChunkColumns.POINT_WORDS;
		out[pos] = (blockIndex & 0xFFFF) | ((biomeIndex & 0xFFFF) << 16);
		out[pos + 1] = (height & 0xFFF)
				| ((minYRel & 0xFFF) << 12)
				| ((skyLight & 0xF) << 24)
				| ((blockLight & 0xF) << 28);
		return count + 1;
	}
}
