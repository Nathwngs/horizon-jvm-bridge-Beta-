# Horizon JVM Bridge — Architecture

> **Language:** **English** | [ภาษาไทย](architecture.th.md)

## Overview
A universal, zero-per-mod-hardcoding runtime bridge allowing **Fabric and NeoForge (Minecraft 26.4.1)** Java mods to run natively inside **Official Horizon Launcher** (Rust + wgpu/Vulkan) without rewriting models, assets, recipes, or vanilla Minecraft classes per mod.

## Architecture (6 Layers)

1. **Official Horizon Native Mod (`native-mod/horizon_jvm_bridge`)**
   - Built once per Horizon SDK commit via `horizon-launcher.exe native-build` (zero custom `horizon-client.exe` fork required).
   - Zero overhead when `<Instance>\java-mods\` has no `.jar` files (JVM is never created).
   - Loads JDK/JRE 25 `jvm.dll` in-process via `libloading` + JNI C-ABI (`JNI_CreateJavaVM` + `RegisterNatives`), avoiding TCP/socket IPC overhead.
   - Uses a thread-local re-entrant `ServerFrameGuard` stack (`frame.rs`) lending `&mut dyn ServerHost` synchronously across JNI calls so Java mods can call back into Rust (`Level.getBlockState`, `Level.setBlock`, `ItemEntity` / `ExperienceOrb` queries & discards, `ServerPlayer` inventory/XP/messages, etc.) on the exact same OS thread.
   - Implements Horizon `mod_api::Hooks` (`hooks.rs`) and renders authentic mod screens & container GUIs through Horizon's native screen/UI bridge (`edit_screen.rs`).

2. **Hollowed-Out Real Minecraft 26.4.1 Runtime (`bridge-core`)**
   - Resolves the player's own local `26.4.1.jar` + 54 real Mojang libraries (and local NeoForge 26.4.1 runtime only when NeoForge mods are installed) — never copies or redistributes Mojang/mod files.
   - Uses **JDK 25 `java.lang.classfile` (JEP 484)** in `BytecodeTransformer` + `HollowClassLoader` to:
     - Apply Fabric `.accesswidener` and NeoForge access transformer rules at class-load time.
     - Inject Fabric `AttachmentTarget` interface onto real MC 26.4.1 `Entity`, `Level`, and `BlockEntity`.
     - Hollow out core engine boundary methods (`MappedRegistry`, `Level`, `ServerLevel`, `Entity`, `LivingEntity`, `ServerPlayer`, `MenuType`) to delegate authoritative world/entity operations to Rust `NativeBridge`, while leaving ~5,000+ real MC 26.4.1 data/math/Codec/NBT/Registry/Container classes genuine.

3. **Mixin Weaver & Router (`dev.horizonjvm.mixin.MixinEngine`)**
   - Uses JDK 25 `java.lang.classfile` to parse `*.mixins.json`, `@Accessor`, `@Invoker`, interface implementations, and `@Inject` annotations.
   - Automatically routes vanilla injection points (`LivingEntity.die`, `LivingEntity.hurtServer`, `MinecraftServer.tickServer`, `ServerPlayerGameMode.destroyBlock`, `useItemOn`, `useItem`, `PlayerList.broadcastChatMessage`, etc.) onto Horizon's native hooks, and logs clear diagnostics for any unmapped deep bytecode injection.

4. **Universal Auto-Content Harvester (`dev.horizonjvm.fabric.AutoContentHarvester` + `HarvestCli`)**
   - Snapshots all 97 vanilla `BuiltInRegistries` right after `Bootstrap.bootStrap()`.
   - After Fabric and NeoForge mods finish initialization, diffs every newly registered `Block`, `Item`, `BlockEntityType`, `MenuType`, `MobEffect`, and `DataComponentType`.
   - Automatically extracts vanilla templates, real `BlockBehaviour.Properties`, `StateDefinition` properties, `VoxelShape` boxes, and bound `DataComponentMap` item properties.
   - Normalizes mod assets & data universally for Horizon:
     - Bakes default block-model `tintindex` colors into block textures/models so tinted 3D mod blocks render with their authentic colors when placed in the world.
     - Evaluates/strips `neoforge:conditions` and `fabric:load_conditions`, normalizes custom recipe types to standard vanilla JSON, and resolves `#c:*` / `#mod:*` convention tags in both crafting recipes and Recipe Book advancements.
     - Translates mod worldgen structure pool additions into Horizon `.hmod` overlays.
   - Packs clean Horizon 0.2 `.hmod` content packs into `<Instance>\horizon-mods\` via `HarvestCli` (run in ~10s by `Sync-Java-Mods.bat`, zero Rust rebuild).

5. **Virtual Client & GUI Bridge (`HollowClientRuntime` + `HorizonGuiGraphics`)**
   - Boots a hollowed real MC 26.4.1 client runtime (`Font`, `LocalPlayer`, `MenuScreens`, `Language`, S2C/C2S loopback networking).
   - Captures real mod `Screen.render()` / `AbstractContainerScreen` draw calls (`blit`, `blitSprite`, `fill`, `drawString`, `renderItem`, tooltips, slots, upgrades) into compact JSON draw lists rendered natively by Horizon's GPU renderer.

6. **Dual Loader Adapters (`adapter-fabric` + `adapter-neoforge`)**
   - **`adapter-fabric`**: Compiles directly against real MC 26.4.1 + libraries, supporting Jar-in-Jar (`META-INF/jars/*.jar`), `fabric.mod.json`, Fabric Loader, Fabric API events & `fabric-convention-tags-v2` (`#c:*`), Brigadier commands, Attachments, and Networking.
   - **`adapter-neoforge`**: Discovers `META-INF/neoforge.mods.toml`, constructs `@Mod` entrypoints, loads `ModConfig`, fires `NewRegistryEvent`, `RegisterEvent` (common & client), `NetworkRegistry.setup()`, starts `NeoForge.EVENT_BUS`, and dispatches NeoForge game events (`ItemEntityPickupEvent`, `PlayerXpEvent`, `LevelTickEvent`, `PlayerTickEvent`, `RegisterCommandsEvent`).

## Key Scripts
- `Install-To-Horizon-Launcher.bat` (`scripts/install-to-horizon-launcher.ps1`) — One-time installer that syncs SDK pins and builds `horizon_jvm_bridge` inside Official Horizon Launcher.
- `Sync-Java-Mods.bat` (`scripts/sync-java-mods.ps1`) — Preflight dependency checker + `HarvestCli` `.hmod` packer (~10s whenever mods change).
- `scripts/build-java.ps1` — Compiles `horizon-bridge-core.jar`, `horizon-adapter-fabric.jar`, and `horizon-adapter-neoforge.jar` with JDK 25.
- `scripts/package-release.ps1` — Packages a clean, redistributable GPL-3.0 release `.zip` in `dist\` (verifying zero Mojang or third-party mod jars are bundled).
