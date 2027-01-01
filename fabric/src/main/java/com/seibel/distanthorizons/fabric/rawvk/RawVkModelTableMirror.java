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
	private final ArrayList<RetiredBuffer> retired = new ArrayList<>();

	private static final class RetiredBuffer
	{
		final RawVkHostBuffer buffer;
		final long freeFrame;

		RetiredBuffer(RawVkHostBuffer buffer, long freeFrame)
		{
			this.buffer = buffer;
			this.freeFrame = freeFrame;
		}
	}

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

	RawVkHostBuffer sync(VkDevice vk, VkPhysicalDevice physicalDevice, long frame)
	{
		this.destroyRetired(frame);
		int[] appendWords = null;
		int[] fullWords = null;
		int newSize;
		try
		{
			synchronized (DhModelQuadTable.INSTANCE)
			{
				IntArrayList list = (IntArrayList) ENTRY_WORDS_FIELD.get(DhModelQuadTable.INSTANCE);
				newSize = list.size();
				if (newSize != this.wordCount)
				{
					if (newSize > this.wordCount && this.wordCount >= 0
							&& this.buffer != null && (long) newSize * 4L <= this.buffer.size())
					{
						// Only the appended tail changed: leave already-uploaded words untouched so an
						// in-flight GPU read cannot observe a partially rewritten table.
						appendWords = new int[newSize - this.wordCount];
						for (int i = 0; i < appendWords.length; i++)
						{
							appendWords[i] = list.getInt(this.wordCount + i);
						}
					}
					else
					{
						// First sync, shrink/clear or growth past the current buffer: new buffer.
						fullWords = list.toIntArray();
					}
				}
			}
		}
		catch (Throwable t)
		{
			throw new IllegalStateException("failed to read model quad table", t);
		}

		if (fullWords != null)
		{
			long bytes = Math.max(4096L, (long) fullWords.length * 4L);
			long newBytes = bytes;
			if (this.buffer != null && bytes > this.buffer.size())
			{
				// grow geometrically: each resize changes the buffer address/range and costs a new
				// storage-buffer descriptor (retired for 5 frames), so doubling avoids hammering the heap
				// during large loads when many block models are registered in quick succession
				newBytes = Math.max(newBytes, this.buffer.size() * 2L);
			}
			newBytes = (newBytes + 4095L) & ~4095L;
			RawVkHostBuffer newBuffer = RawVkHostBuffer.create(vk, physicalDevice, newBytes, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
			writeBuffer(newBuffer, 0, fullWords, fullWords.length);
			if (this.buffer != null)
			{
				this.retired.add(new RetiredBuffer(this.buffer, frame + RawVkDescriptorCache.RETIRE_FRAMES));
			}
			this.buffer = newBuffer;
			this.wordCount = newSize;
		}
		else if (appendWords != null)
		{
			writeBuffer(this.buffer, this.wordCount, appendWords, appendWords.length);
			this.wordCount = newSize;
		}
		return this.buffer;
	}

	private static void writeBuffer(RawVkHostBuffer target, int wordOffset, int[] words, int count)
	{
		if (count <= 0)
		{
			return;
		}
		IntBuffer dst = MemoryUtil.memByteBuffer(target.mappedPointer(), (int) target.size())
				.order(ByteOrder.nativeOrder()).asIntBuffer();
		dst.position(wordOffset);
		dst.put(words, 0, count);
	}

	private void destroyRetired(long frame)
	{
		for (int i = this.retired.size() - 1; i >= 0; i--)
		{
			RetiredBuffer entry = this.retired.get(i);
			if (entry.freeFrame <= frame)
			{
				try { entry.buffer.destroy(); } catch (Throwable ignored) { }
				this.retired.remove(i);
			}
		}
	}

	void release()
	{
		if (this.buffer != null) { this.buffer.destroy(); this.buffer = null; }
		for (RetiredBuffer old : this.retired)
		{
			try { old.buffer.destroy(); } catch (Throwable ignored) { }
		}
		this.retired.clear();
		this.wordCount = -1;
	}
}
