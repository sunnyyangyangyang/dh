package com.seibel.distanthorizons.fabric.rawvk;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.seibel.distanthorizons.common.render.blaze.BlazeDhMetaRenderer;
import com.seibel.distanthorizons.common.render.blaze.wrappers.texture.BlazeTextureWrapper;
import com.seibel.distanthorizons.core.logging.DhLogger;
import com.seibel.distanthorizons.core.logging.DhLoggerBuilder;
import com.seibel.distanthorizons.core.render.CameraZoom;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import net.minecraft.client.gui.screens.PauseScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.util.Util;

/**
 * Debug-only readback of the DH color + depth textures (plus a full MC screenshot).
 * Triggered by {@code <gameDir>/rawvk.trigger}, or automatically via -Drawvk.dumpAt=N.
 * Also hosts the optional camera/time lock (-Drawvk.lockView) used for Blaze-vs-raw parity runs.
 */
public final class RawVkDebugDump
{
	private static final DhLogger LOGGER = new DhLoggerBuilder().build();
	private static volatile boolean dumping = false;
	/** -Drawvk.dumpAt=N: dump after N active frames (auto mode); -1 disables */
	private static final int DUMP_AT = Integer.getInteger("rawvk.dumpAt", -1);
	private static final boolean AUTO_EXIT = Boolean.getBoolean("rawvk.autoExit");
 	/** opt-in: poll <gameDir>/rawvk.trigger each frame (default off to keep normal frames syscall-free) */
	private static final boolean TRIGGER_FILE = Boolean.getBoolean("rawvk.triggerFile");
	private static final boolean FLIGHT_DEBUG = Boolean.getBoolean("rawvk.flightDebug");
	private static final boolean LOCK_VIEW = Boolean.getBoolean("rawvk.lockView");
	private static final float LOCK_YAW = Float.parseFloat(System.getProperty("rawvk.lockYaw", "0"));
	private static final float LOCK_PITCH = Float.parseFloat(System.getProperty("rawvk.lockPitch", "15"));
	/** optional fixed camera position "x,y,z" for parity runs (-Drawvk.lockPos=...) */
	private static final double[] LOCK_POS = parseLockPos(System.getProperty("rawvk.lockPos"));
	/** optional forward flight speed in blocks per client tick (-Drawvk.lockFlySpeed=...), for moving-load tests */
	private static final double LOCK_FLY_SPEED = Double.parseDouble(System.getProperty("rawvk.lockFlySpeed", "0"));
	/** -Drawvk.lockSpyglass=true: hold a spyglass while the view is locked (zoom tests) */
	private static final boolean LOCK_SPYGLASS = Boolean.getBoolean("rawvk.lockSpyglass");
	private static boolean lockSpyglassGiven = false;
	private static boolean lockSpyglassActiveLogged = false;
	private static int flyTicks = 0;
	/** optional fixed time of day for parity runs (-Drawvk.lockTime=6000); disabled when unset */
	private static final String LOCK_TIME_PROP = System.getProperty("rawvk.lockTime");
	private static final long LOCK_TIME = LOCK_TIME_PROP != null ? Long.parseLong(LOCK_TIME_PROP) : Long.MIN_VALUE;
	/** optional fixed weather for parity runs (-Drawvk.lockWeather=clear|rain|thunder); disabled when unset */
	private static final String LOCK_WEATHER = System.getProperty("rawvk.lockWeather");
	private static boolean lockWeatherFailedLogged = false;
	private static int activeFrames = 0;
	private static boolean dumpRequested = false;
	private static int framesSinceDump = 0;
	private static boolean lockHasPos = false;
	private static double lockX;
	private static double lockY;
	private static double lockZ;

	private RawVkDebugDump() { }

	private static double[] parseLockPos(String value)
	{
		if (value == null || value.isEmpty())
		{
			return null;
		}
		String[] parts = value.split(",");
		if (parts.length != 3)
		{
			throw new IllegalArgumentException("rawvk.lockPos must be x,y,z: " + value);
		}
		return new double[] { Double.parseDouble(parts[0]), Double.parseDouble(parts[1]), Double.parseDouble(parts[2]) };
	}

