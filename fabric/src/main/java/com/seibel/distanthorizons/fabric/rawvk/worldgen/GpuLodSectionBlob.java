package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import com.seibel.distanthorizons.api.enums.config.EDhApiDataCompressionMode;
import com.seibel.distanthorizons.core.sql.dto.FullDataSourceV2DTO;
import com.seibel.distanthorizons.core.util.objects.dataStreams.DhDataInputStream;
import com.seibel.distanthorizons.core.util.objects.dataStreams.DhDataOutputStream;
import com.seibel.distanthorizons.core.util.objects.pooling.PhantomArrayList.PhantomArrayListCheckout;
import it.unimi.dsi.fastutil.bytes.ByteArrayList;
import java.io.EOFException;
import java.io.IOException;

/** Compressed blob codec for one GpuLodSection v1 word array. */
public final class GpuLodSectionBlob
{
	private GpuLodSectionBlob() { }

	public static final int MAGIC = 0x42534C47; // ASCII "GLSB"
	public static final int BLOB_VERSION = 1;

	public static int hash(int[] words)
	{
		int hash = 0x811C9DC5;
		for (int word : words)
		{
			hash ^= word;
			hash *= 0x01000193;
		}
		return hash;
	}

	public static byte[] encode(int[] words, EDhApiDataCompressionMode mode) throws IOException
	{
		if (!GpuLodSection.isSection(words))
		{
			throw new IOException("not a GpuLodSection v1 word array");
		}
		ByteArrayList out = new ByteArrayList();
		try (DhDataOutputStream stream = DhDataOutputStream.create(mode, out))
		{
			stream.writeInt(MAGIC);
			stream.writeInt(BLOB_VERSION);
			stream.writeInt(words.length);
			for (int word : words)
			{
				stream.writeInt(word);
			}
		}
		return out.toByteArray();
	}

	public static int[] decode(byte[] blob, EDhApiDataCompressionMode mode) throws IOException
	{
		if (blob == null || blob.length == 0)
		{
			throw new IOException("empty GpuLodSection blob");
		}
		try (PhantomArrayListCheckout checkout = FullDataSourceV2DTO.ARRAY_LIST_POOL.checkoutByteArrays(1);
				DhDataInputStream stream = DhDataInputStream.create(blob, mode, checkout))
		{
			int magic = stream.readInt();
			int version = stream.readInt();
			int wordCount = stream.readInt();
			if (magic != MAGIC || version != BLOB_VERSION)
			{
				throw new IOException("bad GpuLodSection blob header magic=0x" + Integer.toHexString(magic) + " version=" + version);
			}
			if (wordCount < GpuLodSection.HEADER_WORDS || wordCount > (1 << 26))
			{
				throw new IOException("bad GpuLodSection blob wordCount=" + wordCount);
			}
			int[] words = new int[wordCount];
			for (int i = 0; i < wordCount; i++)
			{
				words[i] = stream.readInt();
			}
			if (!GpuLodSection.isSection(words) || GpuLodSection.totalWords(words) != wordCount)
			{
				throw new IOException("decoded GpuLodSection header/totalWords mismatch");
			}
			return words;
		}
		catch (EOFException e)
		{
			throw new IOException("truncated GpuLodSection blob", e);
		}
	}
}
