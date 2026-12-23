package com.seibel.distanthorizons.fabric.rawvk;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import java.nio.LongBuffer;

/**
 * Ring of descriptor pools for DH's raw terrain pass.
 * Each frame allocates one descriptor set per drawn LOD buffer; pools are reset
 * {@link #FRAME_SLOTS} frames later, which is safely after RenderPearl's 2-frame
 * in-flight limit.
 */
final class RawVkDescriptorRing
{
	static final int BINDING_VERT_UNIQUE = 0;
	static final int BINDING_VERT_SHARED = 1;
	static final int BINDING_FRAG = 2;
	static final int BINDING_LIGHTMAP = 3;
	static final int BINDING_BLOCK_ATLAS = 4;
	static final int BINDING_QUAD_RECORDS = 5;
	static final int BINDING_MODEL_TABLE = 6;
	static final int BINDING_COUNT = 7;

	private static final int FRAME_SLOTS = 4;
	private static final int MAX_SETS_PER_FRAME = 4096;
	private static final int STAGES = VK12.VK_SHADER_STAGE_VERTEX_BIT | VK12.VK_SHADER_STAGE_FRAGMENT_BIT;

	private final VkDevice vk;
	final long setLayout;
	private final long[] pools = new long[FRAME_SLOTS];
	private long currentPool;
	private int allocatedThisFrame;

	RawVkDescriptorRing(VkDevice vk)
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
				int type = (i <= 2)
						? VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
						: (i <= 5 ? VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK12.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER);
				bindings.get(i)
						.binding(i)
						.descriptorType(type)
						.descriptorCount(1)
						.stageFlags(STAGES);
			}
			VkDescriptorSetLayoutCreateInfo info = VkDescriptorSetLayoutCreateInfo.calloc(stack)
					.sType$Default()
					.pBindings(bindings);
			LongBuffer out = stack.callocLong(1);
			int res = VK12.vkCreateDescriptorSetLayout(vk, info, null, out);
			if (res != VK12.VK_SUCCESS)
			{
				throw new IllegalStateException("vkCreateDescriptorSetLayout failed: " + res);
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
				throw new IllegalStateException("vkResetDescriptorPool failed: " + res);
			}
		}
		this.currentPool = this.pools[slot];
		this.allocatedThisFrame = 0;
	}

	private long createPool()
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(3, stack);
			sizes.get(0).type(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(3 * MAX_SETS_PER_FRAME);
			sizes.get(1).type(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(3 * MAX_SETS_PER_FRAME);
			sizes.get(2).type(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER).descriptorCount(MAX_SETS_PER_FRAME);
			VkDescriptorPoolCreateInfo info = VkDescriptorPoolCreateInfo.calloc(stack)
					.sType$Default()
					.maxSets(MAX_SETS_PER_FRAME)
					.pPoolSizes(sizes);
			LongBuffer out = stack.callocLong(1);
			int res = VK12.vkCreateDescriptorPool(this.vk, info, null, out);
			if (res != VK12.VK_SUCCESS)
			{
				throw new IllegalStateException("vkCreateDescriptorPool failed: " + res);
			}
			return out.get(0);
		}
	}

	long allocateSet()
	{
		if (this.currentPool == 0L)
		{
			throw new IllegalStateException("RawVkDescriptorRing.beginFrame was not called");
		}
		if (++this.allocatedThisFrame > MAX_SETS_PER_FRAME)
		{
			throw new IllegalStateException("RawVkDescriptorRing run out of descriptor sets for this frame");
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
				throw new IllegalStateException("vkAllocateDescriptorSets failed: " + res);
			}
			return out.get(0);
		}
	}

	void writeSet(
			long set,
			long vertUniqueBuffer, long vertSharedBuffer, long fragBuffer,
			long lightMapView, long lightMapSampler,
			long blockAtlasView, long blockAtlasSampler,
			long quadRecordsView, long quadRecordsSampler,
			long modelTableView)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(BINDING_COUNT, stack);

			long[] buffers = { vertUniqueBuffer, vertSharedBuffer, fragBuffer };
			for (int i = 0; i < 3; i++)
			{
				VkDescriptorBufferInfo.Buffer info = VkDescriptorBufferInfo.calloc(1, stack);
				info.get(0).buffer(buffers[i]).offset(0L).range(-1L);
				writes.get(i)
						.sType$Default()
						.dstSet(set)
						.dstBinding(i)
						.dstArrayElement(0)
						.descriptorCount(1)
						.descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
						.pBufferInfo(info);
			}

			long[] views = { lightMapView, blockAtlasView, quadRecordsView };
			long[] samplers = { lightMapSampler, blockAtlasSampler, quadRecordsSampler };
			for (int i = 0; i < 3; i++)
			{
				VkDescriptorImageInfo.Buffer info = VkDescriptorImageInfo.calloc(1, stack);
				info.get(0)
						.sampler(samplers[i])
						.imageView(views[i])
						.imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL);
				writes.get(3 + i)
						.sType$Default()
						.dstSet(set)
						.dstBinding(3 + i)
						.dstArrayElement(0)
						.descriptorCount(1)
						.descriptorType(VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
						.pImageInfo(info);
			}

			writes.get(6)
					.sType$Default()
					.dstSet(set)
					.dstBinding(6)
					.dstArrayElement(0)
					.descriptorCount(1)
					.descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER)
					.pTexelBufferView(stack.longs(modelTableView));

			VK12.vkUpdateDescriptorSets(this.vk, writes, null);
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
