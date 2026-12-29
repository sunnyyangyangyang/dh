package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import com.seibel.distanthorizons.api.enums.config.EDhApiDataCompressionMode;
import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.level.AbstractDhLevel;
import com.seibel.distanthorizons.core.level.DhClientLevel;
import com.seibel.distanthorizons.core.level.DhClientServerLevel;
import com.seibel.distanthorizons.core.level.IDhClientLevel;
import com.seibel.distanthorizons.core.level.IDhLevel;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.DhChunkPos;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import com.seibel.distanthorizons.core.sql.dto.ChunkHashDTO;
import com.seibel.distanthorizons.core.wrapperInterfaces.chunk.IChunkWrapper;
import com.seibel.distanthorizons.fabric.rawvk.RawVkGpuWorldgen;
import com.seibel.distanthorizons.fabric.rawvk.RawVkRuntime;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stage 4c CPU orchestration for the client-side GPU worldgen pipeline:
 * chunk payload accumulation -> leaf partial GLS1 rebuild -> parent/child propagation
 * -> GLS1 store + chunk hashes + render reload notifications.
 */
public final class GpuWorldgenManager
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static final long MAX_PENDING_PAYLOAD_BYTES = 256L * 1024 * 1024;
	/** Test-only filter: -Drawvk.gpuWorldgenOnly=<sectionX>,<sectionZ> handles only that detail-0 section. */
	private static final int ONLY_X;
	private static final int ONLY_Z;
	private static final int ONLY_RADIUS;
	static
	{
		int ox = Integer.MIN_VALUE;
		int oz = 0;
		int radius = 0;
		String spec = System.getProperty("rawvk.gpuWorldgenOnly", "");
		if (!spec.isEmpty())
		{
			String[] parts = spec.split(",");
			if (parts.length >= 2)
			{
				ox = Integer.parseInt(parts[0].trim());
				oz = Integer.parseInt(parts[1].trim());
				if (parts.length >= 3) { radius = Integer.parseInt(parts[2].trim()); }
			}
		}
		ONLY_X = ox;
		ONLY_Z = oz;
		ONLY_RADIUS = Math.max(0, radius);
	}
	private static final int MAX_QUEUED_GPU_JOBS = 128;
	private static final int MAX_REL_DETAIL = 8;
	private static final int MAX_DOWNSAMPLE_REL_DETAIL = 6;

	private static final ConcurrentHashMap<IDhLevel, LevelState> LEVELS = new ConcurrentHashMap<>();
	private static final ConcurrentLinkedQueue<Runnable> TASKS = new ConcurrentLinkedQueue<>();
	private static final DelayQueue<DelayedTask> RETRY = new DelayQueue<>();
	private static final Object WAKE_LOCK = new Object();
	private static final AtomicLong PENDING_PAYLOAD_BYTES = new AtomicLong();
	private static final int WORKER_COUNT = Math.max(1, Integer.getInteger("rawvk.gpuWorldgenWorkers", 4));
	private static final long LEAF_DEBOUNCE_NANOS = 300_000_000L;
	private static final long RETRY_DELAY_NANOS = 5_000_000L;
	private static final Thread[] WORKERS;

	static
	{
		Thread[] workers = new Thread[RawVkGpuWorldgen.ENABLED ? WORKER_COUNT : 0];
		for (int i = 0; i < workers.length; i++)
		{
			Thread worker = new Thread(GpuWorldgenManager::workerLoop, "rawvk-gpu-worldgen-" + i);
			worker.setDaemon(true);
			worker.start();
			workers[i] = worker;
		}
		WORKERS = workers;
	}

	private static final class DelayedTask implements Runnable, Delayed
	{
		final Runnable task;
		final long readyAtNanos;

		DelayedTask(long delayNanos, Runnable task)
		{
			this.task = task;
			this.readyAtNanos = System.nanoTime() + Math.max(0L, delayNanos);
		}

		@Override public long getDelay(TimeUnit unit) { return unit.convert(this.readyAtNanos - System.nanoTime(), TimeUnit.NANOSECONDS); }
		@Override public int compareTo(Delayed other) { return Long.compare(this.readyAtNanos, ((DelayedTask) other).readyAtNanos); }
		@Override public void run() { this.task.run(); }
	}

	private GpuWorldgenManager() { }

	private static final class SectionPending
	{
		final long pos;
		final int[][] payloads = new int[16][];
		final int[] hashes = new int[16];
		volatile boolean scheduled = false;
		volatile long lastEnqueueNanos = 0L;

		SectionPending(long pos) { this.pos = pos; }

		boolean hasPayloads()
		{
			synchronized (this)
			{
				for (int i = 0; i < 16; i++) { if (this.payloads[i] != null) { return true; } }
				return false;
			}
		}
	}

	private static final class LevelState
	{
		final IDhLevel level;
		final GpuLodSectionStore store;
		final ConcurrentHashMap<Long, SectionPending> pending = new ConcurrentHashMap<>();
		final ConcurrentHashMap<Long, Boolean> busy = new ConcurrentHashMap<>();
		final ConcurrentHashMap<Long, ConcurrentLinkedQueue<Long>> pendingParentChildren = new ConcurrentHashMap<>();
		final AtomicLong droppedFull = new AtomicLong();
		final AtomicLong extractFailed = new AtomicLong();
		final AtomicLong leafBuilt = new AtomicLong();
		final AtomicLong parentBuilt = new AtomicLong();
		final AtomicLong childBuilt = new AtomicLong();
		final AtomicLong failed = new AtomicLong();

		LevelState(IDhLevel level)
		{
			this.level = level;
			this.store = GpuLodSectionStore.forLevel(level);
		}
	}

	private static LevelState stateFor(IDhLevel level)
	{
		return LEVELS.computeIfAbsent(level, LevelState::new);
	}

	public static boolean isEnabled() { return RawVkGpuWorldgen.ENABLED; }

	public static long leafBuiltCount(IDhLevel level)
	{
		LevelState st = LEVELS.get(level);
		return st == null ? 0L : st.leafBuilt.get();
	}

	public static String statsString(IDhLevel level)
	{
		LevelState st = LEVELS.get(level);
		return st == null ? "no-state" : statsString(st);
	}

	/** Called from the chunk update path on a LOD builder thread. */
	public static boolean tryHandleChunkUpdate(IDhLevel level, IChunkWrapper chunkWrapper, int chunkHash)
	{
		if (!RawVkGpuWorldgen.ENABLED || !(level instanceof IDhClientLevel) || chunkWrapper == null)
		{
			return false;
		}
		if (RawVkRuntime.device() == null)
		{
			return false;
		}
		if (ONLY_X != Integer.MIN_VALUE)
		{
			int sx = chunkWrapper.getChunkPos().getX() >> 2;
			int sz = chunkWrapper.getChunkPos().getZ() >> 2;
			if (Math.abs(sx - ONLY_X) > ONLY_RADIUS || Math.abs(sz - ONLY_Z) > ONLY_RADIUS)
			{
				return false;
			}
		}
		try
		{
			int[] payload = RawChunkPayloadExtractor.extract(level.getLevelWrapper(), chunkWrapper);
			if (payload == null)
			{
				return false;
			}
			enqueue(level, payload, chunkHash);
			return true;
		}
		catch (Throwable t)
		{
			LevelState st = LEVELS.get(level);
			long n = st == null ? 1 : st.extractFailed.incrementAndGet();
			if (n <= 3)
			{
				LOGGER.warn("[rawvk] GPU worldgen chunk extraction failed: " + t, t);
			}
			return false;
		}
	}

	private static void enqueue(IDhLevel level, int[] payload, int chunkHash)
	{
		int chunkX = RawChunkPayload.chunkX(payload);
		int chunkZ = RawChunkPayload.chunkZ(payload);
		long pos = DhSectionPos.encode((byte) DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL, chunkX >> 2, chunkZ >> 2);
		LevelState st = stateFor(level);
		long bytes = (long) payload.length * 4L;
		if (PENDING_PAYLOAD_BYTES.get() + bytes > MAX_PENDING_PAYLOAD_BYTES)
		{
			st.droppedFull.incrementAndGet();
			return;
		}
		SectionPending p = st.pending.computeIfAbsent(Long.valueOf(pos), k -> new SectionPending(pos));
		int slot = (chunkX & 3) | ((chunkZ & 3) << 2);
		long delta;
		synchronized (p)
		{
			int[] old = p.payloads[slot];
			delta = bytes - (old == null ? 0L : (long) old.length * 4L);
			p.payloads[slot] = payload;
			p.hashes[slot] = chunkHash;
			p.lastEnqueueNanos = System.nanoTime();
		}
		PENDING_PAYLOAD_BYTES.addAndGet(delta);
		scheduleLeafIfIdle(st, pos, p);
	}

	private static void scheduleLeafIfIdle(LevelState st, long pos, SectionPending p)
	{
		synchronized (p)
		{
			if (p.scheduled) { return; }
			p.scheduled = true;
		}
		scheduleDelayed(() -> startLeafDebounced(st, pos, p), LEAF_DEBOUNCE_NANOS);
	}

	/** Waits until no new chunk payload arrived for LEAF_DEBOUNCE_NANOS so a section's 16 chunks build in one leaf job. */
	private static void startLeafDebounced(LevelState st, long pos, SectionPending p)
	{
		long age = System.nanoTime() - p.lastEnqueueNanos;
		if (age < LEAF_DEBOUNCE_NANOS)
		{
			scheduleDelayed(() -> startLeafDebounced(st, pos, p), LEAF_DEBOUNCE_NANOS - age);
			return;
		}
		startLeaf(st, pos, p);
	}

	private static void startLeaf(LevelState st, long pos, SectionPending p)
	{
		if (st.busy.putIfAbsent(Long.valueOf(pos), Boolean.TRUE) != null)
		{
			retry(() -> startLeaf(st, pos, p));
			return;
		}
		int[][] payloads = new int[16][];
		int[] hashes = new int[16];
		int changedMask = 0;
		long snapshotBytes = 0L;
		synchronized (p)
		{
			boolean any = false;
			for (int i = 0; i < 16; i++)
			{
				if (p.payloads[i] != null)
				{
					any = true;
					payloads[i] = p.payloads[i];
					hashes[i] = p.hashes[i];
					changedMask |= 1 << i;
					snapshotBytes += (long) p.payloads[i].length * 4L;
					p.payloads[i] = null;
				}
			}
			p.scheduled = false;
			if (!any)
			{
				st.busy.remove(Long.valueOf(pos));
				return;
			}
		}
		PENDING_PAYLOAD_BYTES.addAndGet(-snapshotBytes);
		try
		{
			int[] existing = st.store.get(pos);
			GpuLodLeafPlanner.Plan plan = GpuLodLeafPlanner.plan(existing, payloads, worldCompressionMode());
			int flags = plan.seedWords[GpuLodSection.H_FLAGS] & GpuLodSection.PROPAGATION_FLAGS;
			flags = (flags & ~GpuLodSection.FLAG_REGENERATE_LEAF) | GpuLodSection.FLAG_APPLY_TO_PARENT;
			plan.seedWords[GpuLodSection.H_FLAGS] = flags;
			waitForGpuQueue();
			final int snapChangedMask = changedMask;
			final int[] snapHashes = hashes;
			RawVkGpuWorldgen.submit(RawVkGpuWorldgen.leafJob(plan.payloadConcat, plan.payloadBases,
					plan.chunkXs, plan.chunkZs, existing, plan.meta, plan.seedWords, plan.height, plan.minY,
					plan.scratchWordsPerChunk,
					result -> schedule(() -> finishLeaf(st, pos, p, snapChangedMask, snapHashes, payloads, result))));
		}
		catch (Throwable t)
		{
			st.busy.remove(Long.valueOf(pos));
			st.failed.incrementAndGet();
			LOGGER.warn("[rawvk] GPU worldgen leaf plan failed " + DhSectionPos.toString(pos) + ": " + t, t);
		}
	}

	private static void finishLeaf(LevelState st, long pos, SectionPending p, int changedMask, int[] hashes, int[][] snapshotPayloads, int[] result)
	{
		if (result == null)
		{
			st.failed.incrementAndGet();
			// Put the consumed snapshot back so a failed GPU job does not lose chunk updates.
			// If newer payloads arrived for the same slot while we were busy, keep the newer ones.
			synchronized (p)
			{
				for (int i = 0; i < 16; i++)
				{
					if (snapshotPayloads[i] != null && p.payloads[i] == null)
					{
						p.payloads[i] = snapshotPayloads[i];
						p.hashes[i] = hashes[i];
						PENDING_PAYLOAD_BYTES.addAndGet((long) snapshotPayloads[i].length * 4L);
					}
				}
			}
			st.busy.remove(Long.valueOf(pos));
			if (p.hasPayloads()) { scheduleLeafIfIdle(st, pos, p); }
			return;
		}
		try
		{
			GpuLodSkyLight.bake(result, st.level.getLevelWrapper().hasSkyLight() ? 15 : 0);
			st.store.save(result, dataCompressionMode());
			st.leafBuilt.incrementAndGet();
			saveChunkHashes(st, pos, changedMask, hashes);
			reloadPos(st.level, pos);
		}
		catch (Throwable t)
		{
			st.failed.incrementAndGet();
			LOGGER.warn("[rawvk] GPU worldgen leaf save failed " + DhSectionPos.toString(pos) + ": " + t, t);
		}
		if (p.hasPayloads()) { scheduleLeafIfIdle(st, pos, p); }
		if (GpuLodSection.hasFlag(result, GpuLodSection.FLAG_APPLY_TO_PARENT))
		{
			propagateParent(st, pos, result);
		}
		if (GpuLodSection.hasFlag(result, GpuLodSection.FLAG_APPLY_TO_CHILDREN))
		{
			scheduleChildPhase(st, pos, result);
		}
		st.busy.remove(Long.valueOf(pos));
	}

	private static void propagateParent(LevelState st, long childPos, int[] childWords)
	{
		long parentPos = DhSectionPos.getParentPos(childPos);
		int parentDetail = DhSectionPos.getDetailLevel(parentPos) - DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL;
		if (parentDetail > MAX_REL_DETAIL)
		{
			return;
		}
		if (st.busy.putIfAbsent(Long.valueOf(parentPos), Boolean.TRUE) != null)
		{
			// Coalesce updates while the parent is busy instead of spinning on retries.
			ConcurrentLinkedQueue<Long> queue = st.pendingParentChildren.computeIfAbsent(Long.valueOf(parentPos), k -> new ConcurrentLinkedQueue<>());
			if (!queue.contains(Long.valueOf(childPos))) { queue.add(Long.valueOf(childPos)); }
			return;
		}
		try
		{
			int[] parentExisting = st.store.get(parentPos);
			GpuLodUpdaterPlanner.Plan plan = GpuLodUpdaterPlanner.planParent(parentExisting, childWords, worldCompressionMode());
			waitForGpuQueue();
			RawVkGpuWorldgen.submit(RawVkGpuWorldgen.parentJob(parentExisting, childWords,
					plan.meta, plan.seedWords, plan.height,
					result -> schedule(() -> finishParent(st, parentPos, parentExisting, plan.offsetX, plan.offsetZ, result))));
		}
		catch (Throwable t)
		{
			st.busy.remove(Long.valueOf(parentPos));
			st.failed.incrementAndGet();
			LOGGER.warn("[rawvk] GPU worldgen parent plan failed " + DhSectionPos.toString(parentPos) + ": " + t, t);
			drainPendingParent(st, parentPos);
		}
	}

	private static void drainPendingParent(LevelState st, long parentPos)
	{
		ConcurrentLinkedQueue<Long> queue = st.pendingParentChildren.get(Long.valueOf(parentPos));
		if (queue == null) { return; }
		Long childPos = queue.poll();
		if (childPos == null)
		{
			st.pendingParentChildren.remove(Long.valueOf(parentPos), queue);
			return;
		}
		int[] childWords = st.store.get(childPos.longValue());
		if (childWords == null)
		{
			schedule(() -> drainPendingParent(st, parentPos));
			return;
		}
		propagateParent(st, childPos.longValue(), childWords);
	}

	private static void finishParent(LevelState st, long parentPos, int[] oldParent, int offX, int offZ, int[] newParent)
	{
		if (newParent == null)
		{
			st.busy.remove(Long.valueOf(parentPos));
			st.failed.incrementAndGet();
			drainPendingParent(st, parentPos);
			return;
		}
		try
		{
			boolean changed = GpuLodUpdaterPlanner.parentDataChanged(oldParent, newParent, offX, offZ);
			if (changed)
			{
				int parentDetail = GpuLodSection.detail(newParent);
				int flags = newParent[GpuLodSection.H_FLAGS] & ~GpuLodSection.FLAG_REGENERATE_LEAF;
				if (parentDetail < MAX_REL_DETAIL) { flags |= GpuLodSection.FLAG_APPLY_TO_PARENT; }
				else { flags &= ~GpuLodSection.FLAG_APPLY_TO_PARENT; }
				newParent[GpuLodSection.H_FLAGS] = flags;
				st.store.save(newParent, dataCompressionMode());
				st.parentBuilt.incrementAndGet();
				reloadPos(st.level, parentPos);
				if ((flags & GpuLodSection.FLAG_APPLY_TO_PARENT) != 0)
				{
					propagateParent(st, parentPos, newParent);
				}
				if ((flags & GpuLodSection.FLAG_APPLY_TO_CHILDREN) != 0)
				{
					scheduleChildPhase(st, parentPos, newParent);
				}
			}
		}
		catch (Throwable t)
		{
			st.failed.incrementAndGet();
			LOGGER.warn("[rawvk] GPU worldgen parent save failed " + DhSectionPos.toString(parentPos) + ": " + t, t);
		}
		st.busy.remove(Long.valueOf(parentPos));
		drainPendingParent(st, parentPos);
	}

	private static void scheduleChildPhase(LevelState st, long parentPos, int[] parentWords)
	{
		schedule(() ->
		{
			try
			{
				clearFlagAndSave(st, parentPos, GpuLodSection.FLAG_APPLY_TO_CHILDREN);
				int parentDetail = GpuLodSection.detail(parentWords);
				if (parentDetail >= MAX_DOWNSAMPLE_REL_DETAIL)
				{
					return;
				}
				for (int ci = 0; ci < 4; ci++)
				{
					startChildUpdate(st, parentPos, parentWords, ci);
				}
			}
			catch (Throwable t)
			{
				st.failed.incrementAndGet();
				LOGGER.warn("[rawvk] GPU worldgen child phase failed " + DhSectionPos.toString(parentPos) + ": " + t, t);
			}
		});
	}

	private static void startChildUpdate(LevelState st, long parentPos, int[] parentWords, int childIndex)
	{
		long childPos = DhSectionPos.getChildByIndex(parentPos, childIndex);
		if (st.busy.putIfAbsent(Long.valueOf(childPos), Boolean.TRUE) != null)
		{
			retry(() -> startChildUpdate(st, parentPos, parentWords, childIndex));
			return;
		}
		try
		{
			int[] existingChild = st.store.get(childPos);
			GpuLodUpdaterPlanner.Plan plan = GpuLodUpdaterPlanner.planChild(existingChild, parentWords, childIndex, worldCompressionMode());
			waitForGpuQueue();
			RawVkGpuWorldgen.submit(RawVkGpuWorldgen.childJob(parentWords, existingChild,
					plan.meta, plan.seedWords, plan.height,
					result -> schedule(() -> finishChild(st, childPos, plan.anyEmptyChild, result))));
		}
		catch (Throwable t)
		{
			st.busy.remove(Long.valueOf(childPos));
			st.failed.incrementAndGet();
			LOGGER.warn("[rawvk] GPU worldgen child plan failed " + DhSectionPos.toString(childPos) + ": " + t, t);
		}
	}

	private static void finishChild(LevelState st, long childPos, boolean dataChanged, int[] result)
	{
		if (result == null)
		{
			st.busy.remove(Long.valueOf(childPos));
			st.failed.incrementAndGet();
			return;
		}
		try
		{
			if (dataChanged)
			{
				int childDetail = GpuLodSection.detail(result);
				int flags = result[GpuLodSection.H_FLAGS] & ~(GpuLodSection.FLAG_APPLY_TO_CHILDREN | GpuLodSection.FLAG_REGENERATE_LEAF);
				if (childDetail > 0) { flags |= GpuLodSection.FLAG_APPLY_TO_CHILDREN; }
				else { flags |= GpuLodSection.FLAG_REGENERATE_LEAF; }
				result[GpuLodSection.H_FLAGS] = flags;
				st.store.save(result, dataCompressionMode());
				st.childBuilt.incrementAndGet();
				reloadPos(st.level, childPos);
				if ((flags & GpuLodSection.FLAG_APPLY_TO_CHILDREN) != 0)
				{
					scheduleChildPhase(st, childPos, result);
				}
			}
		}
		catch (Throwable t)
		{
			st.failed.incrementAndGet();
			LOGGER.warn("[rawvk] GPU worldgen child save failed " + DhSectionPos.toString(childPos) + ": " + t, t);
		}
		st.busy.remove(Long.valueOf(childPos));
	}

	private static void clearFlagAndSave(LevelState st, long pos, int flag)
	{
		int[] words = st.store.get(pos);
		if (words == null || !GpuLodSection.hasFlag(words, flag))
		{
			return;
		}
		int[] copy = words.clone();
		GpuLodSection.setFlag(copy, flag, false);
		try
		{
			st.store.save(copy, dataCompressionMode());
		}
		catch (Exception e)
		{
			LOGGER.warn("[rawvk] GPU worldgen flag save failed " + DhSectionPos.toString(pos) + ": " + e, e);
		}
	}

	private static void saveChunkHashes(LevelState st, long pos, int changedMask, int[] hashes)
	{
		if (Config.Common.LodBuilding.disableUnchangedChunkCheck.get())
		{
			return;
		}
		if (!(st.level instanceof AbstractDhLevel dhLevel) || dhLevel.chunkHashRepo == null)
		{
			return;
		}
		int sectionX = DhSectionPos.getX(pos);
		int sectionZ = DhSectionPos.getZ(pos);
		for (int slot = 0; slot < 16; slot++)
		{
			if ((changedMask & (1 << slot)) == 0) { continue; }
			int chunkX = sectionX * 4 + (slot & 3);
			int chunkZ = sectionZ * 4 + (slot >> 2);
			try
			{
				dhLevel.chunkHashRepo.save(new ChunkHashDTO(new DhChunkPos(chunkX, chunkZ), hashes[slot]));
			}
			catch (Throwable t)
			{
				LOGGER.warn("[rawvk] GPU worldgen chunk hash save failed: " + t, t);
			}
		}
	}

	private static void reloadPos(IDhLevel level, long pos)
	{
		if (level instanceof DhClientServerLevel clientServerLevel)
		{
			clientServerLevel.clientside.reloadPos(pos);
		}
		else if (level instanceof DhClientLevel clientLevel)
		{
			clientLevel.clientside.reloadPos(pos);
		}
	}

	private static int worldCompressionMode()
	{
		return Config.Common.LodBuilding.worldCompression.get().value;
	}

	private static EDhApiDataCompressionMode dataCompressionMode()
	{
		return Config.Common.LodBuilding.dataCompression.get();
	}

	private static void waitForGpuQueue()
	{
		while (RawVkGpuWorldgen.queuedJobs() >= MAX_QUEUED_GPU_JOBS)
		{
			try { Thread.sleep(2L); }
			catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
		}
	}

	private static void schedule(Runnable task)
	{
		TASKS.add(task);
		synchronized (WAKE_LOCK) { WAKE_LOCK.notifyAll(); }
	}

	private static void scheduleDelayed(Runnable task, long delayNanos)
	{
		RETRY.add(new DelayedTask(delayNanos, task));
		synchronized (WAKE_LOCK) { WAKE_LOCK.notifyAll(); }
	}

	private static void retry(Runnable task)
	{
		scheduleDelayed(task, RETRY_DELAY_NANOS);
	}

	private static void workerLoop()
	{
		long lastStats = System.nanoTime();
		for (;;)
		{
			Runnable task = TASKS.poll();
			if (task == null)
			{
				task = RETRY.poll();
			}
			if (task == null)
			{
				synchronized (WAKE_LOCK)
				{
					task = TASKS.poll();
					if (task == null)
					{
						task = RETRY.poll();
						if (task == null)
						{
							try { WAKE_LOCK.wait(5L); }
							catch (InterruptedException e) { return; }
							long now = System.nanoTime();
							if (now - lastStats > 15_000_000_000L)
							{
								lastStats = now;
								logStats();
							}
							continue;
						}
					}
				}
			}
			try { task.run(); }
			catch (Throwable t)
			{
				LOGGER.warn("[rawvk] GPU worldgen worker task failed: " + t, t);
			}
		}
	}

	public static void logStats()
	{
		for (LevelState st : LEVELS.values())
		{
			if (st.leafBuilt.get() == 0L && st.parentBuilt.get() == 0L && st.childBuilt.get() == 0L
					&& st.failed.get() == 0L && st.droppedFull.get() == 0L)
			{
				continue;
			}
			LOGGER.info("[rawvk] GPU worldgen stats: " + statsString(st));
		}
	}

	public static String statsString(LevelState st)
	{
		return "leaf=" + st.leafBuilt.get() + " parent=" + st.parentBuilt.get() + " child=" + st.childBuilt.get()
				+ " failed=" + st.failed.get() + " droppedFull=" + st.droppedFull.get()
				+ " extractFailed=" + st.extractFailed.get()
				+ " pendingBytes=" + PENDING_PAYLOAD_BYTES.get() + " " + RawVkGpuWorldgen.statsString();
	}
}
