package com.seibel.distanthorizons.fabric.rawvk.worldgen;

/**
 * CPU sky-light baking for GLS1 detail-0 sections. Mirrors DhLightingEngine.bakeDataSourceSkyLight
 * (top-down transparent seed at maxSkyLight, horizontal BFS attenuation, then opaque/translucent fill
 * from the point above). The GPU leaf pipeline skips FullDataUpdaterV2, so it must call this before
 * saving a leaf section; coarser detail levels inherit sky light via parent downsampling.
 */
public final class GpuLodSkyLight
{
	private GpuLodSkyLight() { }

	private static final int TRANSPARENT_MASK = 0x00FFFFFF;

	public static void bake(int[] words, int maxSkyLight)
	{
		if (words == null || !GpuLodSection.isSection(words) || GpuLodSection.detail(words) != 0)
		{
			return;
		}
		int blockCount = GpuLodSection.blockPaletteCount(words);
		boolean[] transparent = new boolean[blockCount];
		int[] opacity = new int[blockCount];
		for (int i = 0; i < blockCount; i++)
		{
			int flags = GpuLodSection.blockFlagsAt(words, i);
			opacity[i] = (flags >>> RawChunkPayload.BLOCK_OPACITY_SHIFT) & RawChunkPayload.BLOCK_OPACITY_MASK;
			transparent[i] = opacity[i] == 0;
		}
		int table = GpuLodSection.columnTableOffset(words);
		int[] queue = new int[8192];
		int head = 0;
		int tail = 0;

		// Clear old sky light bits, preserving block light (bits 28..31).
		for (int col = 0; col < GpuLodSection.COLUMN_COUNT; col++)
		{
			int start = words[table + col * 2];
			int count = words[table + col * 2 + 1] & 0xFFFF;
			for (int i = 0; i < count; i++)
			{
				int p = start + i * 2;
				words[p + 1] &= TRANSPARENT_MASK;
			}
		}

		// First pass: seed transparent columns from the top and propagate horizontally.
		for (int col = 0; col < GpuLodSection.COLUMN_COUNT; col++)
		{
			int start = words[table + col * 2];
			int count = words[table + col * 2 + 1] & 0xFFFF;
			for (int i = 0; i < count; i++)
			{
				int p = start + i * 2;
				int block = words[p] & 0xFFFF;
				if (block >= blockCount || !transparent[block]) { continue; }
				int sky;
				if (i == 0)
				{
					sky = maxSkyLight;
				}
				else
				{
					int aboveBlock = words[p - 2] & 0xFFFF;
					if (aboveBlock >= blockCount || !transparent[aboveBlock]) { continue; }
					sky = (words[p - 1] >>> 24) & 0xF;
				}
				words[p + 1] = (words[p + 1] & 0xF0FFFFFF) | (sky << 24);
				if (sky > 1)
				{
					if (tail == queue.length) { queue = grow(queue); }
					queue[tail++] = (col << 16) | i;
				}
			}
		}

		while (head < tail)
		{
			int code = queue[head++];
			int col = code >>> 16;
			int idx = code & 0xFFFF;
			int start = words[table + col * 2];
			int count = words[table + col * 2 + 1] & 0xFFFF;
			if (idx >= count) { continue; }
			int p = start + idx * 2;
			int w1 = words[p + 1];
			int light = (w1 >>> 24) & 0xF;
			if (light <= 1) { continue; }
			int bottom = (w1 >>> 12) & 0xFFF;
			int maxY = bottom + (w1 & 0xFFF);
			int x = col & 63;
			int z = col >>> 6;
			for (int dir = 0; dir < 4; dir++)
			{
				int nx = x + (dir == 0 ? 1 : (dir == 1 ? -1 : 0));
				int nz = z + (dir == 2 ? 1 : (dir == 3 ? -1 : 0));
				if (nx < 0 || nx >= 64 || nz < 0 || nz >= 64) { continue; }
				int ncol = nx + nz * 64;
				int nstart = words[table + ncol * 2];
				int ncount = words[table + ncol * 2 + 1] & 0xFFFF;
				for (int j = 0; j < ncount; j++)
				{
					int np = nstart + j * 2;
					int nw1 = words[np + 1];
					int nBottom = (nw1 >>> 12) & 0xFFF;
					int nTop = nBottom + (nw1 & 0xFFF);
					if (nBottom >= maxY) { continue; }
					if (nTop <= bottom) { break; }
					int nBlock = words[np] & 0xFFFF;
					if (nBlock >= blockCount || !transparent[nBlock]) { continue; }
					int nSky = (nw1 >>> 24) & 0xF;
					if (light - 1 > nSky)
					{
						words[np + 1] = (nw1 & 0xF0FFFFFF) | ((light - 1) << 24);
						if (tail == queue.length) { queue = grow(queue); }
						queue[tail++] = (ncol << 16) | j;
					}
				}
			}
		}

		// Second pass: top point gets max sky light; opaque/translucent points copy/attenuate from above.
		for (int col = 0; col < GpuLodSection.COLUMN_COUNT; col++)
		{
			int start = words[table + col * 2];
			int count = words[table + col * 2 + 1] & 0xFFFF;
			for (int i = 0; i < count; i++)
			{
				int p = start + i * 2;
				if (i == 0)
				{
					words[p + 1] = (words[p + 1] & 0xF0FFFFFF) | (maxSkyLight << 24);
					continue;
				}
				int block = words[p] & 0xFFFF;
				if (block < blockCount && transparent[block]) { continue; }
				int aboveBlock = words[p - 2] & 0xFFFF;
				int aboveW1 = words[p - 1];
				int aboveLight = (aboveW1 >>> 24) & 0xF;
				if (aboveBlock < blockCount && transparent[aboveBlock])
				{
					words[p + 1] = (words[p + 1] & 0xF0FFFFFF) | (aboveLight << 24);
				}
				else if (aboveBlock < blockCount)
				{
					int absorption = opacity[aboveBlock] * (aboveW1 & 0xFFF);
					if (absorption < aboveLight)
					{
						words[p + 1] = (words[p + 1] & 0xF0FFFFFF) | ((aboveLight - absorption) << 24);
					}
				}
			}
		}
	}

	private static int[] grow(int[] queue)
	{
		int[] next = new int[queue.length * 2];
		System.arraycopy(queue, 0, next, 0, queue.length);
		return next;
	}
}
