package com.seibel.distanthorizons.fabric.rawvk.worldgen;

/** GPS1: one 66x66 padded logical-column grid (center GLS1 64x64 + 1-column neighbor edge strips). */
public final class GpuLodPaddedSection
{
	private GpuLodPaddedSection() { }

	public static final int MAGIC = 0x31535047; // ASCII "GPS1"
	public static final int VERSION = 1;
	public static final int HEADER_WORDS = GpuLodSection.HEADER_WORDS;
	public static final int WIDTH = 66;
	public static final int COLUMN_COUNT = WIDTH * WIDTH;
	/** Header word (in the shared GLS1 header layout) holding usable-neighbor bits (W,E,N,S,NW,NE,SW,SE). */
	public static final int H_NEIGHBOR_MASK = 20;

	public static boolean isPadded(int[] words)
	{
		return words != null && words.length >= HEADER_WORDS
				&& words[GpuLodSection.H_MAGIC] == MAGIC && words[GpuLodSection.H_VERSION] == VERSION;
	}

	/** Padded grid index for center-relative rx/rz in -1..64. */
	public static int paddedIndex(int rx, int rz)
	{
		return (rx + 1) + (rz + 1) * WIDTH;
	}
}
