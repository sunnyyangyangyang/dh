#include "dh_gpu_decode.slangh"

// Mesh-shader terrain path (VK_EXT_mesh_shader): replaces the vertex/index pull with
// one thread per quad in a 32-quad workgroup (128 output vertices / 64 triangles).
// The indirect draw command carries the DrawItem index in its 4th word (see dh_cull.slangh).
struct TerrainVarying
{
    float4 position : SV_Position;
    [[vk::location(0)]] float4 vertexColor;
    [[vk::location(1)]] float3 vertexWorldPos;
    [[vk::location(2)]] float3 vBlockPos;
    // bits 0..2 normal index, 3..18 texture tile id, 19 model-uv flag; packing cuts mesh output bandwidth
    [[vk::location(3)]] nointerpolation uint vPackedIds;
    [[vk::location(4)]] float2 vModelUv;
};

static const float FLAT_MODEL_PULL = 0.001;

static const float2 jitterOffsets[8] =
{
    float2(0.125, -0.375),
    float2(-0.125, 0.375),
    float2(0.625, 0.125),
    float2(0.375, -0.625),
    float2(-0.625, 0.625),
    float2(-0.875, -0.125),
    float2(0.375, -0.875),
    float2(0.875, 0.875)
};

float2 TAAJitter(float2 coord, float w)
{
    float2 offset = jitterOffsets[int(root.vertShared.uFrameMod8)] * (w * float2(root.vertShared.uInvViewWidth, root.vertShared.uInvViewHeight));
    return coord + offset;
}

TerrainVarying computeTerrainVertex(DhVertex vertex, int3 modelOffset, float4 lightMapColor)
{
    float3 vPosition = vertex.position;
    uint meta = vertex.meta;

    TerrainVarying o;
    o.vBlockPos = vPosition;
    o.vPackedIds = (vertex.normalIndex & 7u) | ((vertex.textureTileId & 0xFFFFu) << 3u)
            | (((vertex.flags & DH_MODEL_UV_FLAG) != 0u ? 1u : 0u) << 19u);
    o.vModelUv = vertex.modelUv;

    int3 relOffset = modelOffset - root.vertShared.uCorseCameraPos;
    float3 vertexWorldPos = vPosition + (float3(relOffset) - root.vertShared.uFineCameraPos);
    float vertexYPos = vPosition.y + root.vertShared.uWorldYOffset;

    uint mirco = (meta & 0xFF00u) >> 8u;
    float mx = (mirco & 1u) != 0u ? root.vertShared.uMircoOffset : 0.0;
    mx = (mirco & 2u) != 0u ? -mx : mx;
    float mz = (mirco & 16u) != 0u ? root.vertShared.uMircoOffset : 0.0;
    mz = (mirco & 32u) != 0u ? -mz : mz;
    vertexWorldPos.x += mx;
    vertexWorldPos.z += mz;

    // apply the earth curvature if needed
    if (root.vertShared.uEarthRadius < -1.0 || root.vertShared.uEarthRadius > 1.0)
    {
        float localRadius = root.vertShared.uEarthRadius + vertexYPos;
        float phi = length(vertexWorldPos.xz) / localRadius;
        if (phi > 1e-6)
        {
            vertexWorldPos.y += (cos(phi) - 1.0) * localRadius;
            vertexWorldPos.xz = vertexWorldPos.xz * sin(phi) / phi;
        }
    }

    float4 vertexColor = float4(lightMapColor.xyz, 1.0);
    if (root.vertShared.uIsWhiteWorld == 0)
    {
        vertexColor *= vertex.color;
    }

    // keeps flat models from z-fighting with the block behind them
    if ((vertex.flags & DH_FLAT_NEAR_SIDE_FLAG) != 0u)
    {
        vertexWorldPos *= 1.0 - FLAT_MODEL_PULL;
    }

    float4 position = mul(root.vertShared.uCombinedMatrix, float4(vertexWorldPos, 1.0));
    if (root.vertShared.uFrameMod8 >= 0.0)
    {
        position.xy = TAAJitter(position.xy, position.w);
    }

    o.vertexWorldPos = vertexWorldPos;
    o.position = position;
    o.vertexColor = vertexColor;
    return o;
}

