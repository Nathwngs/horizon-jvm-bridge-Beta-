# Horizon JVM Bridge (Beta) ยํ้าว่าเบต้า

> **ภาษา:** [English](README.md) | **ภาษาไทย**
>
> **สัญญาอนุญาต (License):** [GNU General Public License v3.0 (GPL-3.0)](LICENSE) — นำโค้ดไปพัฒนาต่อได้อิสระ แต่หากแจกจ่ายต่อต้องเปิดซอร์สโค้ดภายใต้ GPL-3.0 เช่นเดียวกัน
>
> พัฒนาสำหรับ [Horizon](https://github.com/horizon-rust/horizon) (LGPL-3.0) โปรเจกต์นี้ **ไม่แจกจ่าย** ไฟล์เกมของ Mojang (`26.4.1.jar`) หรือไฟล์มอด `.jar` ของบุคคลที่สาม ผู้เล่นต้องมี Minecraft 26.4.1 แท้ในเครื่อง

สะพานกลางเปิดโค้ดสำหรับรันมอด **Fabric และ NeoForge (Minecraft 26.4.1)** บน **Official Horizon Launcher** (Rust Minecraft client/server) แบบ **100% Universal** (ไม่มีโค้ดเฉพาะเจาะจงมอดใด) ผ่านสถาปัตยกรรม **Hollowed-Out Real MC 26.4.1 + Embedded Java 25 JVM + AutoContentHarvester + Virtual Vulkan UI Bridge**

---

## วิธีติดตั้งและใช้งานสำหรับผู้เล่น (Official Horizon Launcher)

แพ็กเกจ Release เล็กกว่า **1 MB** (ไม่แจก `horizon-client.exe` แยก) และกด **PLAY ผ่าน Horizon Launcher ตัวทางการได้จริง**

### 1. สิ่งที่ต้องมีในเครื่องก่อนติดตั้ง
- **Official Horizon Launcher** ([playhorizon.dev](https://playhorizon.dev)) ที่อัปเดตเป็นเวอร์ชัน Minecraft **26.4.1**
- **Minecraft 26.4.1 แท้** (เปิดโหลดอย่างน้อย 1 ครั้งผ่าน Official Minecraft Launcher หรือ CurseForge Launcher)
  - หากจะใช้มอด **NeoForge 26.4.1** ให้ติดตั้งโปรไฟล์ NeoForge 26.4.1 ไว้ใน Minecraft / CurseForge Launcher อย่างน้อย 1 ครั้ง
- **Java 25** (ถ้าไม่มี ตัวติดตั้งจะถามดาวน์โหลด **Eclipse Temurin JRE 25** แบบ Portable ให้อัตโนมัติ)

### 2. ติดตั้งครั้งแรก (ทำครั้งเดียว)
1. ปิดหน้าต่าง **Official Horizon Launcher** และตัวเกม Horizon ก่อน
2. ดับเบิลคลิก **`Install-To-Horizon-Launcher.bat`**
   - ตรวจหา `horizon-launcher.exe`, Instance และเวอร์ชัน commit ของ Horizon อัตโนมัติ
   - ซิงค์ค่า `[native]` ให้ตรงกับเวอร์ชัน Horizon ในเครื่อง และสั่ง `horizon-launcher.exe native-build` คอมไพล์ปลั๊กอิน **`horizon_jvm_bridge`** (~60–90 วินาที ทำครั้งเดียว)
   - สร้างโฟลเดอร์ `java-mods\` ใน Instance ของคุณ และแสดงพาธเต็มให้เมื่อติดตั้งเสร็จ

### 3. วิธีลง / เพิ่ม / ลบ มอด Java (ใช้เวลา ~10 วินาที ไม่ต้องคอมไพล์ Rust ใหม่!)
1. วางไฟล์มอด **Fabric 26.4.1** หรือ **NeoForge 26.4.1** (`.jar`) ลงในโฟลเดอร์ `<Instance>\java-mods\`
   (เช่น `%APPDATA%\horizon\java-mods\` หรือ `%APPDATA%\horizon\instances\<ชื่อ>\java-mods\`)
2. ดับเบิลคลิก **`Sync-Java-Mods.bat`**
   - ตรวจสอบ Dependency / เวอร์ชันมอดอัตโนมัติ (แจ้งเตือนหากขาดมอดเสริมหรือผิดเวอร์ชัน MC)
   - สกัดบล็อก ไอเทม โมเดล 3D เท็กซ์เจอร์ สูตรคราฟต์ แท็ก `#c:*` และ worldgen ออกมาเป็นแพ็ก `<id>.hmod` ใน `horizon-mods\`
3. เปิด **Official Horizon Launcher** แล้วกด **PLAY** ได้เลย!

> **หมายเหตุ:** ไม่ต้องรัน `Sync-Java-Mods.bat` ทุกครั้งที่เปิดเครื่อง รันเฉพาะตอนเพิ่ม ลบ หรืออัปเดตไฟล์มอด `.jar` เท่านั้น

---

## สถานะและข้อจำกัดปัจจุบัน (v0.1.0) (รองรับแค่ Mod ไม่รองรับ Mod Pack)

- **รองรับ:**
  - บล็อก/ไอเทม/DataComponents/แท็ก `#c:*`/สูตรคราฟต์/Recipe Book
  - GUI ของมอดผ่าน Virtual `GuiGraphics` + ContainerMenu / Slot / Upgrade / Screen Events
  - World `ItemEntity` & `ExperienceOrb` bridge, `inventoryTick`, คำสั่ง Brigadier, Worldgen structures/pools
- **ข้อจำกัดที่ควรทราบ:**
  - **Custom 3D `BlockEntityRenderer` / `EntityRenderer` เฉพาะตัว:** มอดที่ใช้โค้ด OpenGL/Blaze3D วาดโมเดลพิเศษเอง (ไม่ใช่ JSON model) ยังไม่แสดงผลเต็มรูปแบบ
  - **สูตรอัปเกรดแบบเก็บ NBT บนโต๊ะคราฟต์ vanilla:** การคราฟต์อัปเกรดกระเป๋าบนโต๊ะคราฟต์จะได้กระเป๋าใบใหม่สะอาด (ควรเอาของออกก่อนอัปเกรด ส่วน Smithing Table เก็บ component เดิมตามปกติ)
  - **ไม่รองรับ Modpack ขนาดใหญ่** ในเวอร์ชัน 0.1.0 นี้ (เหมาะสำหรับทดลองลงมอดทีละตัวและช่วยกันพัฒนาต่อ)
  - หาก Horizon Launcher อัปเดตเวอร์ชันใหม่ ให้ปิดเกมแล้วรัน `Install-To-Horizon-Launcher.bat` ซ้ำ 1 รอบ

### มอดที่ผ่านการทดสอบหลัก (มีเพียง 2 มอด)
- **NeoForge 26.4.1:** `Sophisticated Backpacks` + `Sophisticated Core` (กระเป๋าทุกเทียร์, GUI + อัปเกรด Magnet/Pickup/Stack/Infinity, วางกระเป๋า 3D บนพื้นพร้อมสี, สูตรคราฟต์ & Recipe Book)
- **Fabric (26.3 / 26.4.1):** `Waystones` + `Balm` + `Shogi` (GUI วาร์ป, คัมภีร์, Survival, Worldgen หมู่บ้าน/กลางป่า, สูตรคราฟต์ & แท็ก `#c:*`)

---

## สำหรับนักพัฒนา (Build from Source & Contribute)

โครงสร้างซอร์สโค้ด:
- `bridge-core/` — ตัวโหลด ClassLoader (JDK 25 Class-File API), AccessWidener, Mixin weaver/router, `HarvestCli`
- `adapter-fabric/` — Hollowed-Out Real MC 26.4.1 runtime, Fabric API shim, `AutoContentHarvester`, Virtual `HorizonGuiGraphics`
- `adapter-neoforge/` — NeoForge 26.4.1 bootstrap (`@Mod`, `RegisterEvent`, `ModConfig`, `NeoForge.EVENT_BUS`, `NetworkRegistry`)
- `native-mod/horizon_jvm_bridge/` — ปลั๊กอิน Rust Native Mod สำหรับ Official Horizon Launcher (JNI + Horizon `mod_api` hooks)
- `scripts/` — สคริปต์บิลด์ ติดตั้ง ซิงค์ และแพ็กชุด Release

```powershell
# 1. คอมไพล์ Java 25 Bridge jars (ต้องมี JDK 25 + Minecraft 26.4.1 ในเครื่อง)
.\scripts\build-java.ps1

# 2. แพ็กชุดแจกจ่ายสำหรับผู้เล่น (สร้างโฟลเดอร์ + .zip สะอาดใน dist\ ไม่มีซอร์ส Java / ไม่มีไฟล์ Mojang)
.\scripts\package-release.ps1 -Mode NativeMod -Version 0.1.0
```

ยินดีต้อนรับ Issue, Pull Request และรายงานผลการทดสอบมอดใหม่ๆ ครับ!
ผมไม่มีเวลาในการทดสอบ และ ผมทำคนเดียวเลยอยากให้ทุกคนเอาไปทดลองได้ และ ผมอัพเดทตลอดแน่นอนขอบคุณคับ