	/** Called at the end of Minecraft.tick(); only does work when -Drawvk.lockView is set. */
	public static void lockBeforeRender()
	{
		if (!LOCK_VIEW)
		{
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.gui.screen() instanceof PauseScreen)
		{
			mc.gui.setScreen(null);
		}
		LocalPlayer player = mc.player;
		// wait until the client player has been positioned by the server (avoid locking the initial 0,0,0)
		if (player == null || player.tickCount < 20)
		{
			return;
		}
		if (LOCK_TIME != Long.MIN_VALUE && mc.hasSingleplayerServer())
		{
			var server = mc.getSingleplayerServer();
			if (server != null)
			{
				server.execute(() ->
				{
					try
					{
						server.getCommands().performPrefixedCommand(
								server.createCommandSourceStack().withSuppressedOutput(), "time set " + LOCK_TIME);
					}
					catch (Throwable ignored) { }
				});
			}
		}
		if (LOCK_WEATHER != null && mc.hasSingleplayerServer())
		{
			var server = mc.getSingleplayerServer();
			if (server != null)
			{
				server.execute(() ->
				{
					try
					{
						server.getCommands().performPrefixedCommand(
								server.createCommandSourceStack().withSuppressedOutput(), "weather " + LOCK_WEATHER);
					}
					catch (Throwable t)
					{
						if (!lockWeatherFailedLogged)
						{
							lockWeatherFailedLogged = true;
							LOGGER.warn("[rawvk] lockWeather command failed: " + t.getMessage());
						}
					}
				});
			}
		}
		if (!lockHasPos)
		{
			if (LOCK_POS != null)
			{
				lockX = LOCK_POS[0];
				lockY = LOCK_POS[1];
				lockZ = LOCK_POS[2];
			}
			else
			{
				lockX = player.getX();
				lockY = player.getY();
				lockZ = player.getZ();
			}
			lockHasPos = true;
			LOGGER.info("[rawvk] lock view pos=" + lockX + "," + lockY + "," + lockZ
					+ " yaw=" + LOCK_YAW + " pitch=" + LOCK_PITCH
					+ (LOCK_FLY_SPEED != 0.0 ? " flySpeed=" + LOCK_FLY_SPEED + " blocks/tick" : ""));
		}
		if (LOCK_FLY_SPEED != 0.0)
		{
			double yawRad = Math.toRadians(LOCK_YAW);
			lockX += -Math.sin(yawRad) * LOCK_FLY_SPEED;
			lockZ += Math.cos(yawRad) * LOCK_FLY_SPEED;
			flyTicks++;
			if (flyTicks == 1 || flyTicks % 100 == 0)
			{
				LOGGER.info("[rawvk] lock flight tick=" + flyTicks + " pos=" + lockX + "," + lockY + "," + lockZ);
			}
		}
		player.setPos(lockX, lockY, lockZ);
		player.setDeltaMovement(0.0, 0.0, 0.0);
		player.setYRot(LOCK_YAW);
		player.setXRot(LOCK_PITCH);
		player.setYHeadRot(LOCK_YAW);
		if (LOCK_SPYGLASS)
		{
			if (!lockSpyglassGiven)
			{
				lockSpyglassGiven = true;
				if (mc.hasSingleplayerServer())
				{
					var server = mc.getSingleplayerServer();
					if (server != null)
					{
						server.execute(() ->
						{
							try
							{
								server.getCommands().performPrefixedCommand(
									server.createCommandSourceStack().withSuppressedOutput(),
									"item replace entity @a weapon.mainhand with minecraft:spyglass");
							}
							catch (Throwable ignored) { }
						});
					}
				}
			}
			if (player.getInventory().getSelectedItem().getItem() != Items.SPYGLASS)
			{
				player.getInventory().setSelectedItem(new ItemStack(Items.SPYGLASS));
			}
			// same as holding right click in-game
			mc.options.keyUse.setDown(true);
			if (!lockSpyglassActiveLogged && player.isScoping())
			{
				lockSpyglassActiveLogged = true;
				LOGGER.info("[rawvk] lock spyglass active");
			}
		}
	}

