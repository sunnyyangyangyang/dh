package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import it.unimi.dsi.fastutil.ints.IntSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDevice;

/**
 * Persistent descriptor caches built on top of {@link DescriptorHeap}. Each slot keeps the
 * source snapshot of the descriptor it currently holds and only allocates a new descriptor
 * slot when that source changes. Replaced handles are retired for a few frames before
 * their slot can be recycled, so in-flight command buffers never observe mutated or reused
 * descriptors.
 */
final class RawVkDescriptorCache
{
	/** Frames to wait before a retired descriptor slot may be recycled (in-flight frames <= 2). */
	static final long RETIRE_FRAMES = 5L;
	private static final long RECORD_TEXTURE_IDLE_FRAMES = 120L;

	private RawVkDescriptorCache() { }

	/** Cached storage-buffer descriptor for one logical resource (model table, arena, ...). */
	static final class StorageSlot
	{
		private long address = -1L;
		private long range = -1L;
		private int handle = -1;

		int handle(final DescriptorHeap heap, final VkDevice vk, final long address, final long range, final long frame)
		{
			if (this.handle >= 0 && this.address == address && this.range == range)
			{
				return this.handle;
			}
			int newHandle = heap.createStorageBuffer(vk, address, range);
			if (this.handle >= 0)
			{
				heap.retire(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, this.handle, frame + RETIRE_FRAMES);
			}
			this.address = address;
			this.range = range;
			this.handle = newHandle;
			return newHandle;
		}
	}

	/** Cached sampled-image descriptor keyed by the exact texture view snapshot. */
	static final class ImageSlot
	{
		private RawVkHeapImage snapshot = null;
		private VulkanGpuTextureView viewSnapshot = null;
		private int handle = -1;
		private final int layout;

		ImageSlot(final int layout)
		{
			this.layout = layout;
		}

		int handle(final DescriptorHeap heap, final VkDevice vk, final VulkanGpuTextureView view, final long frame)
		{
			if (this.handle >= 0 && view == this.viewSnapshot
					&& this.snapshot != null && this.snapshot.matches(view))
			{
				return this.handle;
			}
			RawVkHeapImage current = RawVkHeapImage.from(view);
			int newHandle;
			try (MemoryStack stack = MemoryStack.stackPush())
			{
				newHandle = heap.createSampledImage(vk, current.createInfo(stack), this.layout);
			}
			if (this.handle >= 0)
			{
				heap.retire(VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, this.handle, frame + RETIRE_FRAMES);
			}
			this.snapshot = current;
			this.viewSnapshot = view;
			this.handle = newHandle;
			return newHandle;
		}
	}

	/** Cached sampler descriptor keyed by the RenderPearl sampler object identity. */
	static final class SamplerSlot
	{
		private VulkanGpuSampler snapshot = null;
		private int handle = -1;

		int handle(final DescriptorHeap heap, final VkDevice vk, final VulkanGpuSampler sampler, final long frame)
		{
			if (this.handle >= 0 && this.snapshot == sampler)
			{
				return this.handle;
			}
			int newHandle;
			try (MemoryStack stack = MemoryStack.stackPush())
			{
				newHandle = heap.createSampler(vk, RawVkHeapSampler.createInfo(sampler, stack));
			}
			if (this.handle >= 0)
			{
				heap.retire(VK12.VK_DESCRIPTOR_TYPE_SAMPLER, this.handle, frame + RETIRE_FRAMES);
			}
			this.snapshot = sampler;
			this.handle = newHandle;
			return newHandle;
		}
	}

	/**
	 * Persistent cache for per-wrapper quad-record texture descriptors. Entries are keyed by
	 * the owning BlazeTextureWrapper so section rebuilds/scene rebuilds reuse the same
	 * descriptor handle; a resized texture allocates a fresh handle and retires the old one.
	 */
	static final class RecordTextureCache
	{
		private static final class Entry
		{
			final Object key;
			RawVkHeapImage snapshot;
			VulkanGpuTextureView viewSnapshot;
			int handle;
			long lastUsedFrame;

			Entry(final Object key, final RawVkHeapImage snapshot, final VulkanGpuTextureView viewSnapshot,
					final int handle, final long frame)
			{
				this.key = key;
				this.snapshot = snapshot;
				this.viewSnapshot = viewSnapshot;
				this.handle = handle;
				this.lastUsedFrame = frame;
			}
		}

		private final IdentityHashMap<Object, Entry> entries = new IdentityHashMap<>();

		int handle(final DescriptorHeap heap, final VkDevice vk, final Object key,
				final VulkanGpuTextureView view, final long frame)
		{
			Entry entry = this.entries.get(key);
			if (entry != null && entry.viewSnapshot == view
					&& entry.snapshot != null && entry.snapshot.matches(view))
			{
				entry.lastUsedFrame = frame;
				return entry.handle;
			}
			RawVkHeapImage current = RawVkHeapImage.from(view);
			int newHandle;
			try (MemoryStack stack = MemoryStack.stackPush())
			{
				newHandle = heap.createSampledImage(vk, current.createInfo(stack), VK12.VK_IMAGE_LAYOUT_GENERAL);
			}
			if (entry == null)
			{
				this.entries.put(key, new Entry(key, current, view, newHandle, frame));
			}
			else
			{
				heap.retire(VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, entry.handle, frame + RETIRE_FRAMES);
				entry.snapshot = current;
				entry.viewSnapshot = view;
				entry.handle = newHandle;
				entry.lastUsedFrame = frame;
			}
			return newHandle;
		}

		/** Keeps descriptor handles still referenced by the active GPU scene from aging out. */
		void markUsed(final IntSet handles, final long frame)
		{
			for (Entry entry : this.entries.values())
			{
				if (handles.contains(entry.handle))
				{
					entry.lastUsedFrame = frame;
				}
			}
		}

		void prune(final DescriptorHeap heap, final long frame)
		{
			Iterator<Map.Entry<Object, Entry>> iterator = this.entries.entrySet().iterator();
			while (iterator.hasNext())
			{
				Entry entry = iterator.next().getValue();
				boolean dead = frame - entry.lastUsedFrame > RECORD_TEXTURE_IDLE_FRAMES;
				if (!dead && entry.key instanceof BlazeTextureWrapper wrapper)
				{
					try
					{
						var texture = wrapper.getTexture();
						var view = wrapper.getTextureView();
						dead = texture == null || texture.isClosed()
								|| view == null || !(view instanceof VulkanGpuTextureView vkView)
								|| vkView.texture() == null || vkView.texture().isClosed();
					}
					catch (Throwable ignored)
					{
						dead = true;
					}
				}
				if (dead)
				{
					heap.retire(VK12.VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE, entry.handle, frame + RETIRE_FRAMES);
					iterator.remove();
				}
			}
		}

		void clear()
		{
			this.entries.clear();
		}
	}
}
