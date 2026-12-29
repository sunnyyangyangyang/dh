package com.seibel.distanthorizons.fabric.rawvk.worldgen;

/** GCL1 output layout shared by the CPU reference builder and the GPU compute shader. */
public final class GpuChunkColumns
{
	private GpuChunkColumns() { }

	public static final int MAGIC = 0x314C4347; // ASCII "GCL1"
	public static final int VERSION = 1;
	public static final int HEADER_WORDS = 8;

	public static final int H_MAGIC = 0;
	public static final int H_VERSION = 1;
	public static final int H_CHUNK_X = 2;
	public static final int H_CHUNK_Z = 3;
	public static final int H_COLUMN_COUNT = 4;
	public static final int H_POINT_CAPACITY = 5;
	public static final int H_MIN_Y = 6;
	public static final int H_HEIGHT = 7;

	public static final int COLUMN_COUNT = 256;
	public static final int POINT_WORDS = 2;

	public static int pointCapacity(int height) { return height + 2; }
	public static int wordsForHeight(int height)
	{
		return HEADER_WORDS + COLUMN_COUNT * (1 + POINT_WORDS * pointCapacity(height));
	}
	public static int columnBase(int pointCapacity, int column)
	{
		return HEADER_WORDS + column * (1 + POINT_WORDS * pointCapacity);
	}
	public static void writeHeader(int[] out, int chunkX, int chunkZ, int minY, int height)
	{
		out[H_MAGIC] = MAGIC;
		out[H_VERSION] = VERSION;
		out[H_CHUNK_X] = chunkX;
		out[H_CHUNK_Z] = chunkZ;
		out[H_COLUMN_COUNT] = COLUMN_COUNT;
		out[H_POINT_CAPACITY] = pointCapacity(height);
		out[H_MIN_Y] = minY;
		out[H_HEIGHT] = height;
	}
}