[shader("mesh")]
[numthreads(32, 1, 1)]
[outputtopology("triangle")]
void meshMain(uint3 groupId : SV_GroupID, uint3 groupThreadId : SV_GroupThreadID, uint drawId : SV_DrawIndex,
        out vertices TerrainVarying verts[128], out indices uint3 tris[64])
{
    DescriptorHandle<StructuredBuffer<uint>> meshIndirect =
        (DescriptorHandle<StructuredBuffer<uint>>)root.meshIndirect;
    uint entry = (root.meshItemBase + drawId) * 5u;
    uint itemIndex = (*meshIndirect)[entry + 3u];
    DescriptorHandle<StructuredBuffer<DrawItem>> items = (DescriptorHandle<StructuredBuffer<DrawItem>>)root.items;
    DrawItem item = (*items)[itemIndex];
    int recordSlot = item.modelOffsetSlot.w;
    int3 modelOffset = item.modelOffsetSlot.xyz;
    uint quadCount = uint(item.minIndexCount.w) / 6u;
    uint groupBase = groupId.x * 32u;
    uint remaining = quadCount > groupBase ? min(32u, quadCount - groupBase) : 0u;
    SetMeshOutputCounts(remaining * 4u, remaining * 2u);
    uint lane = groupThreadId.x;
    if (lane >= remaining) return;
    uint quad = groupBase + lane;
    uint baseVertex = lane * 4u;
    // All four corners share one record and one lightmap sample: read them once per quad.
    uint4 firstWords;
    uint4 lastWords;
    dh_readRecordSelect(recordSlot, int(quad), firstWords, lastWords);
    float4 lightMapColor = dh_sampleLightMap(lastWords.w & 0xFFu);
    for (uint c = 0u; c < 4u; c++)
    {
        DhVertex vertex = dh_decodeVertexFromRecord(c, firstWords, lastWords);
        verts[baseVertex + c] = computeTerrainVertex(vertex, modelOffset, lightMapColor);
    }
    uint base = lane * 4u;
    tris[lane * 2u + 0u] = uint3(base, base + 1u, base + 2u);
    tris[lane * 2u + 1u] = uint3(base + 2u, base + 3u, base);
}

// fragment stage: identical to terrain_gpu.slang fragMain
float rand(float co) { return frac(sin(co * (91.3458)) * 47453.5453); }
float rand(float2 co) { return frac(sin(dot(co.xy, float2(12.9898, 78.233))) * 43758.5453); }
float rand(float3 co) { return rand(co.xy + rand(co.z)); }

float3 quantizeColor(float3 val, int stepSize)
{
    float s = float(stepSize);
    return floor(val * s) / s;
}

void applyNoise(inout float4 fragColor, float3 vPos, float viewDist)
{
    float3 vertexNormal = normalize(cross(ddy(vPos.xyz), ddx(vPos.xyz)));
    float3 fixedVPos = vPos.xyz + vertexNormal * 0.001;

    float noiseAmplification = root.fragUniform.uNoiseIntensity;
    float lum = (fragColor.r + fragColor.g + fragColor.b) / 3.0;
    float lumCentered = lum * 2.0 - 1.0;
    noiseAmplification = (1.0 - lumCentered * lumCentered) * noiseAmplification;
    noiseAmplification *= fragColor.a;

    float randomValue = rand(quantizeColor(fixedVPos, root.fragUniform.uNoiseSteps)) * 2.0 * noiseAmplification - noiseAmplification;

    float3 newCol = fragColor.rgb + (1.0 - fragColor.rgb) * randomValue;
    newCol = clamp(newCol, 0.0, 1.0);

    if (root.fragUniform.uNoiseDropoff != 0)
    {
        float distF = min(viewDist / float(root.fragUniform.uNoiseDropoff), 1.0);
        newCol = lerp(newCol, fragColor.rgb, distF);
    }

    fragColor.rgb = newCol;
}

