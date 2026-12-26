# Horizon JVM Bridge (Beta)

> **Note:** This project is currently in **Beta** — expect rough edges and untested mods.
>
> **Language:** **English** | [ภาษาไทย](README.th.md)
>
> **License:** [GNU General Public License v3.0 (GPL-3.0)](LICENSE) — Free to fork, modify, and contribute. Any redistribution must remain open source under GPL-3.0.
>
> Built for [Horizon](https://github.com/horizon-rust/horizon) (LGPL-3.0). This project **does NOT bundle** Mojang game files (`26.4.1.jar`) or any third-party mod `.jar` files. A legitimate local copy of Minecraft 26.4.1 is required.

An open-source, **100% universal** (zero per-mod hardcoding) bridge that runs **Fabric & NeoForge (Minecraft 26.4.1)** Java mods inside **Official Horizon Launcher** (Rust Minecraft client/server) using a **Hollowed-Out Real MC 26.4.1 + Embedded Java 25 JVM + AutoContentHarvester + Virtual Vulkan UI Bridge** architecture.

---

## Installation & Usage (Official Horizon Launcher)

The release package is **under 1 MB** (no separate `horizon-client.exe` needed) and launches directly from **Official Horizon Launcher**.

### 1. Prerequisites
- **Official Horizon Launcher** ([playhorizon.dev](https://playhorizon.dev)) updated to Minecraft **26.4.1**
- **Official Minecraft 26.4.1** installed and launched at least once (via Official Minecraft Launcher or CurseForge Launcher)
  - For **NeoForge 26.4.1** mods: install a NeoForge 26.4.1 profile once in Minecraft / CurseForge Launcher so NeoForge libraries exist locally
- **Java 25** (if missing, the installer offers to auto-download portable **Eclipse Temurin JRE 25**)

### 2. First-Time Setup (One-Time)
1. Close **Official Horizon Launcher** and any running Horizon game window.
2. Double-click **`Install-To-Horizon-Launcher.bat`**.
   - Auto-detects `horizon-launcher.exe`, your active instance, and Horizon commit version.
   - Syncs `[native]` SDK pins and builds the **`horizon_jvm_bridge`** native plugin via `horizon-launcher.exe native-build` (~60–90 seconds, one-time).
   - Creates `<Instance>\java-mods\` and prints its exact path when finished.

### 3. Adding / Removing Java Mods (~10 seconds, No Rust Rebuild)
1. Drop **Fabric 26.4.1** or **NeoForge 26.4.1** `.jar` mod files into `<Instance>\java-mods\`
   (e.g. `%APPDATA%\horizon\java-mods\` or `%APPDATA%\horizon\instances\<name>\java-mods\`).
2. Double-click **`Sync-Java-Mods.bat`**.
   - Checks mod dependencies & MC version compatibility automatically.
   - Extracts blocks, items, 3D models, textures, crafting recipes, `#c:*` tags, and worldgen into standard Horizon `<id>.hmod` packs inside `horizon-mods\`.
3. Open **Official Horizon Launcher** and click **PLAY**.

> **Note:** You do NOT need to run `Sync-Java-Mods.bat` after restarting your PC. Run it only when you add, remove, or update `.jar` mods.

---

## Current Status & Known Limitations (v0.1.0 — Individual Mods Only, No Modpacks)

- **Supported:**
  - Blocks, items, DataComponents, `#c:*` convention tags, crafting recipes & Recipe Book unlocks
  - Authentic mod GUIs via Virtual `GuiGraphics`, `AbstractContainerMenu` / slots / upgrades / screen events
  - World `ItemEntity` & `ExperienceOrb` bridge, `inventoryTick`, Brigadier commands, worldgen structures/pools
- **Known Limitations:**
  - **Custom 3D `BlockEntityRenderer` / `EntityRenderer`:** Mods that render custom OpenGL/Blaze3D geometry outside JSON block/item models are not fully rendered yet.
  - **NBT-preserving upgrade recipes on vanilla Crafting Table:** Crafting-table tier upgrades (e.g. upgrading a backpack) output a fresh item — empty items before upgrading (Smithing Table upgrades preserve components natively).
  - **Individual mods only (No Modpacks):** Large modpacks are not supported in v0.1.0 yet. Best suited for testing individual mods and helping develop the bridge further.
  - When **Official Horizon Launcher** updates to a new base build, close the launcher and re-run `Install-To-Horizon-Launcher.bat` once.

### Verified Mods (Currently 2 Main Mods Tested)
- **NeoForge 26.4.1:** `Sophisticated Backpacks` + `Sophisticated Core` (all tiers, GUI + Magnet/Pickup/Stack/Infinity upgrades, tinted 3D placed blocks, crafting recipes & Recipe Book)
- **Fabric (26.3 / 26.4.1):** `Waystones` + `Balm` + `Shogi` (warp GUI, scrolls, Survival costs, village/wild worldgen, crafting recipes & `#c:*` tags)

---

## For Developers (Build from Source & Contribute)

Repository layout:
- `bridge-core/` — JDK 25 Class-File API `HollowClassLoader`, AccessWidener, Mixin weaver/router, `HarvestCli`
- `adapter-fabric/` — Hollowed-Out Real MC 26.4.1 runtime, Fabric API shim, `AutoContentHarvester`, Virtual `HorizonGuiGraphics`
- `adapter-neoforge/` — NeoForge 26.4.1 bootstrap (`@Mod`, `RegisterEvent`, `ModConfig`, `NeoForge.EVENT_BUS`, `NetworkRegistry`)
- `native-mod/horizon_jvm_bridge/` — Rust Native Mod plugin for Official Horizon Launcher (JNI + Horizon `mod_api` hooks)
- `scripts/` — Build, installer, sync, and release packaging scripts

```powershell
# 1. Build Java 25 bridge jars (requires JDK 25 + local Minecraft 26.4.1)
.\scripts\build-java.ps1

# 2. Package clean end-user release folder + .zip in dist\ (no Java sources, no Mojang files)
.\scripts\package-release.ps1 -Mode NativeMod -Version 0.1.0
```

Issues, Pull Requests, and mod compatibility test reports are very welcome!
I'm developing this solo and don't have enough time to test every mod myself, so I'm opening it up for everyone to try out and contribute. I will definitely keep updating it regularly — thank you!
