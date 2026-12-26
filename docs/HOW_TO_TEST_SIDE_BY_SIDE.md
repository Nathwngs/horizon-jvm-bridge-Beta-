# Developer & Side-by-Side Testing Guide (Minecraft 26.4.1 vs Horizon JVM Bridge)

> **Language:** **English** | [ภาษาไทย](HOW_TO_TEST_SIDE_BY_SIDE.th.md)

This guide explains how to build the Java bridge from source, test **Fabric or NeoForge 26.4.1** mods in **Official Horizon Launcher**, and inspect diagnostic harvest reports when debugging new mods.

---

## 1. Repository Layout

```text
horizon-jvm-bridge\
├── bridge-core\                      <-- Java 25 core (HollowClassLoader, BytecodeTransformer, MixinEngine, HarvestCli)
├── adapter-fabric\                   <-- Fabric 26.4.1 adapter + AutoContentHarvester + HollowClientRuntime + Virtual GUI
├── adapter-neoforge\                 <-- NeoForge 26.4.1 adapter (@Mod, RegisterEvent, ModConfig, NeoForge.EVENT_BUS)
├── native-mod\horizon_jvm_bridge\    <-- Official Horizon Native Mod plugin (Rust + JNI + Horizon mod_api hooks)
├── test-mods\horizon-ruby\           <-- Sample Fabric test mod source
├── docs\                             <-- Architecture & testing guides (EN / TH)
├── scripts\
│   ├── build-java.ps1                <-- Compile Java 25 bridge jars (~3s)
│   ├── install-to-horizon-launcher.ps1 <-- One-time install + `horizon-launcher.exe native-build`
│   ├── sync-java-mods.ps1            <-- Dependency check + headless HarvestCli `.hmod` packer (~10s)
│   ├── package-release.ps1           <-- Build clean GPL-3.0 release `.zip` in `dist\`
│   └── test-parity-java.ps1          <-- Quick headless Java-side diagnostic test
├── Install-To-Horizon-Launcher.bat   <-- One-click installer wrapper
└── Sync-Java-Mods.bat                <-- One-click mod sync wrapper
```

---

## 2. Common Developer Commands

### A) Build Java 25 Bridge Jars (~3 seconds)
Requires **JDK 25** and a local official **Minecraft 26.4.1** installation (plus local NeoForge 26.4.1 if building `adapter-neoforge`):
```powershell
.\scripts\build-java.ps1
```
Outputs into `build\`:
- `build\horizon-bridge-core.jar`
- `build\horizon-adapter-fabric.jar`
- `build\horizon-adapter-neoforge.jar` (when local NeoForge 26.4.1 runtime is found)

### B) Install / Rebuild Rust Native Mod in Official Horizon Launcher (One-Time, ~60–90s)
Run after modifying any Rust file in `native-mod\horizon_jvm_bridge\src\` or after Horizon Launcher updates:
```powershell
# Close Official Horizon Launcher & game first!
.\Install-To-Horizon-Launcher.bat
```

### C) Sync Java Changes or Mod Changes (~10 seconds, No Rust Rebuild)
Run after rebuilding Java (`build-java.ps1`) or adding/removing `.jar` mods in `<Instance>\java-mods\`:
```powershell
.\Sync-Java-Mods.bat
```

### D) Package a Clean End-User Release ZIP (`dist\`)
```powershell
.\scripts\package-release.ps1 -Mode NativeMod -Version 0.1.0
```

---

## 3. Side-by-Side Testing: Vanilla Modded MC 26.4.1 vs Official Horizon Launcher

1. **Reference side (Minecraft 26.4.1):**
   - Create a Fabric 26.4.1 or NeoForge 26.4.1 profile in Official Minecraft / CurseForge Launcher and place the target `.jar` mod(s) in its `mods\` folder.
2. **Horizon side (Horizon JVM Bridge):**
   - Place the **exact same** `.jar` mod(s) in `<HorizonInstance>\java-mods\` (e.g. `%APPDATA%\horizon\java-mods\`).
   - Run `Sync-Java-Mods.bat` once (~10 seconds).
   - Launch from **Official Horizon Launcher** and click **PLAY**.
3. **Compare behavior side-by-side:**
   - **Creative / Items / Blocks:** Check item icons, 3D block placement models & tint colors, block hardness/light, and `DataComponents`.
   - **Crafting & Recipe Book:** Open a Crafting Table / Smithing Table or run `/recipe give @s *` to verify mod recipes and `#c:*` tags.
   - **GUIs & Menus:** Right-click mod blocks/items to verify Virtual `HorizonGuiGraphics` rendering, slot transfers, upgrades, buttons, and search boxes.
   - **World Events & Commands:** Test item pickups, XP orbs, `inventoryTick`, worldgen structures, and mod Brigadier slash commands.

---

## 4. Debugging a New Mod Quickly

1. Put the mod `.jar` (and its required library dependencies) into `<Instance>\java-mods\`.
2. Run `Sync-Java-Mods.bat` and inspect the console output:
   - `[DEPENDENCY CHECK]` reports missing dependencies, loader mismatches, or wrong Minecraft version before booting.
   - `[AutoContentHarvester]` logs how many blocks, items, block entities, menus, components, models, and recipes were harvested.
   - `[MixinRouter]` reports which mixins routed cleanly to Horizon hooks vs `[unmapped]` deep bytecode injections.
3. For in-game runtime logs, inspect `<Instance>\logs\horizon-jvm-bridge.log` (and Horizon's latest game log).
4. If you hit a missing MC/Fabric/NeoForge bridge hook or crash stack trace, please open a GitHub Issue with the mod name, version, loader (Fabric/NeoForge), and the relevant lines from `horizon-jvm-bridge.log`!