	public static void tick()
	{
		if (dumping)
		{
			return;
		}
		BlazeTextureWrapper colorWrapper = BlazeDhMetaRenderer.INSTANCE.dhColorTextureWrapper;
		if (colorWrapper == null || colorWrapper.isEmpty())
		{
			return;
		}
		if (DUMP_AT >= 0)
		{
			if (!dumpRequested)
			{
				if (++activeFrames < DUMP_AT)
				{
					return;
				}
				dumpRequested = true;
			}
			else
			{
				if (AUTO_EXIT && ++framesSinceDump >= 60)
				{
					framesSinceDump = Integer.MIN_VALUE;
					Minecraft mc = Minecraft.getInstance();
					mc.execute(mc::stop);
				}
				return;
			}
		}
		else
		{
 			if (!TRIGGER_FILE)
 			{
 				return;
 			}
			File trigger = new File(gameDir(), "rawvk.trigger");
			if (!trigger.isFile())
			{
				return;
			}
			if (!trigger.delete())
			{
				return;
			}
		}
		if (FLIGHT_DEBUG)
		{
				Minecraft debugMc = Minecraft.getInstance();
			LOGGER.info("[rawvk] flight debug camera fov=" + debugMc.options.fov().get()
				+ " scoping=" + (debugMc.player != null && debugMc.player.isScoping())
				+ " zoomMag=" + CameraZoom.INSTANCE.magnification);
			RawVkGpuTerrainRenderer.INSTANCE.dumpFlightDebug(new File(gameDir(), "rawvk-dump/flight-scene.txt").getPath());
			RawVkGpuTerrainRenderer.INSTANCE.requestFlightGpuDump(new File(gameDir(), "rawvk-dump/flight-gpu.txt").getPath());
		}
		if (!(colorWrapper.getTextureView() instanceof VulkanGpuTextureView colorView))
		{
			return;
		}
		VulkanGpuTexture colorTexture = colorView.texture();
		int width = colorWrapper.getWidth();
		int height = colorWrapper.getHeight();
		if (colorTexture == null || colorTexture.isClosed() || width <= 0 || height <= 0)
		{
			return;
		}
		dumping = true;
		try
		{
			dumpColorTexture(colorTexture, width, height);
			dumpDepthTexture(width, height);
			takeScreenshot();
			Util.ioPool().execute(() -> dumping = false);
		}
		catch (Throwable t)
		{
			LOGGER.error("[rawvk] debug dump failed", t);
			dumping = false;
		}
	}

	private static void dumpColorTexture(VulkanGpuTexture texture, int width, int height)
	{
		int blockSize = texture.getFormat().blockSize();
		GpuBuffer buffer = RenderSystem.getDevice().createBuffer(() -> "rawvk dump buffer", 9, (long)width * height * blockSize);
		RenderSystem.getDevice().createCommandEncoder().copyTextureToBuffer(
				texture, buffer, 0L, 0);
		RenderSystem.queueFencedTask(() -> {
			try (GpuBufferSlice.MappedView view = buffer.map(true, false))
			{
				ByteBuffer data = view.data();
				NativeImage image = new NativeImage(width, height, false);
				int magentaCount = 0;
				long sum = 0;
				for (int y = 0; y < height; y++)
				{
					for (int x = 0; x < width; x++)
					{
						int argb = data.getInt((x + y * width) * blockSize);
						int r = (argb >> 16) & 0xFF;
						int g = (argb >> 8) & 0xFF;
						int b = argb & 0xFF;
						if (r > 128 && g < 80 && b > 128)
						{
							magentaCount++;
						}
						sum += r + g + b;
						image.setPixelABGR(x, height - y - 1, argb | 0xFF000000);
					}
				}
				int total = width * height;
				LOGGER.info("[rawvk] dh color dump: " + width + "x" + height + " magentaPixels=" + magentaCount + "/" + total
						+ " meanRgb=" + Math.round(sum / (double)(total * 3) * 100.0) / 100.0);
				ByteBuffer raw = data.duplicate();
				byte[] rawBytes = new byte[raw.remaining()];
				raw.get(rawBytes);
				writeBytesAsync(rawBytes, new File(gameDir(), "rawvk-dump/dh-color.rgba"));
				writeAsync(image, new File(gameDir(), "rawvk-dump/dh-color.png"));
			}
			finally
			{
				buffer.close();
			}
		});
	}

