package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import com.seibel.distanthorizons.api.enums.config.EDhApiDataCompressionMode;
import com.seibel.distanthorizons.core.level.IDhLevel;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.pos.DhSectionPos;
import java.io.File;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Shared GLS1 section store: SQLite repo (sibling file next to the level's FullData DB)
 * plus a byte-bounded LRU cache of decoded GLS1 word arrays. Returned arrays are shared
 * and must be treated as read-only.
 */
public final class GpuLodSectionStore
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	public static final String DB_FILE_NAME = "GpuLodSections.sqlite";
	private static final long CACHE_BUDGET_BYTES = 160L * 1024 * 1024L;
	private static final ConcurrentHashMap<String, GpuLodSectionStore> STORES = new ConcurrentHashMap<>();

	private final File databaseFile;
	private final GpuLodSectionRepo repo;
	private final LinkedHashMap<Long, int[]> cache = new LinkedHashMap<>(256, 0.75f, true);
	private long cachedBytes = 0L;
	private long loadCount = 0L;
	private long cacheHitCount = 0L;
	private long saveCount = 0L;
	private long saveBytes = 0L;
	private long saveNanos = 0L;

	private GpuLodSectionStore(File databaseFile, GpuLodSectionRepo repo)
	{
		this.databaseFile = databaseFile;
		this.repo = repo;
	}

	public static File dbFileForLevel(IDhLevel level)
	{
		File fullDataFile = level.getFullDataProvider().repo.databaseFile;
		File parent = fullDataFile == null ? null : fullDataFile.getParentFile();
		if (parent == null)
		{
			throw new IllegalStateException("level '" + level.getLevelWrapper() + "' has no FullData DB file");
		}
		return new File(parent, DB_FILE_NAME);
	}

	public static GpuLodSectionStore forLevel(IDhLevel level)
	{
		return forFile(dbFileForLevel(level));
	}

	public static GpuLodSectionStore forFile(File databaseFile)
	{
		File absolute = databaseFile.getAbsoluteFile();
		String key = absolute.getPath();
		synchronized (STORES)
		{
			GpuLodSectionStore existing = STORES.get(key);
			if (existing != null)
			{
				return existing;
			}
			try
			{
				GpuLodSectionStore created = new GpuLodSectionStore(absolute, new GpuLodSectionRepo(absolute));
				STORES.put(key, created);
				return created;
			}
			catch (Exception e)
			{
				throw new IllegalStateException("unable to open GpuLodSection DB " + absolute, e);
			}
		}
	}

	public File databaseFile() { return this.databaseFile; }

	/** GLS1 words key in canonical DhSectionPos encoding (absolute detail = 6 + GLS1 detail). */
	public static long posOf(int[] words)
	{
		int absDetail = DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + GpuLodSection.detail(words);
		return DhSectionPos.encode((byte) absDetail, GpuLodSection.sectionX(words), GpuLodSection.sectionZ(words));
	}

	public static long posOf(int detail, int sectionX, int sectionZ)
	{
		return DhSectionPos.encode((byte) (DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL + detail), sectionX, sectionZ);
	}

	/** Cache/DB lookup by canonical DhSectionPos. Returns shared read-only words or null. */
	public int[] get(long pos)
	{
		int absDetail = DhSectionPos.getDetailLevel(pos);
		if (absDetail < DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL)
		{
			return null;
		}
		synchronized (this.cache)
		{
			int[] hit = this.cache.get(Long.valueOf(pos));
			if (hit != null)
			{
				this.cacheHitCount++;
				return hit;
			}
		}
		int detail = absDetail - DhSectionPos.SECTION_MINIMUM_DETAIL_LEVEL;
		int x = DhSectionPos.getX(pos);
		int z = DhSectionPos.getZ(pos);
		int[] words;
		try
		{
			GpuLodSectionRepo.LoadedSection loaded = this.repo.loadRecord(detail, x, z);
			if (loaded == null)
			{
				return null;
			}
			words = loaded.words;
		}
		catch (Exception e)
		{
			LOGGER.warn("[rawvk] GLS1 load failed detail=" + detail + " pos=" + x + "," + z + ": " + e);
			return null;
		}
		synchronized (this.cache)
		{
			this.loadCount++;
			this.putLocked(pos, words);
		}
		return words;
	}

	public int[] get(int detail, int sectionX, int sectionZ)
	{
		return this.get(posOf(detail, sectionX, sectionZ));
	}

	/** Stores words in the cache only (no DB write). */
	public void put(int[] words)
	{
		if (!GpuLodSection.isSection(words))
		{
			throw new IllegalArgumentException("not a GLS1 section");
		}
		synchronized (this.cache)
		{
			this.putLocked(posOf(words), words);
		}
	}

	/** Saves to SQLite and cache; returns compressed blob size in bytes. */
	public int save(int[] words, EDhApiDataCompressionMode mode) throws Exception
	{
		long start = System.nanoTime();
		int bytes = this.repo.save(words, mode);
		long elapsed = System.nanoTime() - start;
		synchronized (this.cache)
		{
			this.saveCount++;
			this.saveBytes += bytes;
			this.saveNanos += elapsed;
			this.putLocked(posOf(words), words);
		}
		return bytes;
	}

	public void invalidate(long pos)
	{
		synchronized (this.cache)
		{
			int[] old = this.cache.remove(Long.valueOf(pos));
			if (old != null)
			{
				this.cachedBytes -= (long) old.length * 4L;
			}
		}
	}

	public void clearCache()
	{
		synchronized (this.cache)
		{
			this.cache.clear();
			this.cachedBytes = 0L;
		}
	}

	private void putLocked(long pos, int[] words)
	{
		int[] old = this.cache.put(Long.valueOf(pos), words);
		if (old != null)
		{
			this.cachedBytes -= (long) old.length * 4L;
		}
		this.cachedBytes += (long) words.length * 4L;
		if (this.cachedBytes <= CACHE_BUDGET_BYTES)
		{
			return;
		}
		Iterator<Map.Entry<Long, int[]>> it = this.cache.entrySet().iterator();
		while (this.cachedBytes > CACHE_BUDGET_BYTES && it.hasNext())
		{
			Map.Entry<Long, int[]> entry = it.next();
			if (entry.getValue() == words)
			{
				continue;
			}
			this.cachedBytes -= (long) entry.getValue().length * 4L;
			it.remove();
		}
	}

	public int cachedCount()
	{
		synchronized (this.cache) { return this.cache.size(); }
	}
	public int cachedWords()
	{
		synchronized (this.cache) { return (int) (this.cachedBytes / 4L); }
	}
	public long loadCount() { return this.loadCount; }
	public long cacheHitCount() { return this.cacheHitCount; }
	public long saveCount() { return this.saveCount; }
	public long saveBytes() { return this.saveBytes; }
	public long saveNanos() { return this.saveNanos; }
	public int rowCount()
	{
		try { return this.repo.count(); }
		catch (Exception e) { return -1; }
	}

	public String statsString()
	{
		double saveMs = this.saveCount == 0 ? 0.0 : this.saveNanos / 1_000_000.0 / this.saveCount;
		return "cached=" + this.cachedCount() + "(" + (this.cachedWords() * 4L / 1024L) + "KB)"
				+ " hits=" + this.cacheHitCount + " loads=" + this.loadCount
				+ " saves=" + this.saveCount + " avgSaveMs=" + String.format(java.util.Locale.ROOT, "%.2f", saveMs);
	}
}
