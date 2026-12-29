package com.seibel.distanthorizons.fabric.rawvk.worldgen;

/** Shared CPU occlusion culling mirroring FullDataOcclusionCuller.cullHiddenDatapointsInColumn. */
final class GpuLodSectionOcclusion
{
	private GpuLodSectionOcclusion() { }

	private static int pointBottom(int word1) { return (word1 >>> 12) & 0xFFF; }
	private static int pointHeight(int word1) { return word1 & 0xFFF; }

	private static boolean isSeeThrough(int word0, int[] blockFlags)
	{
		int flags = blockFlags[word0 & 0xFFFF];
		int opacity = (flags >>> RawChunkPayload.BLOCK_OPACITY_SHIFT) & RawChunkPayload.BLOCK_OPACITY_MASK;
		return opacity < 16 || (flags & RawChunkPayload.BLOCK_FLAG_FULL_BLOCK) == 0;
	}

	private static int checkOcclusion(int centerWord0, int centerWord1, int[] adjacent, int adjacentIndex,
			int[] blockFlags)
	{
		int adjacentCount = adjacent.length / 2;
		if (adjacentCount == 0)
		{
			return ~adjacentIndex;
		}
		if (adjacentCount == 1 && adjacent[0] == 0 && adjacent[1] == 0)
		{
			return ~adjacentIndex;
		}
		int bottomOfCenter = pointBottom(centerWord1);
		int topOfCenter = bottomOfCenter + pointHeight(centerWord1);
		for (; adjacentIndex >= 0; adjacentIndex--)
		{
			int adjacentWord0 = adjacent[adjacentIndex * 2];
			int adjacentWord1 = adjacent[adjacentIndex * 2 + 1];
			int topOfAdjacent = pointBottom(adjacentWord1) + pointHeight(adjacentWord1);
			if (topOfAdjacent <= bottomOfCenter)
			{
				continue;
			}
			else if (isSeeThrough(adjacentWord0, blockFlags))
			{
				return ~adjacentIndex;
			}
			else if (topOfAdjacent >= topOfCenter)
			{
				return adjacentIndex;
			}
		}
		return ~adjacentIndex;
	}

	static void cullHiddenDatapoints(int[][] columns, int[] blockFlags)
	{
		for (int x = 0; x < 64; x++)
		{
			for (int z = 0; z < 64; z++)
			{
				int centerIdx = x + z * 64;
				int[] center = columns[centerIdx];
				int centerCount = center.length / 2;
				if (centerCount <= 1)
				{
					continue;
				}
				if (x == 0 || x == 63 || z == 0 || z == 63)
				{
					continue;
				}
				int posXIdx = (x + 1) + z * 64;
				int negXIdx = (x - 1) + z * 64;
				int posZIdx = x + (z + 1) * 64;
				int negZIdx = x + (z - 1) * 64;
				if (columns[posXIdx].length == 0 || columns[negXIdx].length == 0
						|| columns[posZIdx].length == 0 || columns[negZIdx].length == 0)
				{
					continue;
				}
				int[] posXColumn = columns[posXIdx];
				int[] negXColumn = columns[negXIdx];
				int[] posZColumn = columns[posZIdx];
				int[] negZColumn = columns[negZIdx];
				int posXIndex = posXColumn.length / 2 - 1;
				int negXIndex = negXColumn.length / 2 - 1;
				int posZIndex = posZColumn.length / 2 - 1;
				int negZIndex = negZColumn.length / 2 - 1;
				for (int centerIndex = centerCount - 1; centerIndex >= 0; centerIndex--)
				{
					int currentWord0 = center[centerIndex * 2];
					int currentWord1 = center[centerIndex * 2 + 1];
					if (isSeeThrough(currentWord0, blockFlags))
					{
						continue;
					}
					if (centerIndex == 0 || isSeeThrough(center[(centerIndex - 1) * 2], blockFlags))
					{
						continue;
					}
					if (centerIndex + 1 < centerCount && isSeeThrough(center[(centerIndex + 1) * 2], blockFlags))
					{
						continue;
					}
					if (centerIndex + 1 == centerCount)
					{
						continue;
					}
					posXIndex = checkOcclusion(currentWord0, currentWord1, posXColumn, posXIndex, blockFlags);
					if (posXIndex < 0) { posXIndex = ~posXIndex; continue; }
					negXIndex = checkOcclusion(currentWord0, currentWord1, negXColumn, negXIndex, blockFlags);
					if (negXIndex < 0) { negXIndex = ~negXIndex; continue; }
					posZIndex = checkOcclusion(currentWord0, currentWord1, posZColumn, posZIndex, blockFlags);
					if (posZIndex < 0) { posZIndex = ~posZIndex; continue; }
					negZIndex = checkOcclusion(currentWord0, currentWord1, negZColumn, negZIndex, blockFlags);
					if (negZIndex < 0) { negZIndex = ~negZIndex; continue; }
					int removedBottom = pointBottom(currentWord1);
					int removedHeight = pointHeight(currentWord1);
					int[] newColumn = new int[center.length - 2];
					System.arraycopy(center, 0, newColumn, 0, centerIndex * 2);
					System.arraycopy(center, (centerIndex + 1) * 2, newColumn, centerIndex * 2,
							(centerCount - centerIndex - 1) * 2);
					int above = (centerIndex - 1) * 2;
					int aboveWord1 = newColumn[above + 1];
					int newHeight = removedHeight + pointHeight(aboveWord1);
					newColumn[above + 1] = (newHeight & 0xFFF)
							| ((removedBottom & 0xFFF) << 12)
							| (aboveWord1 & 0xFF000000);
					columns[centerIdx] = newColumn;
					center = newColumn;
					centerCount--;
				}
			}
		}
	}
}