	private static void dumpDepthTexture(int width, int height)
	{
		BlazeTextureWrapper depthWrapper = BlazeDhMetaRenderer.INSTANCE.dhDepthTextureWrapper;
		if (depthWrapper == null || depthWrapper.isEmpty() || !(depthWrapper.getTextureView() instanceof VulkanGpuTextureView depthView))
		{
			return;
		}
		VulkanGpuTexture depthTexture = depthView.texture();
		if (depthTexture == null || depthTexture.isClosed())
		{
			return;
		}
		int blockSize = depthTexture.getFormat().blockSize();
		GpuBuffer buffer = RenderSystem.getDevice().createBuffer(() -> "rawvk depth dump buffer", 9, (long)width * height * blockSize);
		RenderSystem.getDevice().createCommandEncoder().copyTextureToBuffer(depthTexture, buffer, 0L, 0);
		RenderSystem.queueFencedTask(() -> {
			try (GpuBufferSlice.MappedView view = buffer.map(true, false))
			{
				ByteBuffer data = view.data();
				int nonZero = 0;
				float min = Float.MAX_VALUE;
				float max = 0.0f;
				for (int i = 0; i < width * height; i++)
				{
					float d = data.getFloat(i * blockSize);
					if (d != 0.0f)
					{
						nonZero++;
					}
					if (d < min) min = d;
					if (d > max) max = d;
				}
				LOGGER.info("[rawvk] dh depth dump: nonZero=" + nonZero + "/" + (width * height) + " min=" + min + " max=" + max);
				ByteBuffer raw = data.duplicate();
				byte[] rawBytes = new byte[raw.remaining()];
				raw.get(rawBytes);
				writeBytesAsync(rawBytes, new File(gameDir(), "rawvk-dump/dh-depth.f32"));
			}
			finally
			{
				buffer.close();
			}
		});
	}

	private static void takeScreenshot()
	{
		Minecraft mc = Minecraft.getInstance();
		Screenshot.grab(mc.gameDirectory, "rawvk-mc.png", mc.gameRenderer.mainRenderTarget(), 1,
				component -> LOGGER.info("[rawvk] screenshot: " + component.getString()));
	}

	private static File gameDir()
	{
		return Minecraft.getInstance().gameDirectory;
	}

	private static void writeAsync(NativeImage image, File file)
	{
		Util.ioPool().execute(() -> {
			try
			{
				File parent = file.getParentFile();
				if (parent != null)
				{
					parent.mkdirs();
				}
				image.writeToFile(file);
				LOGGER.info("[rawvk] wrote " + file.getAbsolutePath());
			}
			catch (Throwable t)
			{
				LOGGER.error("[rawvk] failed to write " + file, t);
			}
			finally
			{
				image.close();
			}
		});
	}

	private static void writeBytesAsync(byte[] bytes, File file)
	{
		Util.ioPool().execute(() -> {
			try
			{
				File parent = file.getParentFile();
				if (parent != null)
				{
					parent.mkdirs();
				}
				try (FileOutputStream out = new FileOutputStream(file))
				{
					out.write(bytes);
				}
				LOGGER.info("[rawvk] wrote " + file.getAbsolutePath());
			}
			catch (Throwable t)
			{
				LOGGER.error("[rawvk] failed to write " + file, t);
			}
		});
	}
}
