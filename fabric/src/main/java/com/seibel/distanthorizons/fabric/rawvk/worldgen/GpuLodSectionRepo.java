package com.seibel.distanthorizons.fabric.rawvk.worldgen;

import com.seibel.distanthorizons.api.enums.config.EDhApiDataCompressionMode;
import java.io.File;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/** Compact GPU-friendly section table (GLS1 blob + metadata) backed by SQLite. */
public final class GpuLodSectionRepo implements AutoCloseable
{
	public static final int FORMAT_VERSION = 1;
	public static final String TABLE_NAME = "GpuLodSection";

	public static final class LoadedSection
	{
		public final int[] words;
		public final int dataChecksum;
		public final int generationStep;
		public final byte compressionModeValue;
		public final int blobBytes;
		public final boolean applyToParent;
		public final boolean applyToChildren;
		public final boolean regenerateLeaf;
		public final long createdUnixDateTime;
		public final long lastModifiedUnixDateTime;

		LoadedSection(int[] words, int dataChecksum, int generationStep, byte compressionModeValue,
				int blobBytes, boolean applyToParent, boolean applyToChildren, boolean regenerateLeaf,
				long createdUnixDateTime, long lastModifiedUnixDateTime)
		{
			this.words = words;
			this.dataChecksum = dataChecksum;
			this.generationStep = generationStep;
			this.compressionModeValue = compressionModeValue;
			this.blobBytes = blobBytes;
			this.applyToParent = applyToParent;
			this.applyToChildren = applyToChildren;
			this.regenerateLeaf = regenerateLeaf;
			this.createdUnixDateTime = createdUnixDateTime;
			this.lastModifiedUnixDateTime = lastModifiedUnixDateTime;
		}
	}

	private final Connection connection;
	private final Object lock = new Object();

	public GpuLodSectionRepo(File databaseFile) throws SQLException, IOException
	{
		try
		{
			Class.forName("org.sqlite.JDBC");
		}
		catch (ClassNotFoundException e)
		{
			throw new IOException("sqlite JDBC driver missing", e);
		}
		File parent = databaseFile.getAbsoluteFile().getParentFile();
		if (parent != null && !parent.exists() && !parent.mkdirs())
		{
			throw new IOException("unable to create DB parent folder " + parent);
		}
		this.connection = DriverManager.getConnection("jdbc:sqlite:" + databaseFile.getAbsolutePath());
		synchronized (this.lock)
		{
			try (Statement st = this.connection.createStatement())
			{
				st.execute("PRAGMA busy_timeout=5000");
				st.execute("PRAGMA journal_mode=WAL");
				st.execute("PRAGMA synchronous=NORMAL");
				st.execute("CREATE TABLE IF NOT EXISTS " + TABLE_NAME + " (\n"
						+ " DetailLevel TINYINT NOT NULL,\n"
						+ " PosX INT NOT NULL,\n"
						+ " PosZ INT NOT NULL,\n"
						+ " FormatVersion TINYINT NOT NULL,\n"
						+ " MinY INT NOT NULL,\n"
						+ " Height INT NOT NULL,\n"
						+ " DataChecksum INT NOT NULL,\n"
						+ " GenerationStep TINYINT NOT NULL,\n"
						+ " CompressionMode TINYINT NOT NULL,\n"
						+ " Data BLOB NOT NULL,\n"
						+ " ApplyToParent BIT NOT NULL,\n"
						+ " ApplyToChildren BIT NOT NULL,\n"
						+ " Regenerate BIT NOT NULL,\n"
						+ " LastModifiedUnixDateTime BIGINT NOT NULL,\n"
						+ " CreatedUnixDateTime BIGINT NOT NULL,\n"
						+ " PRIMARY KEY (DetailLevel, PosX, PosZ, FormatVersion))");
			}
		}
	}

