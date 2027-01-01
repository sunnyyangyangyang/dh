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
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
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
	/** -Drawvk.testTemplate=flyZoom: fast forward flight, then spyglass each forward/left/right/back for templateZoomSeconds */
	private static final String TEST_TEMPLATE = System.getProperty("rawvk.testTemplate", "");
	private static final boolean TEMPLATE_FLY_ZOOM = "flyZoom".equalsIgnoreCase(TEST_TEMPLATE);
	private static final int TEMPLATE_SETTLE_TICKS = secondsProperty("rawvk.templateSettleSeconds", "15");
	private static final int TEMPLATE_FLIGHT_TICKS = secondsProperty("rawvk.templateFlightSeconds", "10");
	private static final int TEMPLATE_ZOOM_TICKS = secondsProperty("rawvk.templateZoomSeconds", "5");
	private static final int TEMPLATE_TURN_TICKS = secondsProperty("rawvk.templateTurnSeconds", "1");
	private static final int TEMPLATE_TAIL_TICKS = 40;
	private static final String[] TEMPLATE_ZOOM_DIRS = { "forward", "left", "right", "back" };
	private static final float[] TEMPLATE_ZOOM_YAW_OFFSETS = { 0.0f, -90.0f, 90.0f, 180.0f };
	private static final float LOCK_YAW = Float.parseFloat(System.getProperty("rawvk.lockYaw", "0"));
	private static final float LOCK_PITCH = Float.parseFloat(System.getProperty("rawvk.lockPitch", TEMPLATE_FLY_ZOOM ? "7" : "15"));
	/** optional fixed camera position "x,y,z" for parity runs (-Drawvk.lockPos=...) */
	private static final double[] LOCK_POS = parseLockPos(System.getProperty("rawvk.lockPos"));
	/** optional forward flight speed in blocks per client tick (-Drawvk.lockFlySpeed=...), for moving-load tests */
	private static final double LOCK_FLY_SPEED = Double.parseDouble(System.getProperty("rawvk.lockFlySpeed", TEMPLATE_FLY_ZOOM ? "6.0" : "0"));
	/** -Drawvk.lockSpyglass=true: hold a spyglass while the view is locked (zoom tests) */
	private static final boolean LOCK_SPYGLASS = Boolean.getBoolean("rawvk.lockSpyglass");
	private static boolean lockSpyglassGiven = false;
	private static boolean lockSpyglassActiveLogged = false;
	private static int flyTicks = 0;
	// flyZoom template state
	private static int templateTicks = 0;
	private static int templateLogPhase = -1;
	private static int templateLogDir = -1;
	private static boolean templateVideoStarted = false;
	private static boolean templateCompleteLogged = false;
	private static int templateStopCountdown = -1;
	private static boolean templateStopRequested = false;
	private static boolean templateReleased = false;
	// video frame capture (-Drawvk.recordVideoDir=<dir>, encoded by ffmpeg afterwards)
	private static final String VIDEO_DIR = System.getProperty("rawvk.recordVideoDir", "").trim();
	private static final boolean RECORD_VIDEO = !VIDEO_DIR.isEmpty();
	private static final double VIDEO_FPS = Double.parseDouble(System.getProperty("rawvk.recordVideoFps", "30"));
	private static final long VIDEO_FRAME_INTERVAL_NS = (long) (1_000_000_000.0 / Math.max(1.0, VIDEO_FPS));
	private static final int VIDEO_MAX_IN_FLIGHT = 6;
	private static final AtomicInteger videoInFlight = new AtomicInteger();
	private static boolean videoActive = RECORD_VIDEO && !TEMPLATE_FLY_ZOOM;
	private static boolean videoFinalized = false;
	private static boolean videoErrorLogged = false;
	private static boolean videoStartLogged = false;
	private static long videoLastRequestNanos = 0L;
	private static long videoLastFrameNanos = 0L;
	private static int videoFrameSeq = 0;
	private static String videoLastFrameName = null;
	private static BufferedWriter videoMetaWriter = null;
	/** optional fixed time of day for parity runs (-Drawvk.lockTime=6000); disabled when unset */
	private static final String LOCK_TIME_PROP = System.getProperty("rawvk.lockTime");
	private static final long LOCK_TIME = LOCK_TIME_PROP != null ? Long.parseLong(LOCK_TIME_PROP) : Long.MIN_VALUE;
	/** optional fixed weather for parity runs (-Drawvk.lockWeather=clear|rain|thunder); disabled when unset */
	private static final String LOCK_WEATHER = System.getProperty("rawvk.lockWeather");
	private static boolean lockTimeApplied = false;
	private static boolean lockWeatherApplied = false;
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

	private static int secondsProperty(String name, String fallback)
	{
		return (int) Math.round(Double.parseDouble(System.getProperty(name, fallback)) * 20.0);
	}

	/** Called at the end of Minecraft.tick(); does work for -Drawvk.lockView / -Drawvk.testTemplate. */
	public static void lockBeforeRender()
	{
		if (!LOCK_VIEW && !TEMPLATE_FLY_ZOOM)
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
		if (LOCK_TIME != Long.MIN_VALUE && !lockTimeApplied && mc.hasSingleplayerServer())
		{
			var server = mc.getSingleplayerServer();
			if (server != null)
			{
				lockTimeApplied = true;
				server.execute(() ->
				{
					try
					{
						server.getCommands().performPrefixedCommand(
								server.createCommandSourceStack().withSuppressedOutput(), "gamerule doDaylightCycle false");
						server.getCommands().performPrefixedCommand(
								server.createCommandSourceStack().withSuppressedOutput(), "time set " + LOCK_TIME);
					}
					catch (Throwable ignored) { }
				});
			}
		}
		if (LOCK_WEATHER != null && !lockWeatherApplied && mc.hasSingleplayerServer())
		{
			var server = mc.getSingleplayerServer();
			if (server != null)
			{
				lockWeatherApplied = true;
				server.execute(() ->
				{
					try
					{
						server.getCommands().performPrefixedCommand(
								server.createCommandSourceStack().withSuppressedOutput(), "gamerule doWeatherCycle false");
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
		if (TEMPLATE_FLY_ZOOM)
		{
			if (!templateReleased)
			{
				templateLockTick(mc, player);
			}
			return;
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
			giveSpyglass(mc, player);
			// same as holding right click in-game
			mc.options.keyUse.setDown(true);
			if (!lockSpyglassActiveLogged && player.isScoping())
			{
				lockSpyglassActiveLogged = true;
				LOGGER.info("[rawvk] lock spyglass active");
			}
		}
	}

	private static void giveSpyglass(Minecraft mc, LocalPlayer player)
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
	}

	private static void lockPlayer(LocalPlayer player, float yaw)
	{
		player.setPos(lockX, lockY, lockZ);
		player.setDeltaMovement(0.0, 0.0, 0.0);
		player.setYRot(yaw);
		player.setXRot(LOCK_PITCH);
		player.setYHeadRot(yaw);
	}

	/** flyZoom template: settle -> fast forward flight -> spyglass 5s each forward/left/right/back -> tail/auto-exit. */
	private static void templateLockTick(Minecraft mc, LocalPlayer player)
	{
		int tick = templateTicks++;
		int settleEnd = TEMPLATE_SETTLE_TICKS;
		int flightEnd = settleEnd + TEMPLATE_FLIGHT_TICKS;
		int zoomEnd = flightEnd + (TEMPLATE_TURN_TICKS + TEMPLATE_ZOOM_TICKS) * TEMPLATE_ZOOM_DIRS.length;
		
		if (tick < settleEnd)
		{
			if (templateLogPhase != 0)
			{
				templateLogPhase = 0;
				LOGGER.info("[rawvk] template phase=settle ticks=" + TEMPLATE_SETTLE_TICKS);
			}
			mc.options.keyUse.setDown(false);
			lockPlayer(player, LOCK_YAW);
			return;
		}
		if (tick < flightEnd)
		{
			if (templateLogPhase != 1)
			{
				templateLogPhase = 1;
				LOGGER.info("[rawvk] template phase=flight speed=" + LOCK_FLY_SPEED + " blocks/tick ticks=" + TEMPLATE_FLIGHT_TICKS);
			}
			if (!templateVideoStarted)
			{
				templateVideoStarted = true;
				videoActive = RECORD_VIDEO;
			}
			mc.options.keyUse.setDown(false);
			double yawRad = Math.toRadians(LOCK_YAW);
			lockX += -Math.sin(yawRad) * LOCK_FLY_SPEED;
			lockZ += Math.cos(yawRad) * LOCK_FLY_SPEED;
			flyTicks++;
			if (flyTicks == 1 || flyTicks % 100 == 0)
			{
				LOGGER.info("[rawvk] template flight tick=" + flyTicks + " pos=" + lockX + "," + lockY + "," + lockZ);
			}
			lockPlayer(player, LOCK_YAW);
			return;
		}
		if (tick < zoomEnd)
		{
			int cycleTicks = Math.max(1, TEMPLATE_TURN_TICKS + TEMPLATE_ZOOM_TICKS);
			int rel = tick - flightEnd;
			int dir = Math.min(rel / cycleTicks, TEMPLATE_ZOOM_DIRS.length - 1);
			int inCycle = rel % cycleTicks;
			float targetYaw = LOCK_YAW + TEMPLATE_ZOOM_YAW_OFFSETS[dir];
			float startYaw = dir == 0 ? LOCK_YAW : LOCK_YAW + TEMPLATE_ZOOM_YAW_OFFSETS[dir - 1];
			if (inCycle < TEMPLATE_TURN_TICKS)
			{
				// scope closed while turning to the next direction
				if (templateLogPhase != 10 || templateLogDir != dir)
				{
					templateLogPhase = 10;
					templateLogDir = dir;
					LOGGER.info("[rawvk] template turn dir=" + TEMPLATE_ZOOM_DIRS[dir] + " yaw=" + targetYaw + " ticks=" + TEMPLATE_TURN_TICKS);
				}
				mc.options.keyUse.setDown(false);
				if (player.isUsingItem() || player.isScoping())
				{
					player.stopUsingItem();
				}
				float alpha = (inCycle + 1) / (float) Math.max(1, TEMPLATE_TURN_TICKS);
				lockPlayer(player, startYaw + (targetYaw - startYaw) * alpha);
				return;
			}
			if (templateLogPhase != 2 || templateLogDir != dir)
			{
				templateLogPhase = 2;
				templateLogDir = dir;
				LOGGER.info("[rawvk] template zoom dir=" + TEMPLATE_ZOOM_DIRS[dir] + " yaw=" + targetYaw + " ticks=" + TEMPLATE_ZOOM_TICKS);
			}
			giveSpyglass(mc, player);
			mc.options.keyUse.setDown(true);
			lockPlayer(player, targetYaw);
			return;
		}
		mc.options.keyUse.setDown(false);
		if (player.isUsingItem() || player.isScoping())
		{
			player.stopUsingItem();
		}
		if (!templateCompleteLogged)
		{
			templateCompleteLogged = true;
			templateLogPhase = 3;
			LOGGER.info("[rawvk] template complete pos=" + lockX + "," + lockY + "," + lockZ);
			finishVideoCapture();
			templateStopCountdown = TEMPLATE_TAIL_TICKS;
		}
		float finalYaw = LOCK_YAW + TEMPLATE_ZOOM_YAW_OFFSETS[TEMPLATE_ZOOM_YAW_OFFSETS.length - 1];
		lockPlayer(player, finalYaw);
		if (AUTO_EXIT && !templateStopRequested)
		{
			templateStopCountdown--;
			if (templateStopCountdown <= 0 && videoInFlight.get() == 0)
			{
				templateStopRequested = true;
				mc.execute(mc::stop);
			}
		}
		else if (!AUTO_EXIT && templateStopCountdown-- <= 0)
		{
			templateReleased = true;
		}
	}

	private static void videoTick()
	{
		if (!RECORD_VIDEO || !videoActive || videoFinalized)
		{
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null || mc.level == null)
		{
			return;
		}
		long now = System.nanoTime();
		if (videoLastRequestNanos != 0L && now - videoLastRequestNanos < VIDEO_FRAME_INTERVAL_NS)
		{
			return;
		}
		if (videoInFlight.get() >= VIDEO_MAX_IN_FLIGHT)
		{
			return;
		}
		boolean requested = false;
		try
		{
			if (!videoStartLogged)
			{
				videoStartLogged = true;
				LOGGER.info("[rawvk] video capture start dir=" + VIDEO_DIR + " fps=" + VIDEO_FPS);
			}
			if (videoMetaWriter == null)
			{
				File dir = new File(VIDEO_DIR);
				dir.mkdirs();
				videoMetaWriter = new BufferedWriter(new FileWriter(new File(dir, "frames.txt")));
			}
			if (videoLastFrameName != null)
			{
				double duration = (now - videoLastFrameNanos) / 1.0e9;
				videoMetaWriter.write(String.format(Locale.ROOT, "duration %.6f%n", duration));
			}
			String name = String.format(Locale.ROOT, "frame-%05d.png", ++videoFrameSeq);
			videoMetaWriter.write("file '" + name + "'\n");
			videoMetaWriter.flush();
			videoLastRequestNanos = now;
			videoLastFrameNanos = now;
			videoLastFrameName = name;
			videoInFlight.incrementAndGet();
			requested = true;
			Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget(), 1, image ->
			{
				Util.ioPool().execute(() ->
				{
					try
					{
						image.writeToFile(new File(VIDEO_DIR, name));
					}
					catch (Throwable t)
					{
						if (!videoErrorLogged)
						{
							videoErrorLogged = true;
							LOGGER.warn("[rawvk] video frame write failed: " + t);
						}
					}
					finally
					{
						try { image.close(); } catch (Throwable ignored) { }
						videoInFlight.decrementAndGet();
					}
				});
			});
		}
		catch (Throwable t)
		{
			if (requested)
			{
				videoInFlight.decrementAndGet();
			}
			if (!videoErrorLogged)
			{
				videoErrorLogged = true;
				LOGGER.warn("[rawvk] video capture failed: " + t);
			}
		}
	}

	private static void finishVideoCapture()
	{
		if (!RECORD_VIDEO || videoFinalized)
		{
			return;
		}
		videoActive = false;
		videoFinalized = true;
		try
		{
			if (videoMetaWriter != null)
			{
				if (videoLastFrameName != null)
				{
					videoMetaWriter.write(String.format(Locale.ROOT, "duration %.6f%n", 1.0 / Math.max(1.0, VIDEO_FPS)));
				}
				videoMetaWriter.flush();
				videoMetaWriter.close();
				videoMetaWriter = null;
			}
			LOGGER.info("[rawvk] video capture finished: frames=" + videoFrameSeq + " dir=" + VIDEO_DIR + " inFlight=" + videoInFlight.get());
		}
		catch (Throwable t)
		{
			LOGGER.warn("[rawvk] video finalize failed: " + t);
		}
	}

	public static void tick()
	{
		if (dumping)
		{
			return;
		}
		videoTick();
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
				if (AUTO_EXIT && ++framesSinceDump >= 60 && videoInFlight.get() == 0)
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
				ByteBuffer data = view.data().duplicate().order(ByteOrder.nativeOrder());
				NativeImage image = new NativeImage(width, height, false);
				int magentaCount = 0;
				long sum = 0;
				for (int y = 0; y < height; y++)
				{
					for (int x = 0; x < width; x++)
					{
						int pixel = data.getInt((x + y * width) * blockSize);
						// RGBA8 bytes read as a native-order int are AABBGGRR; R is the low byte.
						int r = pixel & 0xFF;
						int g = (pixel >> 8) & 0xFF;
						int b = (pixel >> 16) & 0xFF;
						if (r > 128 && g < 80 && b > 128)
						{
							magentaCount++;
						}
						sum += r + g + b;
						image.setPixelABGR(x, height - y - 1, pixel | 0xFF000000);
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
				ByteBuffer data = view.data().duplicate().order(ByteOrder.nativeOrder());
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
