package com.seibel.distanthorizons.fabric.rawvk;

import com.seibel.distanthorizons.core.config.Config;
import com.seibel.distanthorizons.core.api.internal.ClientApi;
import com.seibel.distanthorizons.core.render.RenderParam;
import com.seibel.distanthorizons.core.util.RenderUtil;
import com.seibel.distanthorizons.core.util.math.DhMat4f;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Writes the shared terrain uniform bytes into descriptor-heap push-data buffers. */
final class RawVkTerrainPush
{
	static final int VERT_SHARED_BYTES = 128;
	static final int FRAG_UNIFORM_BYTES = 24;

	private RawVkTerrainPush() { }

	static void putVertShared(ByteBuffer buffer, int base, RenderParam renderParams,
			int frameIndexMod8, int colorWidth, int colorHeight, int atlasWidth, int atlasHeight)
	{
		float earthCurveRatio = Config.Client.Advanced.Graphics.Experimental.earthCurveRatio.get();
		if (earthCurveRatio < -1.0f || earthCurveRatio > 1.0f)
		{
			earthCurveRatio = 6371000.0f / earthCurveRatio;
		}
		else
		{
			earthCurveRatio = 0.0f;
		}
		int whiteWorld = Config.Client.Advanced.Debugging.enableWhiteWorld.get() ? 1 : 0;
		int camFloorX = (int) Math.floor(renderParams.exactCameraPosition.x);
		int camFloorY = (int) Math.floor(renderParams.exactCameraPosition.y);
		int camFloorZ = (int) Math.floor(renderParams.exactCameraPosition.z);
		buffer.putInt(base + 0, whiteWorld);
		buffer.putFloat(base + 4, (float) renderParams.worldYOffset);
		buffer.putFloat(base + 8, 0.01f);
		buffer.putFloat(base + 12, earthCurveRatio);
		buffer.putFloat(base + 16, (float) frameIndexMod8);
		buffer.putFloat(base + 20, colorWidth > 0 ? 1.0f / (float) colorWidth : 0.0f);
		buffer.putFloat(base + 24, colorHeight > 0 ? 1.0f / (float) colorHeight : 0.0f);
		buffer.putFloat(base + 28, atlasWidth > 0 ? 1.0f / (float) atlasWidth : 0.0f);
		buffer.putInt(base + 32, camFloorX);
		buffer.putInt(base + 36, camFloorY);
		buffer.putInt(base + 40, camFloorZ);
		buffer.putFloat(base + 44, atlasHeight > 0 ? 1.0f / (float) atlasHeight : 0.0f);
		buffer.putFloat(base + 48, (float) (renderParams.exactCameraPosition.x - camFloorX));
		buffer.putFloat(base + 52, (float) (renderParams.exactCameraPosition.y - camFloorY));
		buffer.putFloat(base + 56, (float) (renderParams.exactCameraPosition.z - camFloorZ));
		buffer.putFloat(base + 60, 0.0f);
		ByteBuffer slice = buffer.duplicate().order(ByteOrder.nativeOrder());
		slice.position(base + 64);
		slice.limit(base + 128);
		DhMat4f.createJomlMatrix(renderParams.dhMvmProjMatrix).get(slice);
	}

	static void putFragUniform(ByteBuffer buffer, int base, RenderParam renderParams)
	{
		float dhNearClipDistance = RenderUtil.getNearClipPlaneInBlocks();
		if (!Config.Client.Advanced.Debugging.lodOnlyMode.get())
		{
			// Moving fast: shrink the near clip much more aggressively than the shared
			// 100 b/s / 2s-rolling-average curve so LODs keep covering the area while
			// vanilla chunks are still loading/generating (seamless flying transition).
			double speed = ClientApi.INSTANCE.getAvgCameraSpeed();
			if (speed > 5.0)
			{
				float t = (float) Math.min(1.0, (speed - 5.0) / 10.0);
				dhNearClipDistance *= 1.0f - 0.95f * t;
			}
			dhNearClipDistance += 16f;
		}
		buffer.putFloat(base + 0, dhNearClipDistance);
		buffer.putFloat(base + 4, Config.Client.Advanced.Graphics.NoiseTexture.noiseIntensity.get());
		buffer.putInt(base + 8, Config.Client.Advanced.Graphics.NoiseTexture.noiseSteps.get());
		buffer.putInt(base + 12, Config.Client.Advanced.Graphics.NoiseTexture.noiseDropoff.get());
		buffer.putInt(base + 16, Config.Client.Advanced.Graphics.Quality.ditherDhFade.get() ? 1 : 0);
		buffer.putInt(base + 20, Config.Client.Advanced.Graphics.NoiseTexture.enableNoiseTexture.get() ? 1 : 0);
	}
}
