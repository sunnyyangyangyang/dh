# <img src="icon.png" width="128" height="128" alt="RawVK icon">

# RawVK

RawVK is a Vulkan-first fork of [Distant Horizons](https://gitlab.com/distant-horizons-team/distant-horizons) for Minecraft 26.4.1 on Fabric. It adds a raw Vulkan LOD terrain renderer (Linux-first, modern Vulkan feature set) on top of Distant Horizons' level-of-detail terrain system.

## Requirements

- Minecraft 26.4.1 with Fabric
- Java 25
- [Slang](https://github.com/shader-slang/slang) compiler (`slangc`) to build the shaders
- A modern Vulkan GPU/driver that exposes all required extensions/features below

> [!WARNING]
> RawVK targets a modern Vulkan 2026-era baseline and has **no fallback path** for drivers that lack these requirements.
> The following Vulkan extensions and features are hard requirements (`RawVkFeatureSets.REQUIRED`):
>
> - **Extensions:** `VK_EXT_descriptor_heap`, `VK_EXT_mesh_shader`, `VK_KHR_maintenance5`, `VK_KHR_dynamic_rendering`, `VK_KHR_shader_untyped_pointers`
> - **Features:** `bufferDeviceAddress` (Vulkan 1.2), `shaderUntypedPointers`, `descriptorHeap`, `meshShader`, `taskShader`
> - **GPU-driven culling additionally relies on Vulkan 1.2 descriptor-indexing features:** `descriptorIndexing`, `shaderSampledImageArrayDynamicIndexing`, `shaderSampledImageArrayNonUniformIndexing`, `descriptorBindingPartiallyBound`, `drawIndirectCount`
>
> If your GPU or driver does not expose these (for example, an older Vulkan driver without `VK_EXT_descriptor_heap`), RawVK will not run. Check your driver's Vulkan support before installing.
>
> The mesh-shader terrain path additionally locks its mesh stage to subgroup size 32 with `VK_EXT_subgroup_size_control`. If the device cannot lock a 32-lane subgroup on the mesh stage, the renderer falls back to the indexed vertex path.

## Known issues

### AMD RDNA2 integrated GPUs with RADV (native mesh shader path)

On Linux with the RADV Mesa driver, AMD RDNA2 (GFX10.3) integrated GPUs can hang the graphics ring (`amdgpu: ring gfx_0.1.0 timeout`) and trigger a GPU reset when the native `VK_EXT_mesh_shader` terrain path is active. This was reproduced on a Radeon 610M (`RAPHAEL_MENDOCINO`) with Mesa 26.3.3; the reset can take down the desktop session (GNOME shell). The indexed vertex path works on the same hardware.

Workarounds:

- Launch with `-Drawvk.meshShader=false` to use the indexed vertex path.
- Or render on a discrete GPU (for example NVIDIA; XMCL's NVIDIA offload selects it by default).

No brand- or device-specific code fallback is added; RawVK only checks Vulkan capabilities.

## Building

1. Clone the repository including submodules:
   `git clone --recurse-submodules https://github.com/sunnyyangyangyang/dh.git`
2. Build the Fabric jar:
   `./gradlew fabric:build -PdhSlangc=/path/to/slangc`
   (or `./gradlew fabric:assemble -PdhSlangc=/path/to/slangc`)
3. The compiled jar file will be in `fabric/build/libs`.

To run the development client:
`./gradlew fabric:runClient -PdhSlangc=/path/to/slangc`

## Credits

- **Distant Horizons** — original project by James Seibel and contributors: https://gitlab.com/distant-horizons-team/distant-horizons
- **Logo** — cube logo by Pankakes, licensed under [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/); see [LICENSE-LOGOS.txt](LICENSE-LOGOS.txt). Used unmodified.

## License

RawVK is released under GPL-3.0-only. Upstream Distant Horizons code remains under LGPL-3.0 as noted in the source file headers. See [LICENSE.txt](LICENSE.txt), [LICENSE.LESSER.txt](LICENSE.LESSER.txt), [LICENSE-LOGOS.txt](LICENSE-LOGOS.txt), and [NOTICE](NOTICE).

## Open Source Libraries

Forgix (to merge mod jars) https://github.com/PacifistMC/Forgix  
LZ4 for Java (data compression) https://github.com/lz4/lz4-java  
NightConfig for JSON & TOML (config handling) https://github.com/TheElectronWill/night-config  
SVG Salamander for SVG support (not currently used) https://github.com/blackears/svgSalamander  
sqlite-jdbc https://github.com/xerial/sqlite-jdbc
