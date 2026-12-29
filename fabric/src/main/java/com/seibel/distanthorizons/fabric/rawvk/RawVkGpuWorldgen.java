package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.fabric.mixins.client.MixinVulkanCommandEncoderAccessor;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuChunkColumns;
import com.seibel.distanthorizons.fabric.rawvk.worldgen.GpuLodSection;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.EXTDescriptorHeap;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkPipelineCreateFlags2CreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;

/**
 * Stage 4c GPU worldgen engine: runs chunk_lod, section_rebuild, parent_update and
 * child_update compute jobs on the render thread's frame command buffer, using
 * host-visible slot buffers and fence callbacks to return output word arrays.
 */
public final class RawVkGpuWorldgen
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	public static final boolean ENABLED = Boolean.getBoolean("rawvk.gpuWorldgen");
	private static final String CHUNK_SPV = "/assets/distanthorizons/shaders/rawvk/chunk_lod.spv";
	private static final String REBUILD_SPV = "/assets/distanthorizons/shaders/rawvk/section_rebuild.spv";
	private static final String PARENT_SPV = "/assets/distanthorizons/shaders/rawvk/parent_update.spv";
	private static final String CHILD_SPV = "/assets/distanthorizons/shaders/rawvk/child_update.spv";
	public static final int OP_LEAF = 0;
	public static final int OP_PARENT = 1;
	public static final int OP_CHILD = 2;
	private static final int SLOT_COUNT = 48;
	private static final int MAX_JOBS_PER_FRAME = SLOT_COUNT;
	private static final int HEAP_STORAGE_BUFFERS = 256;
	private static final int BATCH_MIN_JOBS = 32;
	private static final long BATCH_MAX_WAIT_NANOS = 600_000_000L;
	/** Opt-in GPU timestamp diagnostics (-Drawvk.gpuWorldgenTiming=true). */
	private static final boolean TIMING = Boolean.getBoolean("rawvk.gpuWorldgenTiming");
	private static final int TS_MARKS = 10;
	private static final int TS_SLOTS = 64;
	private static long tsQueryPool = 0L;
	private static float tsPeriod = 1.0f;
	private static long tsBatchCounter = 0L;
	private static final double[] TS_SUMS = new double[TS_MARKS - 1];
	private static long TS_BATCHES = 0L;
	private static long TS_JOBS = 0L;
	private static long TS_LEAF = 0L;
	private static long TS_UPD = 0L;
	private static final int BUF_A = 0;
	private static final int BUF_B = 1;
	private static final int BUF_META = 2;
	private static final int BUF_OUT = 3;
	private static final int BUF_SCRATCH = 4;
	private static final int BUF_COUNT = 5;

	public static final class Job
	{
		public final int op;
		public final int[] inputA;
		public final int[] inputB;
		public final int[] meta;
		public final int[] seedWords;
		public final int[] payloadConcat;
		public final int[] payloadBases;
		public final int[] chunkXs;
		public final int[] chunkZs;
		public final int height;
		public final int minY;
		public final int scratchWords;
		public final long submitNanos;
		public final Consumer<int[]> callback;

		private Job(int op, int[] inputA, int[] inputB, int[] meta, int[] seedWords,
				int[] payloadConcat, int[] payloadBases, int[] chunkXs, int[] chunkZs,
				int height, int minY, int scratchWords, Consumer<int[]> callback)
		{
			this.op = op;
			this.inputA = inputA;
			this.inputB = inputB;
			this.meta = meta;
			this.seedWords = seedWords;
			this.payloadConcat = payloadConcat;
			this.payloadBases = payloadBases;
			this.chunkXs = chunkXs;
			this.chunkZs = chunkZs;
			this.height = height;
			this.minY = minY;
			this.scratchWords = scratchWords;
			this.submitNanos = System.nanoTime();
			this.callback = callback;
		}
	}

	public static Job leafJob(int[] payloadConcat, int[] payloadBases, int[] chunkXs, int[] chunkZs,
			int[] existingWords, int[] meta, int[] seedWords, int height, int minY,
			int wordsPerChunkScratch, Consumer<int[]> callback)
	{
		int changed = chunkXs.length;
		return new Job(OP_LEAF, payloadConcat, existingWords, meta, seedWords,
				payloadConcat, payloadBases, chunkXs, chunkZs, height, minY,
				changed * wordsPerChunkScratch, callback);
	}

	public static Job parentJob(int[] existingParent, int[] childWords, int[] meta, int[] seedWords,
			int height, Consumer<int[]> callback)
	{
		long scratchWords = (long) GpuLodSection.COLUMN_COUNT * (2L + 2L * (height + 2L)) + 1L + 128L;
		return new Job(OP_PARENT, existingParent, childWords, meta, seedWords,
				null, null, null, null, height, 0, (int) scratchWords, callback);
	}

	public static Job childJob(int[] parentWords, int[] existingChild, int[] meta, int[] seedWords,
			int height, Consumer<int[]> callback)
	{
		long scratchWords = (long) GpuLodSection.COLUMN_COUNT * (2L + 2L * (height + 2L)) + 1L + 128L;
		return new Job(OP_CHILD, parentWords, existingChild, meta, seedWords,
				null, null, null, null, height, 0, (int) scratchWords, callback);
	}

	private static final class Slot
	{
		final RawVkHostBuffer[] buffers = new RawVkHostBuffer[BUF_COUNT];
		final int[] handles = new int[BUF_COUNT];
		boolean busy = false;
		Job active = null;
		int[] outputWords = null;
		Slot() { java.util.Arrays.fill(this.handles, -1); }
	}

	private static final ConcurrentLinkedQueue<Job> READY = new ConcurrentLinkedQueue<>();
	private static final AtomicLong SUBMITTED = new AtomicLong();
	private static final AtomicLong COMPLETED = new AtomicLong();
	private static final AtomicLong FAILED = new AtomicLong();

	private static VulkanDevice deviceRef = null;
	private static VkDevice vk = null;
	private static VkPhysicalDevice physicalDevice = null;
	private static DescriptorHeap heap = null;
	private static long chunkPipeline = 0L;
	private static long rebuildPipeline = 0L;
	private static long parentPipeline = 0L;
	private static long childPipeline = 0L;
	private static Slot[] slots = null;
	private static long frameCounter = 0L;
	private static long lastStatsFrame = 0L;

	private RawVkGpuWorldgen() { }

	public static boolean isEnabled() { return ENABLED; }
	public static int queuedJobs() { return READY.size(); }
	public static long completedCount() { return COMPLETED.get(); }
	public static long failedCount() { return FAILED.get(); }

	public static String statsString()
	{
		return "submitted=" + SUBMITTED.get() + " completed=" + COMPLETED.get() + " failed=" + FAILED.get()
				+ " queued=" + READY.size();
	}

	public static void submit(Job job)
	{
		if (!ENABLED || job == null)
		{
			return;
		}
		SUBMITTED.incrementAndGet();
		READY.add(job);
	}

	/** Called once per frame on the render thread. */
	public static void tick()
	{
		if (!ENABLED)
		{
			return;
		}
		VulkanDevice device = RawVkRuntime.device();
		if (device == null)
		{
			return;
		}
		if (!deviceIsCurrent(device) && !init(device))
		{
			FAILED.incrementAndGet();
			return;
		}
		frameCounter++;
		heap.reclaim(frameCounter);
		Job head = READY.peek();
		if (head == null)
		{
			maybeLogStats();
			return;
		}
		// Batch many small sections into one command buffer so their per-stage dispatches fill the GPU.
		// A job only waits until BATCH_MIN_JOBS are queued or the oldest job has waited BATCH_MAX_WAIT_NANOS.
		if (READY.size() < BATCH_MIN_JOBS && System.nanoTime() - head.submitNanos < BATCH_MAX_WAIT_NANOS)
		{
			maybeLogStats();
			return;
		}
		if (findFreeSlot() == null)
		{
			return;
		}
		Object encoder = device.createCommandEncoder();
		VkCommandBuffer cmd = ((MixinVulkanCommandEncoderAccessor) encoder).rawvk$currentCommandBuffer();
		if (cmd == null)
		{
			return;
		}
		ArrayList<Slot> recorded = new ArrayList<>(MAX_JOBS_PER_FRAME);
		while (recorded.size() < MAX_JOBS_PER_FRAME && !READY.isEmpty())
		{
			Slot slot = findFreeSlot();
			if (slot == null)
			{
				break;
			}
			Job job = READY.poll();
			if (job == null)
			{
				break;
			}
			try
			{
				uploadSlot(slot, job);
				slot.active = job;
				slot.busy = true;
				recorded.add(slot);
			}
			catch (Throwable t)
			{
				slot.active = null;
				slot.busy = false;
				failJob(job, t);
			}
		}
		if (recorded.isEmpty())
		{
			maybeLogStats();
			return;
		}
		heap.flushUploads(cmd);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			heap.bindResource(cmd, stack);
		}
		int tsSlot = -1;
		if (TIMING && tsQueryPool != 0L)
		{
			tsSlot = (int) (++tsBatchCounter % TS_SLOTS);
			VK12.vkCmdResetQueryPool(cmd, tsQueryPool, tsSlot * TS_MARKS, TS_MARKS);
		}
		try
		{
			recordBatch(cmd, recorded, tsSlot);
		}
		catch (Throwable t)
		{
			LOGGER.error("[rawvk] GPU worldgen record failed", t);
			for (Slot slot : recorded)
			{
				slot.busy = false;
				Job failed = slot.active;
				slot.active = null;
				if (failed != null) { failJob(failed, t); }
			}
			recorded.clear();
		}
		if (!recorded.isEmpty())
		{
			ArrayList<Slot> done = recorded;
			final int snapTsSlot = tsSlot;
			RenderSystem.queueFencedTask(() -> finishFrame(done, snapTsSlot));
		}
		maybeLogStats();
	}

	private static void createTsPool(VulkanDevice device)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
					.queryType(VK12.VK_QUERY_TYPE_TIMESTAMP)
					.queryCount(TS_SLOTS * TS_MARKS);
			var handle = stack.callocLong(1);
			int res = VK12.vkCreateQueryPool(vk, info, null, handle);
			if (res != VK12.VK_SUCCESS)
			{
				LOGGER.warn("[rawvk] GPU worldgen timestamp pool creation failed: " + res);
				tsQueryPool = 0L;
				return;
			}
			tsQueryPool = handle.get(0);
			tsPeriod = device.getDeviceInfo().timestampPeriod();
		}
		catch (Throwable t)
		{
			LOGGER.warn("[rawvk] GPU worldgen timing disabled: " + t);
			tsQueryPool = 0L;
		}
	}

	private static void failJob(Job job, Throwable t)
	{
		FAILED.incrementAndGet();
		if (t != null)
		{
			long n = FAILED.get();
			if (n <= 5) { LOGGER.warn("[rawvk] GPU worldgen job failed: " + t, t); }
		}
		try { if (job.callback != null) { job.callback.accept(null); } } catch (Throwable ignored) { }
	}

	private static Slot findFreeSlot()
	{
		for (Slot slot : slots)
		{
			if (!slot.busy) { return slot; }
		}
		return null;
	}

	private static void uploadSlot(Slot slot, Job job)
	{
		if (job.op == OP_LEAF)
		{
			ensureBuffer(slot, BUF_A, job.payloadConcat.length);
			copyInts(slot.buffers[BUF_A].mappedPointer(), job.payloadConcat);
			if (job.inputB != null)
			{
				ensureBuffer(slot, BUF_B, job.inputB.length);
				copyInts(slot.buffers[BUF_B].mappedPointer(), job.inputB);
			}
			else
			{
				ensureBuffer(slot, BUF_B, 4);
				MemoryUtil.memSet(slot.buffers[BUF_B].mappedPointer(), 0, slot.buffers[BUF_B].size());
			}
			ensureBuffer(slot, BUF_SCRATCH, job.scratchWords);
			long scratchPtr = slot.buffers[BUF_SCRATCH].mappedPointer();
			int wordsPerChunk = GpuChunkColumns.wordsForHeight(job.height);
			for (int i = 0; i < job.chunkXs.length; i++)
			{
				long headerPtr = scratchPtr + (long) i * wordsPerChunk * 4L;
				MemoryUtil.memPutInt(headerPtr + 0L, GpuChunkColumns.MAGIC);
				MemoryUtil.memPutInt(headerPtr + 4L, GpuChunkColumns.VERSION);
				MemoryUtil.memPutInt(headerPtr + 8L, job.chunkXs[i]);
				MemoryUtil.memPutInt(headerPtr + 12L, job.chunkZs[i]);
				MemoryUtil.memPutInt(headerPtr + 16L, GpuChunkColumns.COLUMN_COUNT);
				MemoryUtil.memPutInt(headerPtr + 20L, GpuChunkColumns.pointCapacity(job.height));
				MemoryUtil.memPutInt(headerPtr + 24L, job.minY);
				MemoryUtil.memPutInt(headerPtr + 28L, job.height);
			}
		}
		else
		{
			if (job.inputA != null)
			{
				ensureBuffer(slot, BUF_A, job.inputA.length);
				copyInts(slot.buffers[BUF_A].mappedPointer(), job.inputA);
			}
			else
			{
				ensureBuffer(slot, BUF_A, 4);
				MemoryUtil.memSet(slot.buffers[BUF_A].mappedPointer(), 0, slot.buffers[BUF_A].size());
			}
			if (job.inputB != null)
			{
				ensureBuffer(slot, BUF_B, job.inputB.length);
				copyInts(slot.buffers[BUF_B].mappedPointer(), job.inputB);
			}
			else
			{
				ensureBuffer(slot, BUF_B, 4);
				MemoryUtil.memSet(slot.buffers[BUF_B].mappedPointer(), 0, slot.buffers[BUF_B].size());
			}
			ensureBuffer(slot, BUF_SCRATCH, job.scratchWords);
		}
		ensureBuffer(slot, BUF_META, job.meta.length);
		copyInts(slot.buffers[BUF_META].mappedPointer(), job.meta);
		ensureBuffer(slot, BUF_OUT, job.seedWords.length);
		long outPtr = slot.buffers[BUF_OUT].mappedPointer();
		MemoryUtil.memSet(outPtr, 0, slot.buffers[BUF_OUT].size());
		copyInts(outPtr, job.seedWords);
	}

	private static void ensureBuffer(Slot slot, int index, int words)
	{
		long bytes = (long) words * 4L;
		RawVkHostBuffer buffer = slot.buffers[index];
		if (buffer != null && buffer.size() >= bytes)
		{
			return;
		}
		long newSize = buffer == null ? Math.max(bytes, 4096L) : Math.max(bytes, buffer.size() * 2L);
		if (buffer != null)
		{
			buffer.destroy();
		}
		buffer = RawVkHostBuffer.create(vk, physicalDevice, newSize, VK12.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
		slot.buffers[index] = buffer;
		if (slot.handles[index] < 0)
		{
			slot.handles[index] = heap.createStorageBuffer(vk, buffer.deviceAddress(), buffer.size());
		}
		else
		{
			heap.writeStorageBufferAt(vk, slot.handles[index], buffer.deviceAddress(), buffer.size());
		}
	}

	private static void recordBatch(VkCommandBuffer cmd, ArrayList<Slot> recorded, int tsSlot)
	{
		writeTs(cmd, tsSlot, 0);
		ArrayList<Slot> leafSlots = new ArrayList<>();
		ArrayList<Slot> updaterSlots = new ArrayList<>();
		for (Slot slot : recorded)
		{
			if (slot.active.op == OP_LEAF) { leafSlots.add(slot); }
			else { updaterSlots.add(slot); }
		}
		if (!leafSlots.isEmpty()) { recordLeafBatch(cmd, leafSlots, tsSlot); }
		else { writeTs(cmd, tsSlot, 1); writeTs(cmd, tsSlot, 2); writeTs(cmd, tsSlot, 3); }
		if (!updaterSlots.isEmpty()) { recordUpdaterBatch(cmd, updaterSlots, tsSlot); }
		else { for (int m = 4; m <= 8; m++) { writeTs(cmd, tsSlot, m); } }
		writeTs(cmd, tsSlot, 9);
	}

	private static void writeTs(VkCommandBuffer cmd, int slot, int mark)
	{
		if (slot < 0 || tsQueryPool == 0L) { return; }
		KHRSynchronization2.vkCmdWriteTimestamp2KHR(cmd, RawVkGpuTimestamps.STAGE_COMPUTE, tsQueryPool, slot * TS_MARKS + mark);
	}

	private static void recordLeafBatch(VkCommandBuffer cmd, ArrayList<Slot> leafSlots, int tsSlot)
	{
		boolean anyChunks = false;
		VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, chunkPipeline);
		for (Slot slot : leafSlots)
		{
			Job job = slot.active;
			if (job.chunkXs.length == 0) { continue; }
			anyChunks = true;
			try (MemoryStack stack = MemoryStack.stackPush())
			{
				int wordsPerChunk = GpuChunkColumns.wordsForHeight(job.height);
				for (int i = 0; i < job.chunkXs.length; i++)
				{
					ByteBuffer push = stack.malloc(32).order(ByteOrder.nativeOrder());
					RawVkPushData.putHandle(push, 0, slot.handles[BUF_A]);
					RawVkPushData.putHandle(push, 8, slot.handles[BUF_SCRATCH]);
					push.putInt(16, job.payloadBases[i]);
					push.putInt(20, i * wordsPerChunk);
					push.putInt(24, 0);
					push.putInt(28, 0);
					push.position(32);
					push.flip();
					RawVkPushData.push(cmd, push, stack);
					VK12.vkCmdDispatch(cmd, 1, 1, 1);
				}
			}
		}
		if (anyChunks) { computeBarrier(cmd); }
		writeTs(cmd, tsSlot, 1);
		VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, rebuildPipeline);
		for (int pass = 0; pass < 2; pass++)
		{
			for (Slot slot : leafSlots)
			{
				try (MemoryStack stack = MemoryStack.stackPush())
				{
					ByteBuffer push = stack.malloc(48).order(ByteOrder.nativeOrder());
					RawVkPushData.putHandle(push, 0, slot.handles[BUF_B]);
					RawVkPushData.putHandle(push, 8, slot.handles[BUF_SCRATCH]);
					RawVkPushData.putHandle(push, 16, slot.handles[BUF_OUT]);
					RawVkPushData.putHandle(push, 24, slot.handles[BUF_META]);
					push.putInt(32, pass);
					push.putInt(36, 0);
					push.putInt(40, 0);
					push.putInt(44, 0);
					push.position(48);
					push.flip();
					RawVkPushData.push(cmd, push, stack);
					VK12.vkCmdDispatch(cmd, pass == 0 ? 1 : 4, pass == 0 ? 1 : 4, 1);
				}
			}
			computeBarrier(cmd);
			writeTs(cmd, tsSlot, 2 + pass);
		}
	}

	private static void recordUpdaterBatch(VkCommandBuffer cmd, ArrayList<Slot> updaterSlots, int tsSlot)
	{
		long boundPipeline = -1L;
		for (int pass = 0; pass < 5; pass++)
		{
			for (Slot slot : updaterSlots)
			{
				Job job = slot.active;
				long pipeline = (job.op == OP_PARENT) ? parentPipeline : childPipeline;
				if (pipeline != boundPipeline)
				{
					VK12.vkCmdBindPipeline(cmd, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
					boundPipeline = pipeline;
				}
				try (MemoryStack stack = MemoryStack.stackPush())
				{
					ByteBuffer push = stack.malloc(48).order(ByteOrder.nativeOrder());
					RawVkPushData.putHandle(push, 0, slot.handles[BUF_A]);
					RawVkPushData.putHandle(push, 8, slot.handles[BUF_B]);
					RawVkPushData.putHandle(push, 16, slot.handles[BUF_OUT]);
					RawVkPushData.putHandle(push, 24, slot.handles[BUF_SCRATCH]);
					RawVkPushData.putHandle(push, 32, slot.handles[BUF_META]);
					push.putInt(40, pass);
					push.putInt(44, 0);
					push.position(48);
					push.flip();
					RawVkPushData.push(cmd, push, stack);
				}
				if (pass == 2 || pass == 3) { VK12.vkCmdDispatch(cmd, 1, 1, 1); }
				else { VK12.vkCmdDispatch(cmd, 2, 2, 1); }
			}
			computeBarrier(cmd);
			writeTs(cmd, tsSlot, 4 + pass);
		}
	}


	private static void finishFrame(ArrayList<Slot> recorded, int tsSlot)
	{
		int leafJobs = 0;
		int updJobs = 0;
		for (Slot slot : recorded)
		{
			if (slot.active != null)
			{
				if (slot.active.op == OP_LEAF) { leafJobs++; } else { updJobs++; }
			}
		}
		for (Slot slot : recorded)
		{
			Job job = slot.active;
			slot.active = null;
			slot.busy = false;
			if (job == null) { continue; }
			int[] result = null;
			try
			{
				RawVkHostBuffer out = slot.buffers[BUF_OUT];
				long ptr = out.mappedPointer();
				int totalWords = MemoryUtil.memGetInt(ptr + (long) GpuLodSection.H_TOTAL_WORDS * 4L);
				int capacity = job.seedWords.length;
				int[] words = new int[Math.min(capacity, Math.max(0, totalWords))];
				if (totalWords >= Math.min(20, capacity) && totalWords <= capacity)
				{
					words = new int[totalWords];
					copyFromNative(ptr, words);
					if (GpuLodSection.isSection(words))
					{
						result = words;
					}
				}
				if (result == null)
				{
					FAILED.incrementAndGet();
					LOGGER.warn("[rawvk] GPU worldgen output invalid: op=" + (job.op == OP_LEAF ? "leaf" : job.op == OP_PARENT ? "parent" : "child")
							+ " height=" + job.height + " totalWords=" + totalWords + " capacity=" + capacity);
				}
			}
			catch (Throwable t)
			{
				FAILED.incrementAndGet();
				LOGGER.warn("[rawvk] GPU worldgen readback failed: " + t, t);
			}
			if (result != null) { COMPLETED.incrementAndGet(); }
			try { if (job.callback != null) { job.callback.accept(result); } }
			catch (Throwable t) { LOGGER.warn("[rawvk] GPU worldgen callback failed: " + t, t); }
		}
		if (TIMING) { collectTiming(tsSlot, leafJobs, updJobs); }
	}

	private static void collectTiming(int tsSlot, int leafJobs, int updJobs)
	{
		if (tsQueryPool == 0L || tsSlot < 0) { return; }
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			ByteBuffer values = stack.malloc(TS_MARKS * 8);
			int r = VK12.vkGetQueryPoolResults(vk, tsQueryPool, tsSlot * TS_MARKS, TS_MARKS, values, 8L, VK12.VK_QUERY_RESULT_64_BIT);
			if (r != VK12.VK_SUCCESS) { return; }
			long prev = values.getLong(0);
			for (int i = 1; i < TS_MARKS; i++)
			{
				long cur = values.getLong(i * 8);
				long d = cur - prev;
				if (d > 0L) { TS_SUMS[i - 1] += d * (double) tsPeriod / 1_000_000.0; }
				prev = cur;
			}
			TS_BATCHES++;
			TS_JOBS += leafJobs + updJobs;
			TS_LEAF += leafJobs;
			TS_UPD += updJobs;
		}
		catch (Throwable ignored) { }
	}

	private static void maybeLogStats()
	{
		if (frameCounter - lastStatsFrame < (TIMING ? 120L : 600L)) { return; }
		lastStatsFrame = frameCounter;
		if (SUBMITTED.get() == 0L) { return; }
		LOGGER.info("[rawvk] GPU worldgen stats: " + statsString());
		if (TIMING && TS_BATCHES > 0L)
		{
			StringBuilder sb = new StringBuilder();
			sb.append("[rawvk] GPU worldgen timing: batches=").append(TS_BATCHES)
					.append(" jobsPerBatch=").append(String.format("%.1f", (double) TS_JOBS / TS_BATCHES))
					.append(" leafPerBatch=").append(String.format("%.1f", (double) TS_LEAF / TS_BATCHES))
					.append(" updPerBatch=").append(String.format("%.1f", (double) TS_UPD / TS_BATCHES))
					.append(" ms[leafChunks,leafScan,leafCopy,updP0,updP1,updP2,updP3,updP4]=");
			for (int i = 0; i < TS_SUMS.length; i++)
			{
				if (i > 0) { sb.append(','); }
				sb.append(String.format("%.2f", TS_SUMS[i] / TS_BATCHES));
			}
			LOGGER.info(sb.toString());
			for (int i = 0; i < TS_SUMS.length; i++) { TS_SUMS[i] = 0.0; }
			TS_BATCHES = 0L; TS_JOBS = 0L; TS_LEAF = 0L; TS_UPD = 0L;
		}
	}

	private static boolean deviceIsCurrent(VulkanDevice device)
	{
		return device == deviceRef && chunkPipeline != 0L && rebuildPipeline != 0L && heap != null;
	}

	private static boolean init(VulkanDevice device)
	{
		try
		{
			// On the very first init there are no old resources, and jobs submitted before the
			// first frame must stay queued instead of being drained as failed.
			if (deviceRef != null || slots != null) { release(); }
			VkDevice newVk = device.vkDevice();
			VkPhysicalDevice newPhysicalDevice = RawVkRuntime.physicalDevice();
			if (newPhysicalDevice == null) { return false; }
			vk = newVk;
			physicalDevice = newPhysicalDevice;
			heap = DescriptorHeap.createResource(newVk, newPhysicalDevice, 0, HEAP_STORAGE_BUFFERS, 0);
			chunkPipeline = createComputePipeline(newVk, CHUNK_SPV);
			rebuildPipeline = createComputePipeline(newVk, REBUILD_SPV);
			parentPipeline = createComputePipeline(newVk, PARENT_SPV);
			childPipeline = createComputePipeline(newVk, CHILD_SPV);
			slots = new Slot[SLOT_COUNT];
			for (int i = 0; i < SLOT_COUNT; i++) { slots[i] = new Slot(); }
			deviceRef = device;
			if (TIMING) { createTsPool(device); } else { tsQueryPool = 0L; }
			frameCounter = 0L;
			lastStatsFrame = 0L;
			LOGGER.info("[rawvk] GPU worldgen pipeline initialized");
			return true;
		}
		catch (Throwable t)
		{
			LOGGER.error("[rawvk] GPU worldgen pipeline init failed", t);
			deviceRef = null;
			vk = null;
			physicalDevice = null;
			heap = null;
			chunkPipeline = 0L;
			rebuildPipeline = 0L;
			parentPipeline = 0L;
			childPipeline = 0L;
			slots = null;
			return false;
		}
	}

	public static synchronized void release()
	{
		Job job;
		while ((job = READY.poll()) != null)
		{
			failJob(job, null);
		}
		if (slots != null)
		{
			for (Slot slot : slots)
			{
				for (RawVkHostBuffer buffer : slot.buffers)
				{
					if (buffer != null) { try { buffer.destroy(); } catch (Throwable ignored) { } }
				}
			}
			slots = null;
		}
		if (vk != null)
		{
			if (tsQueryPool != 0L) { try { VK12.vkDestroyQueryPool(vk, tsQueryPool, null); } catch (Throwable ignored) { } }
			tsQueryPool = 0L;
			try { if (chunkPipeline != 0L) { VK12.vkDestroyPipeline(vk, chunkPipeline, null); } } catch (Throwable ignored) { }
			try { if (rebuildPipeline != 0L) { VK12.vkDestroyPipeline(vk, rebuildPipeline, null); } } catch (Throwable ignored) { }
			try { if (parentPipeline != 0L) { VK12.vkDestroyPipeline(vk, parentPipeline, null); } } catch (Throwable ignored) { }
			try { if (childPipeline != 0L) { VK12.vkDestroyPipeline(vk, childPipeline, null); } } catch (Throwable ignored) { }
			try { if (heap != null) { heap.destroy(vk); } } catch (Throwable ignored) { }
		}
		heap = null;
		chunkPipeline = 0L;
		rebuildPipeline = 0L;
		parentPipeline = 0L;
		childPipeline = 0L;
		vk = null;
		physicalDevice = null;
		deviceRef = null;
		slots = null;
	}

	private static long createComputePipeline(VkDevice device, String resource)
	{
		ByteBuffer spv = readSpv(resource);
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkShaderModuleCreateInfo moduleInfo = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(spv);
			var moduleHandle = stack.callocLong(1);
			check(VK12.vkCreateShaderModule(device, moduleInfo, null, moduleHandle), "vkCreateShaderModule(" + resource + ")");
			long module = moduleHandle.get(0);
			try
			{
				VkPipelineShaderStageCreateInfo.Buffer stage = VkPipelineShaderStageCreateInfo.calloc(1, stack);
				stage.get(0).sType$Default().stage(VK12.VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
				VkPipelineCreateFlags2CreateInfo flags2 = VkPipelineCreateFlags2CreateInfo.calloc(stack)
						.sType$Default()
						.flags(EXTDescriptorHeap.VK_PIPELINE_CREATE_2_DESCRIPTOR_HEAP_BIT_EXT);
				VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack);
				info.get(0).sType$Default().pNext(flags2.address()).stage(stage.get(0))
						.layout(VK12.VK_NULL_HANDLE).basePipelineHandle(VK12.VK_NULL_HANDLE).basePipelineIndex(-1);
				var handle = stack.callocLong(1);
				check(VK12.vkCreateComputePipelines(device, VK12.VK_NULL_HANDLE, info, null, handle),
						"vkCreateComputePipelines(" + resource + ")");
				return handle.get(0);
			}
			finally
			{
				VK12.vkDestroyShaderModule(device, module, null);
			}
		}
		finally
		{
			MemoryUtil.memFree(spv);
		}
	}

	private static ByteBuffer readSpv(String resource)
	{
		try (InputStream in = RawVkGpuWorldgen.class.getResourceAsStream(resource))
		{
			if (in == null) { throw new IllegalStateException("missing Slang SPIR-V resource: " + resource); }
			byte[] bytes = in.readAllBytes();
			ByteBuffer buffer = MemoryUtil.memAlloc(bytes.length);
			buffer.put(bytes).flip();
			return buffer;
		}
		catch (IOException e)
		{
			throw new IllegalStateException("failed to read Slang SPIR-V resource: " + resource, e);
		}
	}

	private static void computeBarrier(VkCommandBuffer cmd)
	{
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkMemoryBarrier2.Buffer barrier = VkMemoryBarrier2.calloc(1, stack).sType$Default();
			barrier.srcStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT);
			barrier.dstStageMask(VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT);
			barrier.dstAccessMask(VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
			VkDependencyInfo dependency = VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(barrier);
			KHRSynchronization2.vkCmdPipelineBarrier2KHR(cmd, dependency);
		}
	}

	private static void copyInts(long pointer, int[] source)
	{
		ByteBuffer buffer = MemoryUtil.memByteBuffer(pointer, source.length * 4);
		IntBuffer ints = buffer.asIntBuffer();
		ints.put(source);
	}

	private static void copyFromNative(long pointer, int[] dest)
	{
		ByteBuffer buffer = MemoryUtil.memByteBuffer(pointer, dest.length * 4);
		IntBuffer ints = buffer.asIntBuffer();
		ints.get(dest);
	}

	private static void check(int result, String what)
	{
		if (result != VK12.VK_SUCCESS)
		{
			throw new IllegalStateException(what + " failed: " + result);
		}
	}
}
