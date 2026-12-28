package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.core.dataObjects.render.textures.DhModelQuadTable;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.lang.reflect.Field;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDevice;

/**
 * Mirrors DhModelQuadTable entryWords into a rawvk-owned host-visible buffer with a
 * device address so the descriptor heap can expose it as a storage-buffer descriptor.
 */
final class RawVkModelTableMirror
{
	private static final Field ENTRY_WORDS_FIELD = findEntryWordsField();
	private RawVkHostBuffer buffer;
	private int wordCount = -1;
	private final ArrayList<RawVkHostBuffer> retired = new ArrayList<>();

	private static Field findEntryWordsField()
	{
		try
		{
			Field field = DhModelQuadTable.class.getDeclaredField("entryWords");
			field.setAccessible(true);
			return field;
		}
		catch (Throwable t)
		{
			throw new IllegalStateException("DhModelQuadTable.entryWords unavailable", t);
		}
	}

	RawVkHostBuffer sync(VkDevice vk, VkPhysicalDevice physicalDevice)
	{
		int[] words = null;
		try
		{
			synchronized (DhModelQuadTable.INSTANCE)
			{
				IntArrayList list = (IntArrayList) ENTRY_WORDS_FIELD.get(DhModelQuadTable.INSTANCE);
				if (list.size() != this.wordCount)
				{
					words = list.toIntArray();
				}
			}
		}
		catch (Throwable t)
		{
			throw new IllegalStateException("failed to read model quad table", t);
		}
		if (words != null)
		{
			long bytes = Math.max(4096L, (long) words.length * 4L);
			if (this.buffer == null || bytes > this.buffer.size())
			{
				// grow geometrically: each resize changes the buffer address/range and costs a new
				// storage-buffer descriptor (retired for 5 frames), so doubling avoids hammering the heap
				// during large loads when many block models are registered in quick succession
				long newBytes = bytes;
				if (this.buffer != null)
				{
					newBytes = Math.max(newBytes, this.buffer.size() * 2L);
					this.retired.add(this.buffer);
				}
				newBytes = (newBytes + 4095L) & ~4095L;
				this.buffer = RawVkHostBuffer.create(vk, physicalDevice, newBytes, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			}
			IntBuffer dst = MemoryUtil.memByteBuffer(this.buffer.mappedPointer(), (int) this.buffer.size())
					.order(ByteOrder.nativeOrder()).asIntBuffer();
			dst.position(0);
			dst.put(words);
			this.wordCount = words.length;
		}
		return this.buffer;
	}

	void release()
	{
		if (this.buffer != null) { this.buffer.destroy(); this.buffer = null; }
		for (RawVkHostBuffer old : this.retired)
		{
			try { old.destroy(); } catch (Throwable ignored) { }
		}
		this.retired.clear();
		this.wordCount = -1;
	}
}