static const float bayer4x4[16] =
{
    0.0,  8.0,  2.0, 10.0,
    12.0, 4.0, 14.0,  6.0,
    3.0, 11.0,  1.0,  9.0,
    15.0, 7.0, 13.0,  5.0
};

float bayerMatrix4x4(float2 st)
{
    int x = int(st.x) & 3;
    int y = int(st.y) & 3;
    int index = y * 4 + x;
    return bayer4x4[index] / 16.0;
}

float2 blockFaceUv(TerrainVarying input)
{
    float3 pos = input.vBlockPos;
    uint normalIndex = input.vPackedIds & 7u;
    if (normalIndex == 0u) return float2(pos.x, 1.0 - pos.z); // down
    if (normalIndex == 1u) return float2(pos.x, pos.z); // up
    if (normalIndex == 2u) return float2(1.0 - pos.x, 1.0 - pos.y); // north
    if (normalIndex == 3u) return float2(pos.x, 1.0 - pos.y); // south
    if (normalIndex == 4u) return float2(pos.z, 1.0 - pos.y); // west
    return float2(1.0 - pos.z, 1.0 - pos.y); // east
}

[shader("fragment")]
float4 fragMain(TerrainVarying input) : SV_Target
{
    float4 fragColor = input.vertexColor;
    uint textureTileId = (input.vPackedIds >> 3u) & 0xFFFFu;
    uint usesModelUv = (input.vPackedIds >> 19u) & 1u;
    DescriptorHandle<Texture2D<float4>> blockAtlas = (DescriptorHandle<Texture2D<float4>>)root.atlasImage;
    DescriptorHandle<SamplerState> blockAtlasSampler = (DescriptorHandle<SamplerState>)root.atlasSampler;

    if (textureTileId != 0u)
    {
        uint atlasWidth;
        uint atlasHeight;
        (*blockAtlas).GetDimensions(atlasWidth, atlasHeight);
        float2 atlasSize = float2(float(atlasWidth), float(atlasHeight));
        float2 tileOrigin = float2(float(textureTileId % 256u), float(textureTileId / 256u)) * 16.0;
        float2 faceUv = (usesModelUv != 0u) ? min(input.vModelUv, float2(0.999, 0.999)) : blockFaceUv(input);
        float2 tileScale = 16.0 / atlasSize;
        float2 uv = tileOrigin / atlasSize + frac(faceUv) * tileScale;
        float4 tile = (*blockAtlas).SampleGrad((*blockAtlasSampler), uv, ddx(faceUv) * tileScale, ddy(faceUv) * tileScale);

        if (usesModelUv != 0u
            && (*blockAtlas).Load(int3(int2(tileOrigin + faceUv * 16.0), 0)).a == 0.0)
        {
            discard;
        }

        float3 clampedColor = clamp(fragColor.rgb * (tile.rgb * 2.0), 0.0, 1.0);
        fragColor.rgb = lerp(fragColor.rgb, clampedColor, tile.a);

        if (fragColor.a < 254.5 / 255.0)
        {
            fragColor.a = tile.a;
        }
    }

    float viewDist = length(input.vertexWorldPos);

    if (root.fragUniform.uDitherDhRendering != 0)
    {
        float worldNoise = bayerMatrix4x4(input.position.xy);
        worldNoise += 0.001;

        float fadeStep = smoothstep(root.fragUniform.uClipDistance, root.fragUniform.uClipDistance * 1.5, viewDist);
        if (fadeStep <= worldNoise)
        {
            discard;
        }
    }
    else
    {
        if (viewDist < root.fragUniform.uClipDistance && root.fragUniform.uClipDistance > 0.0)
        {
            discard;
        }
    }

    if (root.fragUniform.uNoiseEnabled != 0
        && textureTileId == 0u)
    {
        applyNoise(fragColor, input.vBlockPos, viewDist);
    }

    return fragColor;
}
