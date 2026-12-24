package com.seibel.distanthorizons.fabric.rawvk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBindingFlagsCreateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.IntBuffer;
import java.nio.LongBuffer;

/**
 * Per-frame descriptor set for the GPU-driven terrain renderer: one set per frame
 * shared by the culling compute pipeline and the terrain graphics pipelines.
 * Binding 5 is a bindless Sampler2D array of all record textures used in the frame
 * (partially bound; only the active prefix is written each frame).
 */
final class RawVkGpuDescriptorRing
{
	static final int BINDING_VERT_SHARED = 0;
	static final int BINDING_FRAG = 1;
	static final int BINDING_LIGHTMAP = 2;
	static final int BINDING_ATLAS = 3;
	static final int BINDING_MODEL_TABLE = 4;
	static final int BINDING_QUAD_RECORDS = 5;
	static final int BINDING_ITEMS = 6;
	static final int BINDING_INDIRECT = 7;
	static final int BINDING_VISIBLE_COUNT = 8;
	static final int BINDING_SCENE_NODES = 9;
	static final int BINDING_SCENE_WRAPPERS = 10;
	static final int BINDING_RECORD_ARENA = 11;
	static final int BINDING_MESH_COUNTS = 12;
	static final int BINDING_MESH_INPUT = 13;
	static final int BINDING_COUNT = 14;
	static final int MAX_RECORD_SLOTS = 4096;

	private static final int FRAME_SLOTS = 4;
	private static final int MAX_SETS_PER_FRAME = 4;
	private static final int STAGES = VK12.VK_SHADER_STAGE_VERTEX_BIT | VK12.VK_SHADER_STAGE_FRAGMENT_BIT | VK12.VK_SHADER_STAGE_COMPUTE_BIT;

	private final VkDevice vk;
	final long setLayout;
	private final long[] pools = new long[FRAME_SLOTS];
	private long currentPool;
	private int allocatedThisFrame;

	RawVkGpuDescriptorRing(VkDevice vk)
	{
		this.vk = vk;
		this.setLayout = createSetLayout(vk);
	}

	private static long createSetLayout(VkDevice vk)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(BINDING_COUNT, stack);
			for (int i = 0; i < BINDING_COUNT; i++)
			{
				int type;
				int count = 1;
				if (i <= 1) { type = VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER; }
				else if (i <= 3) { type = VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER; }
				else if (i == BINDING_MODEL_TABLE) { type = VK12.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER; }
				else if (i == BINDING_QUAD_RECORDS) { type = VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER; count = MAX_RECORD_SLOTS; }
				else { type = VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER; }
				bindings.get(i).binding(i).descriptorType(type).descriptorCount(count).stageFlags(STAGES);
			}

			int[] bindingFlags = new int[BINDING_COUNT];
			bindingFlags[BINDING_QUAD_RECORDS] = VK12.VK_DESCRIPTOR_BINDING_PARTIALLY_BOUND_BIT;
			IntBuffer flagsBuf = stack.ints(bindingFlags);
			VkDescriptorSetLayoutBindingFlagsCreateInfo flagsInfo = VkDescriptorSetLayoutBindingFlagsCreateInfo.calloc(stack)
					.sType$Default()
					.bindingCount(BINDING_COUNT)
					.pBindingFlags(flagsBuf);

			VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
					.sType$Default()
					.pNext(flagsInfo.address())
					.pBindings(bindings);
			LongBuffer out = stack.callocLong(1);
			int res = VK12.vkCreateDescriptorSetLayout(vk, info, null, out);
			if (res != VK12.VK_SUCCESS)
			{
				throw new IllegalStateException("vkCreateDescriptorSetLayout(gpu) failed: " + res);
			}
			return out.get(0);
		}
	}

	void beginFrame(int frameIndex)
	{
		int slot = Math.floorMod(frameIndex, FRAME_SLOTS);
		if (this.pools[slot] == 0L)
		{
			this.pools[slot] = this.createPool();
		}
		else
		{
			int res = VK12.vkResetDescriptorPool(this.vk, this.pools[slot], 0);
			if (res != VK12.VK_SUCCESS)
			{
				throw new IllegalStateException("vkResetDescriptorPool(gpu) failed: " + res);
			}
		}
		this.currentPool = this.pools[slot];
		this.allocatedThisFrame = 0;
	}

	private long createPool()
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(4, stack);
			sizes.get(0).type(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(2 * MAX_SETS_PER_FRAME);
			sizes.get(1).type(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount((2 + MAX_RECORD_SLOTS) * MAX_SETS_PER_FRAME);
			sizes.get(2).type(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER).descriptorCount(MAX_SETS_PER_FRAME);
			sizes.get(3).type(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(8 * MAX_SETS_PER_FRAME);
			VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack)
					.sType$Default()
					.maxSets(MAX_SETS_PER_FRAME)
					.pPoolSizes(sizes);
			LongBuffer out = stack.callocLong(1);
			int res = VK12.vkCreateDescriptorPool(this.vk, info, null, out);
			if (res != VK12.VK_SUCCESS)
			{
				throw new IllegalStateException("vkCreateDescriptorPool(gpu) failed: " + res);
			}
			return out.get(0);
		}
	}

	long allocateSet()
	{
		if (this.currentPool == 0L)
		{
			throw new IllegalStateException("RawVkGpuDescriptorRing.beginFrame was not called");
		}
		if (++this.allocatedThisFrame > MAX_SETS_PER_FRAME)
		{
			throw new IllegalStateException("RawVkGpuDescriptorRing run out of descriptor sets for this frame");
		}
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkDescriptorSetAllocateInfo info = VkDescriptorSetAllocateInfo.calloc(stack)
					.sType$Default()
					.descriptorPool(this.currentPool)
					.pSetLayouts(stack.longs(this.setLayout));
			LongBuffer out = stack.callocLong(1);
			int res = VK12.vkAllocateDescriptorSets(this.vk, info, out);
			if (res != VK12.VK_SUCCESS)
			{
				throw new IllegalStateException("vkAllocateDescriptorSets(gpu) failed: " + res);
			}
			return out.get(0);
		}
	}

	void writeFrameBindings(
			long set,
			long vertSharedBuffer, long fragBuffer,
			long lightMapView, long lightMapSampler,
			long atlasView, long atlasSampler,
			long modelTableView,
			long itemsBuffer, long indirectBuffer, long visibleCountBuffer,
			long sceneNodesBuffer, long sceneWrappersBuffer,
			long recordArenaBuffer, long meshCountsBuffer, long meshInputBuffer)
		{
			try (MemoryStack stack = MemoryStack.stackPush())
			{
				VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(13, stack);
			int w = 0;

			long[] uboBuffers = { vertSharedBuffer, fragBuffer };
			for (int i = 0; i < 2; i++)
			{
				VkDescriptorBufferInfo.Buffer info = VkDescriptorBufferInfo.calloc(1, stack);
				info.get(0).buffer(uboBuffers[i]).offset(0L).range(-1L);
				writes.get(w++).sType$Default().dstSet(set).dstBinding(i).descriptorCount(1)
						.descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(info);
			}

			long[] views = { lightMapView, atlasView };
			long[] samplers = { lightMapSampler, atlasSampler };
			for (int i = 0; i < 2; i++)
			{
				VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.calloc(1, stack);
				info.get(0).sampler(samplers[i]).imageView(views[i]).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
				writes.get(w++).sType$Default().dstSet(set).dstBinding(2 + i).descriptorCount(1)
						.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(info);
			}

			writes.get(w++).sType$Default().dstSet(set).dstBinding(BINDING_MODEL_TABLE).descriptorCount(1)
					.descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
					.pTexelBufferView(stack.longs(modelTableView));

			long[] ssbos = { itemsBuffer, indirectBuffer, visibleCountBuffer, sceneNodesBuffer, sceneWrappersBuffer,
					recordArenaBuffer, meshCountsBuffer, meshInputBuffer };
			for (int i = 0; i < 8; i++)
			{
				VkDescriptorBufferInfo.Buffer info = VkDescriptorBufferInfo.calloc(1, stack);
				info.get(0).buffer(ssbos[i]).offset(0L).range(-1L);
				writes.get(w++).sType$Default().dstSet(set).dstBinding(BINDING_ITEMS + i).descriptorCount(1)
						.descriptorType(VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(info);
			}

			// NOTE: LWJGL's get(int) is absolute and does not advance the buffer position;
			// flipping the struct buffer here would turn it into an empty write list (all bindings left unset).
			VK12.vkUpdateDescriptorSets(this.vk, writes, null);
		}
	}

	void writeRecordSlots(long set, int startSlot, long[] views, long[] samplers, int count)
	{
		// Entries with no view/sampler belong to Stage 4b GPU-mesh wrappers (their records live
		// in the record arena) and are left unbound by the partially-bound binding.
		int done = 0;
		while (done < count)
		{
			if (views[startSlot + done] == 0L || samplers[startSlot + done] == 0L)
			{
				done++;
				continue;
			}
			int n = 1;
			while (done + n < count && n < 256
					&& views[startSlot + done + n] != 0L && samplers[startSlot + done + n] != 0L)
			{
				n++;
			}
			try (MemoryStack stack = MemoryStack.stackPush())
			{
				VkDescriptorImageInfo.Buffer infos = VkDescriptorImageInfo.calloc(n, stack);
				for (int i = 0; i < n; i++)
				{
					int slot = startSlot + done + i;
					infos.get(i).sampler(samplers[slot]).imageView(views[slot]).imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
				}
				VkWriteDescriptorSet.Buffer write = VkWriteDescriptorSet.calloc(1, stack);
				write.get(0).sType$Default().dstSet(set).dstBinding(BINDING_QUAD_RECORDS)
						.dstArrayElement(startSlot + done).descriptorCount(n)
						.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(infos);
				VK12.vkUpdateDescriptorSets(this.vk, write, null);
			}
			done += n;
		}
	}

	void destroy()
	{
		for (int i = 0; i < FRAME_SLOTS; i++)
		{
			if (this.pools[i] != 0L)
			{
				VK12.vkDestroyDescriptorPool(this.vk, this.pools[i], null);
				this.pools[i] = 0L;
			}
		}
		VK12.vkDestroyDescriptorSetLayout(this.vk, this.setLayout, null);
		this.currentPool = 0L;
	}
}
