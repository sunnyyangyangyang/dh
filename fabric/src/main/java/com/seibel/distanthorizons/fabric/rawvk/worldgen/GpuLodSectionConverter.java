package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import com.seibel.distanthorizons.api.enums.config.EDhApiDataCompressionMode;
import com.seibel.distanthorizons.core.dataObjects.fullData.sources.FullDataSourceV2;
import com.seibel.distanthorizons.core.file.fullDatafile.V2.FullDataSourceProviderV2;
import com.seibel.distanthorizons.core.level.IDhLevel;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.wrapperInterfaces.world.ILevelWrapper;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Offline/test-world conversion: encodes existing FullDataSourceV2 sections into the
 * GLS1 store (GpuLodSections.sqlite next to the FullData DB). No runtime path uses
 * this as a fallback; it only prepares test data for the GLS1-based rawvk pipeline.
 */
public final class GpuLodSectionConverter
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();

	private GpuLodSectionConverter() { }

	public static final class Stats
	{
		public final int total;
		public final int converted;
		public final int skippedEmpty;
		public final int failed;
		public final long bytes;
		public final double seconds;

		Stats(int total, int converted, int skippedEmpty, int failed, long bytes, double seconds)
		{
			this.total = total;
			this.converted = converted;
			this.skippedEmpty = skippedEmpty;
			this.failed = failed;
			this.bytes = bytes;
			this.seconds = seconds;
		}
	}

	public static Stats convertAll(IDhLevel level, ILevelWrapper levelWrapper, EDhApiDataCompressionMode mode, int threads)
	{
		return convertAll(level, levelWrapper, mode, threads, 0);
	}

	public static Stats convertAll(IDhLevel level, ILevelWrapper levelWrapper, EDhApiDataCompressionMode mode, int threads, int limit)
	{
		long start = System.nanoTime();
		FullDataSourceProviderV2 provider = level.getFullDataProvider();
		LongArrayList positions = provider.repo.getAllPositions();
		GpuLodSectionStore store = GpuLodSectionStore.forLevel(level);
		int total = limit > 0 ? Math.min(limit, positions.size()) : positions.size();
		int threadCount = Math.max(1, Math.min(threads, Runtime.getRuntime().availableProcessors()));
		LOGGER.info("[rawvk] GLS1 convert start: rows=" + total + " threads=" + threadCount
				+ " mode=" + mode + " db=" + store.databaseFile());
		AtomicInteger next = new AtomicInteger();
		AtomicLong converted = new AtomicLong();
		AtomicLong skipped = new AtomicLong();
		AtomicLong failed = new AtomicLong();
		AtomicLong bytes = new AtomicLong();
		AtomicLong lastLog = new AtomicLong(start);
		ExecutorService pool = Executors.newFixedThreadPool(threadCount, r -> {
			Thread t = new Thread(r, "rawvk-gls1-convert");
			t.setDaemon(true);
			return t;
		});
		ArrayList<Future<?>> futures = new ArrayList<>();
		for (int ti = 0; ti < threadCount; ti++)
		{
			futures.add(pool.submit(() ->
			{
				for (;;)
				{
					int index = next.getAndIncrement();
					if (index >= total)
					{
						return;
					}
					long pos = positions.getLong(index);
					try (FullDataSourceV2 ds = provider.get(pos))
					{
						if (ds == null || ds.isEmpty || ds.mapping.isEmpty())
						{
							skipped.incrementAndGet();
							continue;
						}
						int[] words = GpuLodSectionEncoder.encode(ds, levelWrapper);
						bytes.addAndGet(store.save(words, mode));
						converted.incrementAndGet();
					}
					catch (Throwable t)
					{
						long n = failed.incrementAndGet();
						if (n <= 5)
						{
							LOGGER.warn("[rawvk] GLS1 convert failed pos=" + pos + ": " + t, t);
						}
					}
					long now = System.nanoTime();
					if (now - lastLog.get() > 10_000_000_000L && lastLog.compareAndSet(lastLog.get(), now))
					{
						LOGGER.info("[rawvk] GLS1 convert progress: " + (converted.get() + skipped.get() + failed.get())
								+ "/" + total + " converted=" + converted.get() + " skipped=" + skipped.get()
								+ " failed=" + failed.get());
					}
				}
			}));
		}
		for (Future<?> future : futures)
		{
			try { future.get(); } catch (Exception e) { LOGGER.warn("[rawvk] GLS1 convert worker error: " + e, e); }
		}
		pool.shutdown();
		double seconds = (System.nanoTime() - start) / 1_000_000_000.0;
		Stats stats = new Stats(total, (int) converted.get(), (int) skipped.get(), (int) failed.get(), bytes.get(), seconds);
		LOGGER.info("[rawvk] GLS1 convert complete: rows=" + stats.total + " converted=" + stats.converted
				+ " skippedEmpty=" + stats.skippedEmpty + " failed=" + stats.failed
				+ " bytes=" + stats.bytes + " seconds=" + String.format(java.util.Locale.ROOT, "%.1f", stats.seconds));
		return stats;
	}
}
