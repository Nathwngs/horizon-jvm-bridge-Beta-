# Horizon JVM Bridge — สถาปัตยกรรมระบบ (Architecture)

> **ภาษา:** [English](architecture.md) | **ภาษาไทย**

## ภาพรวม
สะพานรันไทม์แบบสากล 100% (ไม่มีการเขียนโค้ดเฉพาะเจาะจงมอดใด) ที่ช่วยให้มอด Java ของ **Fabric และ NeoForge (Minecraft 26.4.1)** รันบน **Official Horizon Launcher** (Rust + wgpu/Vulkan) ได้โดยไม่ต้องเขียนโมเดล เท็กซ์เจอร์ สูตรคราฟต์ หรือคลาส Minecraft ใหม่สำหรับแต่ละมอด

## สถาปัตยกรรม 6 ชั้น

1. **Official Horizon Native Mod (`native-mod/horizon_jvm_bridge`)**
   - คอมไพล์ครั้งเดียวต่อเวอร์ชัน SDK ของ Horizon ผ่าน `horizon-launcher.exe native-build` (ไม่ต้องแยก build `horizon-client.exe` เอง)
   - ไม่มีภาระงานเลยเมื่อโฟลเดอร์ `<Instance>\java-mods\` ว่าง (ไม่สร้าง JVM)
   - โหลด `jvm.dll` ของ Java 25 ในโปรเซสเดียวกันผ่าน `libloading` + JNI C-ABI (`JNI_CreateJavaVM` + `RegisterNatives`) โดยไม่ผ่าน TCP/socket IPC
   - ใช้ `ServerFrameGuard` แบบ thread-local (`frame.rs`) ยืม `&mut dyn ServerHost` ข้าม JNI แบบ synchronous ให้มอด Java เรียกกลับเข้า Rust (`Level.getBlockState`, `Level.setBlock`, `ItemEntity` / `ExperienceOrb`, inventory/XP/ข้อความผู้เล่น) บน OS thread เดียวกันเป๊ะ
   - เชื่อมต่อ Horizon `mod_api::Hooks` (`hooks.rs`) และเรนเดอร์หน้าจอ GUI ของมอดจริงผ่านสะพาน UI ของ Horizon (`edit_screen.rs`)

2. **Hollowed-Out Real Minecraft 26.4.1 Runtime (`bridge-core`)**
   - ดึง `26.4.1.jar` + 54 ไลบรารี Mojang แท้จากเครื่องผู้เล่นเอง (และโหลด NeoForge 26.4.1 เฉพาะเมื่อมีมอด NeoForge อยู่ในโฟลเดอร์) — ไม่แจกจ่ายไฟล์ Mojang หรือมอดบุคคลที่สาม
   - ใช้ **JDK 25 `java.lang.classfile` (JEP 484)** ใน `BytecodeTransformer` + `HollowClassLoader`:
     - ใช้กฎ `.accesswidener` ของ Fabric และ access transformer ตอนโหลดคลาส
     - แทรกอินเทอร์เฟซ `AttachmentTarget` ลงบน `Entity`, `Level`, `BlockEntity` แท้ของ MC 26.4.1
     - กลวงเฉพาะเมธอดขอบเขตรอยต่อเอนจิน (`MappedRegistry`, `Level`, `ServerLevel`, `Entity`, `LivingEntity`, `ServerPlayer`, `MenuType`) เพื่อส่งต่อไปยัง Rust `NativeBridge` ขณะที่คลาส MC 26.4.1 แท้อีกกว่า ~5,000 คลาส (คณิตศาสตร์/NBT/Codec/Registry/Container) ทำงานตามต้นฉบับ 100%

3. **Mixin Weaver & Router (`dev.horizonjvm.mixin.MixinEngine`)**
   - ใช้ JDK 25 `java.lang.classfile` อ่าน `*.mixins.json`, `@Accessor`, `@Invoker`, interface implementation และ `@Inject`
   - โยงจุดฉีดโค้ดมาตรฐาน (`LivingEntity.die`, `hurtServer`, `tickServer`, `destroyBlock`, `useItemOn`, `useItem`, `broadcastChatMessage` ฯลฯ) เข้ากับ Horizon Native Hooks อัตโนมัติ พร้อมรายงาน diagnostic เมื่อพบ Mixin ที่ยังไม่ได้ map

4. **Universal Auto-Content Harvester (`dev.horizonjvm.fabric.AutoContentHarvester` + `HarvestCli`)**
   - ถ่ายภาพฐาน `BuiltInRegistries` ทั้ง 97 registry หลัง `Bootstrap.bootStrap()`
   - หลังมอด Fabric/NeoForge โหลดเสร็จ จะเทียบส่วนต่างเพื่อดึง `Block`, `Item`, `BlockEntityType`, `MenuType`, `MobEffect` และ `DataComponentType` ที่เพิ่มมาใหม่ทั้งหมดอัตโนมัติ
   - ดึง template, `BlockBehaviour.Properties`, `StateDefinition`, `VoxelShape` และ `DataComponentMap` จริงจากออบเจกต์ของมอด
   - แปลงไฟล์ asset/data ให้เข้ากับ Horizon แบบกลาง:
     - อบสี `tintindex` เริ่มต้นลงเท็กซ์เจอร์/โมเดลบล็อก 3D เพื่อให้บล็อกมอดที่ย้อมสีแสดงสีจริงตอนวางในโลก
     - ประเมินและตัด `neoforge:conditions` / `fabric:load_conditions`, แปลงสูตรคราฟต์เฉพาะมอดเป็น JSON มาตรฐาน และแตกแท็ก `#c:*` / `#mod:*` ทั้งในสูตรคราฟต์และ Recipe Book advancements
     - แปลงโครงสร้าง worldgen pool additions ของมอดเป็นแพ็ก `.hmod` ของ Horizon
   - แพ็ก `<id>.hmod` ลง `<Instance>\horizon-mods\` ผ่าน `HarvestCli` (รันด้วย `Sync-Java-Mods.bat` ใช้เวลา ~10 วินาที ไม่ต้องคอมไพล์ Rust ใหม่)

5. **Virtual Client & GUI Bridge (`HollowClientRuntime` + `HorizonGuiGraphics`)**
   - บูต client runtime จำลองของ MC 26.4.1 จริง (`Font`, `LocalPlayer`, `MenuScreens`, `Language`, S2C/C2S loopback)
   - ดักคำสั่งวาดจริงจาก `Screen.render()` / `AbstractContainerScreen` (`blit`, `blitSprite`, `fill`, `drawString`, `renderItem`, tooltip, ช่องไอเทม/อัปเกรด) ส่งเป็น JSON draw list ให้ GPU renderer ของ Horizon วาดขึ้นจอจริง

6. **Dual Loader Adapters (`adapter-fabric` + `adapter-neoforge`)**
   - **`adapter-fabric`**: คอมไพล์ตรงกับ MC 26.4.1 จริง รองรับ Jar-in-Jar (`META-INF/jars/*.jar`), `fabric.mod.json`, Fabric Loader, Fabric API events + `fabric-convention-tags-v2` (`#c:*`), Brigadier commands, Attachments และ Networking
   - **`adapter-neoforge`**: ค้นหา `META-INF/neoforge.mods.toml`, สร้าง `@Mod`, โหลด `ModConfig`, ยิง `NewRegistryEvent`, `RegisterEvent` (common & client), `NetworkRegistry.setup()`, สั่งเริ่ม `NeoForge.EVENT_BUS` และส่งต่อ game events (`ItemEntityPickupEvent`, `PlayerXpEvent`, `LevelTickEvent`, `PlayerTickEvent`, `RegisterCommandsEvent`)

## สคริปต์สำคัญ
- `Install-To-Horizon-Launcher.bat` (`scripts/install-to-horizon-launcher.ps1`) — ติดตั้งครั้งเดียว ซิงค์ SDK และบิลด์ `horizon_jvm_bridge` ใน Official Horizon Launcher
- `Sync-Java-Mods.bat` (`scripts/sync-java-mods.ps1`) — ตรวจ dependency + รัน `HarvestCli` สร้าง `.hmod` (~10 วินาทีทุกครั้งที่เปลี่ยนมอด)
- `scripts/build-java.ps1` — คอมไพล์ `horizon-bridge-core.jar`, `horizon-adapter-fabric.jar`, และ `horizon-adapter-neoforge.jar` ด้วย JDK 25
- `scripts/package-release.ps1` — แพ็กชุดแจกจ่าย GPL-3.0 สะอาดลง `dist\` พร้อมตรวจกันไม่ให้มีไฟล์ Mojang หรือมอดบุคคลที่สามติดไป
