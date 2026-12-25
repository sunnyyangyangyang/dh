package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import java.util.Arrays;
import java.util.Locale;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

/**
 * Per-stage GPU timestamp markers for the rawvk GPU terrain path (mesh compute, LOD select,
 * cull and draw). A small ring of timestamp slots avoids waiting on the GPU: results for a
 * slot are only read when the slot is reused several frames later, and averages are logged
 * periodically.
 */
final class RawVkGpuTimestamps
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static final boolean ENABLED = !"false".equals(System.getProperty("rawvk.gpuTimestamps", "true"));

	static final int MARK_START = 0;
	static final int MARK_MESH = 1;
	static final int MARK_SELECT = 2;
	static final int MARK_CULL = 3;
	static final int MARK_DRAW_OPAQUE = 4;
	static final int MARK_DRAW_NOSSAO = 5;
	static final int MARK_DRAW_TRANSPARENT = 6;
	static final int MARK_HZB = 7;
	private static final int MARK_COUNT = 8;
	private static final int SLOT_COUNT = 8;
	private static final int REPORT_FRAMES = Math.max(1, Integer.getInteger("rawvk.gpuTimestampFrames", 240));
	private static final int METRIC_COUNT = 9;

	static final long STAGE_START = KHRSynchronization2.VK_PIPELINE_STAGE_2_TOP_OF_PIPE_BIT_KHR;
	static final long STAGE_COMPUTE = KHRSynchronization2.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT_KHR;
	static final long STAGE_DRAW = KHRSynchronization2.VK_PIPELINE_STAGE_2_ALL_GRAPHICS_BIT_KHR;

	private final VkDevice vk;
	private final float timestampPeriod;
	private long queryPool = 0L;
	private final double[] metricSums = new double[METRIC_COUNT];
	private final int[] metricCounts = new int[METRIC_COUNT];
	private int reportedFrames = 0;

	RawVkGpuTimestamps(final VkDevice vk, final float timestampPeriod)
	{
		this.vk = vk;
		this.timestampPeriod = timestampPeriod;
		if (!ENABLED || timestampPeriod <= 0.0f)
		{
			return;
		}
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack)
					.sType$Default()
					.queryType(VK12.VK_QUERY_TYPE_TIMESTAMP)
					.queryCount(SLOT_COUNT * MARK_COUNT);
			var handle = stack.callocLong(1);
			int result = VK12.vkCreateQueryPool(vk, info, null, handle);
			if (result != VK12.VK_SUCCESS)
			{
				LOGGER.warn("[rawvk] GPU timestamp query pool creation failed: " + result);
				return;
			}
			this.queryPool = handle.get(0);
			VK12.vkResetQueryPool(vk, this.queryPool, 0, SLOT_COUNT * MARK_COUNT);
		}
		catch (Throwable t)
		{
			LOGGER.warn("[rawvk] GPU timestamp queries disabled: " + t);
			this.queryPool = 0L;
		}
	}

	/** Collects the previous use of this slot's results and returns the slot index. */
	int beginFrame(final long frameCounter)
	{
		if (this.queryPool == 0L)
		{
			return -1;
		}
		int slot = (int) Math.floorMod(frameCounter, SLOT_COUNT);
		this.collect(slot);
		return slot;
	}

	/** Resets this slot's queries in the command buffer before writing new timestamps. */
	void resetSlot(final VkCommandBuffer commandBuffer, final int slot)
	{
		if (this.queryPool == 0L || slot < 0)
		{
			return;
		}
		VK12.vkCmdResetQueryPool(commandBuffer, this.queryPool, slot * MARK_COUNT, MARK_COUNT);
	}

	void mark(final VkCommandBuffer commandBuffer, final int slot, final int mark, final long stageMask)
	{
		if (this.queryPool == 0L || slot < 0)
		{
			return;
		}
		KHRSynchronization2.vkCmdWriteTimestamp2KHR(commandBuffer, stageMask, this.queryPool,
				slot * MARK_COUNT + mark);
	}

	private void collect(final int slot)
	{
		int base = slot * MARK_COUNT;
		try (MemoryStack stack = MemoryStack.stackPush())
		{
			var values = stack.callocLong(MARK_COUNT * 2);
			int result = VK12.vkGetQueryPoolResults(this.vk, this.queryPool, base, MARK_COUNT, values, 16L,
					VK12.VK_QUERY_RESULT_64_BIT | VK12.VK_QUERY_RESULT_WITH_AVAILABILITY_BIT);
			if (result != VK12.VK_SUCCESS && result != VK12.VK_NOT_READY)
			{
				return;
			}
			long[] ts = new long[MARK_COUNT];
			boolean[] ok = new boolean[MARK_COUNT];
			for (int i = 0; i < MARK_COUNT; i++)
			{
				ts[i] = values.get(i * 2);
				ok[i] = values.get(i * 2 + 1) != 0L;
			}
			if (!ok[MARK_START])
			{
				return;
			}
			int last = ok[MARK_DRAW_TRANSPARENT] ? MARK_DRAW_TRANSPARENT
					: (ok[MARK_DRAW_NOSSAO] ? MARK_DRAW_NOSSAO
					: (ok[MARK_DRAW_OPAQUE] ? MARK_DRAW_OPAQUE : -1));
			if (last < 0)
			{
				return;
			}
			double nsToMs = this.timestampPeriod / 1_000_000.0;
			this.addMetric(0, ok[MARK_MESH] ? (ts[MARK_MESH] - ts[MARK_START]) * nsToMs : -1.0);
			this.addMetric(1, ok[MARK_SELECT] && ok[MARK_MESH]
					? (ts[MARK_SELECT] - ts[MARK_MESH]) * nsToMs : -1.0);
			int cullStart = ok[MARK_SELECT] ? MARK_SELECT : (ok[MARK_MESH] ? MARK_MESH : MARK_START);
			this.addMetric(2, ok[MARK_CULL] ? (ts[MARK_CULL] - ts[cullStart]) * nsToMs : -1.0);
			this.addMetric(3, ok[MARK_CULL] ? (ts[last] - ts[MARK_CULL]) * nsToMs : -1.0);
			this.addMetric(4, (ts[last] - ts[MARK_START]) * nsToMs);
			this.addMetric(5, ok[MARK_HZB] && ok[MARK_DRAW_OPAQUE]
					? (ts[MARK_HZB] - ts[MARK_DRAW_OPAQUE]) * nsToMs : -1.0);
			this.addMetric(6, ok[MARK_CULL] && ok[MARK_DRAW_OPAQUE]
					? (ts[MARK_DRAW_OPAQUE] - ts[MARK_CULL]) * nsToMs : -1.0);
			this.addMetric(7, ok[MARK_DRAW_NOSSAO] && ok[MARK_DRAW_OPAQUE]
					? (ts[MARK_DRAW_NOSSAO] - ts[MARK_DRAW_OPAQUE]) * nsToMs : -1.0);
			this.addMetric(8, ok[MARK_DRAW_TRANSPARENT] && ok[MARK_DRAW_NOSSAO]
					? (ts[MARK_DRAW_TRANSPARENT] - ts[MARK_DRAW_NOSSAO]) * nsToMs : -1.0);
			this.reportedFrames++;
			if (this.reportedFrames >= REPORT_FRAMES)
			{
				this.report();
			}
		}
	}

	private void addMetric(final int metric, final double ms)
	{
		if (ms >= 0.0)
		{
			this.metricSums[metric] += ms;
			this.metricCounts[metric]++;
		}
	}

	private void report()
	{
		StringBuilder line = new StringBuilder("[rawvk] GPU timings avg over ")
				.append(this.reportedFrames).append(" frames: ");
		appendMetric(line, "mesh", 0);
		appendMetric(line, "select", 1);
		appendMetric(line, "cull", 2);
		appendMetric(line, "draw", 3);
		appendMetric(line, "total", 4);
		appendMetric(line, "hzb", 5);
		appendMetric(line, "opaque", 6);
		appendMetric(line, "nosa", 7);
		appendMetric(line, "trans", 8);
		LOGGER.info(line.toString());
		Arrays.fill(this.metricSums, 0.0);
		Arrays.fill(this.metricCounts, 0);
		this.reportedFrames = 0;
	}

	private void appendMetric(final StringBuilder line, final String name, final int metric)
	{
		line.append(name).append('=');
		if (this.metricCounts[metric] == 0)
		{
			line.append("n/a");
		}
		else
		{
			line.append(String.format(Locale.ROOT, "%.3f", this.metricSums[metric] / this.metricCounts[metric]));
		}
		line.append(" ms ");
	}

	void destroy()
	{
		if (this.queryPool != 0L)
		{
			VK12.vkDestroyQueryPool(this.vk, this.queryPool, null);
			this.queryPool = 0L;
		}
	}
}
