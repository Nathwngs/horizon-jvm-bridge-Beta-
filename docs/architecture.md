# Horizon JVM Bridge (`horizon-jvm-bridge` + `horizon-mod-jvm`)

## Overview
A universal, zero-hardcoding runtime bridge allowing Fabric 26.3 (and planned NeoForge 26.3) Java mods to run on top of **Horizon (Rust + wgpu)** without rewriting models, assets, or vanilla Minecraft classes per mod.

## Architecture (5 Layers)
1. **Rust Engine Seam (`crates/horizon-mod-jvm`)**
   - Plugs cleanly into `crates/horizon-mod-host/src/loading.rs` behind the `jvm-bridge` Cargo feature flag.
   - Zero overhead when `<game_dir>/java-mods/` has no `.jar` files (JVM is never created).
   - Loads JDK 25 `jvm.dll` in-process via `libloading` + JNI C-ABI (`JNI_CreateJavaVM` + `RegisterNatives`), avoiding TCP/socket IPC overhead.
   - Uses a thread-local re-entrant `ServerFrameGuard` stack (`frame.rs`) lending `&mut dyn ServerHost` synchronously across JNI calls so Java mods can call back into Rust (`Level.getBlockState`, `Level.setBlock`, `ServerPlayer.sendSystemMessage`, etc.) on the exact same OS thread.
   - Implements `mod_api::Hooks` (`JvmMod`), dynamically subscribing **only** to Horizon hooks that loaded Java mods (or routed Mixins) actually listen to.

2. **Hollowed-Out Real Minecraft 26.3 Runtime (`bridge-core`)**
   - Resolves the player's own local `26.3.jar` + 53 real Mojang libraries (DFU, Brigadier, Netty, Guava, FastUtil, Gson, JOML, SLF4J) — never copies or redistributes Mojang files.
   - Uses **JDK 25 `java.lang.classfile` (JEP 484)** in `BytecodeTransformer` + `HollowClassLoader` to:
     - Apply Fabric `.accesswidener` rules at class-load time.
     - Inject Fabric `AttachmentTarget` interface onto real MC 26.3 `Entity`, `Level`, and `BlockEntity`.
     - Hollow out core engine boundary methods (`MappedRegistry`, `Level`, `ServerLevel`, `Entity`, `LivingEntity`, `ServerPlayer`, `MenuType`) to delegate authoritative world/entity operations to Rust `NativeBridge`, while leaving ~4,950+ data/math/Codec/NBT/Registry classes 100% genuine Minecraft 26.3!

3. **Mixin Router (`dev.horizonjvm.mixin.MixinEngine`)**
   - Uses JDK 25 `java.lang.classfile` to parse `*.mixins.json` and `@Mixin` / `@Inject` annotations.
   - Automatically maps vanilla injection points (`LivingEntity.die`, `LivingEntity.hurtServer`, `MinecraftServer.tickServer`, `ServerPlayerGameMode.destroyBlock`, `useItemOn`, `useItem`, `PlayerList.broadcastChatMessage`, etc.) directly onto Horizon's native hooks, and logs a clear diagnostic report for any unmapped deep bytecode injection.

4. **Universal Auto-Content Brain (`dev.horizonjvm.fabric.AutoContentHarvester`)**
   - Snapshots all 95 vanilla `BuiltInRegistries` right after `Bootstrap.bootStrap()`.
   - After all Java mods finish initialization, diffs every newly registered `Block`, `Item`, `BlockEntityType`, `MenuType`, `MobEffect`, and `DataComponentType`.
   - Automatically introspects class hierarchy -> Horizon vanilla template, real `BlockBehaviour.Properties` (hardness, explosion resistance, light, requires_tool, occludes, friction, map_color), extra `StateDefinition` properties/defaults, non-full-cube `VoxelShape` boxes, and bound MC 26.3 `DataComponentMap` item properties (`max_stack_size`, `rarity`, etc.).
   - Stages each mod `.jar` by SHA-512 into `<game_dir>/jars/` and writes valid Horizon 0.2 package overlays (`horizon-mod.toml` + `[[jar]]` + `data/<ns>/horizon/...`) so Horizon's native `mod_content.rs` and `wgpu` renderer load ALL models, textures, blockstates, recipes, loot tables, and tags at 100% native Rust speed.

5. **Loader Adapters (`adapter-fabric`, future `adapter-neoforge`)**
   - `adapter-fabric` compiles directly against real `26.3.jar` + real MC libraries (zero fake `net.minecraft.*` stubs), supporting Jar-in-Jar (`META-INF/jars/*.jar`), `fabric.mod.json`, Fabric Loader, Fabric API events, Brigadier commands, Attachments, Networking payloads, and `FabricBlockEntityTypeBuilder`.

## Scripts
- `scripts/build-java.ps1` — Builds `horizon-bridge-core.jar` and `horizon-adapter-fabric.jar` with JDK 25.
- `scripts/run-horizon-sandbox.ps1` — Runs Horizon (`--features jvm-bridge`) in an isolated sandbox `HORIZON_HOME` so your main saves and `%APPDATA%\horizon` stay completely untouched.