	/** Saves/updates one GLS1 section and returns the compressed blob size in bytes. */
	public int save(int[] words, EDhApiDataCompressionMode mode) throws SQLException, IOException
	{
		if (!GpuLodSection.isSection(words))
		{
			throw new IOException("not a GpuLodSection v1 word array");
		}
		byte[] blob = GpuLodSectionBlob.encode(words, mode);
		int detail = GpuLodSection.detail(words);
		int posX = GpuLodSection.sectionX(words);
		int posZ = GpuLodSection.sectionZ(words);
		int minY = GpuLodSection.minY(words);
		int height = GpuLodSection.height(words);
		int checksum = GpuLodSectionBlob.hash(words);
		int generationStep = GpuLodSection.genStep(words) & 0xFF;
		byte applyParent = (byte) (GpuLodSection.hasFlag(words, GpuLodSection.FLAG_APPLY_TO_PARENT) ? 1 : 0);
		byte applyChildren = (byte) (GpuLodSection.hasFlag(words, GpuLodSection.FLAG_APPLY_TO_CHILDREN) ? 1 : 0);
		byte regenerate = (byte) (GpuLodSection.hasFlag(words, GpuLodSection.FLAG_REGENERATE_LEAF) ? 1 : 0);
		long now = System.currentTimeMillis();
		synchronized (this.lock)
		{
			String sql = "INSERT INTO " + TABLE_NAME + " (DetailLevel, PosX, PosZ, FormatVersion, MinY, Height, "
					+ "DataChecksum, GenerationStep, CompressionMode, Data, ApplyToParent, ApplyToChildren, Regenerate, "
					+ "LastModifiedUnixDateTime, CreatedUnixDateTime) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
					+ "ON CONFLICT(DetailLevel, PosX, PosZ, FormatVersion) DO UPDATE SET "
					+ "MinY=excluded.MinY, Height=excluded.Height, DataChecksum=excluded.DataChecksum, "
					+ "GenerationStep=excluded.GenerationStep, CompressionMode=excluded.CompressionMode, Data=excluded.Data, "
					+ "ApplyToParent=excluded.ApplyToParent, ApplyToChildren=excluded.ApplyToChildren, Regenerate=excluded.Regenerate, "
					+ "LastModifiedUnixDateTime=excluded.LastModifiedUnixDateTime";
			try (PreparedStatement ps = this.connection.prepareStatement(sql))
			{
				int i = 1;
				ps.setInt(i++, detail);
				ps.setInt(i++, posX);
				ps.setInt(i++, posZ);
				ps.setInt(i++, FORMAT_VERSION);
				ps.setInt(i++, minY);
				ps.setInt(i++, height);
				ps.setInt(i++, checksum);
				ps.setInt(i++, generationStep);
				ps.setInt(i++, mode.value & 0xFF);
				ps.setBytes(i++, blob);
				ps.setInt(i++, applyParent);
				ps.setInt(i++, applyChildren);
				ps.setInt(i++, regenerate);
				ps.setLong(i++, now);
				ps.setLong(i++, now);
				ps.executeUpdate();
			}
		}
		return blob.length;
	}

	public int[] load(int detail, int posX, int posZ) throws SQLException, IOException
	{
		return this.loadRecord(detail, posX, posZ).words;
	}

	public LoadedSection loadRecord(int detail, int posX, int posZ) throws SQLException, IOException
	{
		byte compressionValue;
		byte[] blob;
		int expectedChecksum;
		int minY;
		int height;
		byte generationStep;
		int applyParent;
		int applyChildren;
		int regenerate;
		long created;
		long modified;
		synchronized (this.lock)
		{
			String sql = "SELECT FormatVersion, MinY, Height, DataChecksum, GenerationStep, CompressionMode, Data, "
					+ "ApplyToParent, ApplyToChildren, Regenerate, LastModifiedUnixDateTime, CreatedUnixDateTime "
					+ "FROM " + TABLE_NAME + " WHERE DetailLevel=? AND PosX=? AND PosZ=? AND FormatVersion=?";
			try (PreparedStatement ps = this.connection.prepareStatement(sql))
			{
				ps.setInt(1, detail);
				ps.setInt(2, posX);
				ps.setInt(3, posZ);
				ps.setInt(4, FORMAT_VERSION);
				try (ResultSet rs = ps.executeQuery())
				{
					if (!rs.next())
					{
						return null;
					}
					compressionValue = rs.getByte("CompressionMode");
					blob = rs.getBytes("Data");
					expectedChecksum = rs.getInt("DataChecksum");
					minY = rs.getInt("MinY");
					height = rs.getInt("Height");
					generationStep = rs.getByte("GenerationStep");
					applyParent = rs.getInt("ApplyToParent");
					applyChildren = rs.getInt("ApplyToChildren");
					regenerate = rs.getInt("Regenerate");
					created = rs.getLong("CreatedUnixDateTime");
					modified = rs.getLong("LastModifiedUnixDateTime");
				}
			}
		}
		// Decompress and validate outside the DB lock so worker threads can load in parallel.
		EDhApiDataCompressionMode mode = compressionModeFromValue(compressionValue);
		if (mode == null)
		{
			throw new IOException("unknown compression mode value " + (compressionValue & 0xFF));
		}
		int[] words = GpuLodSectionBlob.decode(blob, mode);
		if (GpuLodSectionBlob.hash(words) != expectedChecksum)
		{
			throw new IOException("GpuLodSection checksum mismatch");
		}
		if (GpuLodSection.detail(words) != detail || GpuLodSection.sectionX(words) != posX
				|| GpuLodSection.sectionZ(words) != posZ
				|| GpuLodSection.minY(words) != minY
				|| GpuLodSection.height(words) != height)
		{
			throw new IOException("GpuLodSection row key/header mismatch");
		}
		return new LoadedSection(words, expectedChecksum, Byte.toUnsignedInt(generationStep),
				compressionValue, blob.length,
				applyParent != 0, applyChildren != 0, regenerate != 0, created, modified);
	}

	public int count() throws SQLException
	{
		synchronized (this.lock)
		{
			try (Statement st = this.connection.createStatement();
					ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + TABLE_NAME))
			{
				return rs.next() ? rs.getInt(1) : 0;
			}
		}
	}

	private static EDhApiDataCompressionMode compressionModeFromValue(byte value)
	{
		for (EDhApiDataCompressionMode mode : EDhApiDataCompressionMode.values())
		{
			if (mode.value == value)
			{
				return mode;
			}
		}
		return null;
	}

	@Override
	public void close() throws SQLException
	{
		synchronized (this.lock)
		{
			this.connection.close();
		}
	}
}
