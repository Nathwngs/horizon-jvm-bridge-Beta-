# คู่มือนักพัฒนาและการทดสอบเทียบ (Minecraft 26.4.1 แท้ vs Horizon JVM Bridge)

> **ภาษา:** [English](HOW_TO_TEST_SIDE_BY_SIDE.md) | **ภาษาไทย**

เอกสารนี้สอนวิธีคอมไพล์สะพานฝั่ง Java จากซอร์สโค้ด การทดสอบมอด **Fabric และ NeoForge 26.4.1** บน **Official Horizon Launcher** และการอ่าน log เพื่อดีบักเวลาลองมอดใหม่ๆ

---

## 1. โครงสร้างโฟลเดอร์โปรเจกต์

```text
horizon-jvm-bridge\
├── bridge-core\                      <-- แกน Java 25 (HollowClassLoader, BytecodeTransformer, MixinEngine, HarvestCli)
├── adapter-fabric\                   <-- Fabric 26.4.1 Adapter + AutoContentHarvester + HollowClientRuntime + Virtual GUI
├── adapter-neoforge\                 <-- NeoForge 26.4.1 Adapter (@Mod, RegisterEvent, ModConfig, NeoForge.EVENT_BUS)
├── native-mod\horizon_jvm_bridge\    <-- ปลั๊กอิน Native Mod สำหรับ Official Horizon Launcher (Rust + JNI + mod_api)
├── test-mods\horizon-ruby\           <-- ซอร์สโค้ดมอดทดสอบตัวอย่าง (Fabric)
├── docs\                             <-- เอกสารสถาปัตยกรรมและคู่มือทดสอบ (EN / TH)
├── scripts\
│   ├── build-java.ps1                <-- คอมไพล์ฝั่ง Java 25 (~3 วินาที)
│   ├── install-to-horizon-launcher.ps1 <-- ติดตั้งครั้งแรก + รัน `horizon-launcher.exe native-build`
│   ├── sync-java-mods.ps1            <-- ตรวจ Dependency + รัน HarvestCli แพ็ก `.hmod` (~10 วินาที)
│   ├── package-release.ps1           <-- แพ็กไฟล์ `.zip` แจกจ่าย GPL-3.0 สะอาดลง `dist\`
│   └── test-parity-java.ps1          <-- ทดสอบฝั่ง Java แบบเร็วโดยไม่ต้องเปิดเกม
├── Install-To-Horizon-Launcher.bat   <-- ปุ่มติดตั้งครั้งแรก
└── Sync-Java-Mods.bat                <-- ปุ่มซิงค์มอด Java
```

---

## 2. คำสั่งหลักสำหรับนักพัฒนา

### ก) แก้โค้ดฝั่ง Java แล้วคอมไพล์ใหม่ (~3 วินาที)
ต้องมี **JDK 25** และ **Minecraft 26.4.1 แท้** ในเครื่อง (และโปรไฟล์ NeoForge 26.4.1 หากต้องการคอมไพล์ `adapter-neoforge`):
```powershell
.\scripts\build-java.ps1
```
ไฟล์ที่ได้จะอยู่ใน `build\`:
- `build\horizon-bridge-core.jar`
- `build\horizon-adapter-fabric.jar`
- `build\horizon-adapter-neoforge.jar` (สร้างให้อัตโนมัติเมื่อพบ NeoForge 26.4.1 ในเครื่อง)

### ข) ติดตั้ง / รีบิลด์ฝั่ง Rust Native Mod ใน Official Horizon Launcher (~60–90 วินาที)
ทำเฉพาะครั้งแรก ตอนแก้ไฟล์ `.rs` ใน `native-mod\horizon_jvm_bridge\src\` หรือตอน Horizon Launcher อัปเดตเวอร์ชันใหม่:
```powershell
# ปิดหน้าต่าง Official Horizon Launcher และตัวเกมก่อนทุกครั้ง
.\Install-To-Horizon-Launcher.bat
```

### ค) ซิงค์โค้ด Java ใหม่ หรือเพิ่ม/ลบมอด (~10 วินาที ไม่ต้องคอมไพล์ Rust ใหม่)
รันหลังคอมไพล์ Java (`build-java.ps1`) หรือหลังเพิ่ม/ลบไฟล์ `.jar` ใน `<Instance>\java-mods\`:
```powershell
.\Sync-Java-Mods.bat
```

### ง) แพ็กไฟล์ ZIP สำหรับปล่อย Release (`dist\`)
```powershell
.\scripts\package-release.ps1 -Mode NativeMod -Version 0.1.0
```

---

## 3. วิธีทดสอบเทียบ Side-by-Side: Minecraft 26.4.1 แท้ vs Official Horizon Launcher

1. **ฝั่งต้นฉบับ (Minecraft 26.4.1):**
   - สร้างโปรไฟล์ Fabric 26.4.1 หรือ NeoForge 26.4.1 ใน Official Minecraft / CurseForge Launcher แล้ววางไฟล์ `.jar` ของมอดในโฟลเดอร์ `mods\`
2. **ฝั่ง Horizon (Horizon JVM Bridge):**
   - วางไฟล์ `.jar` มอด **ตัวเดียวกันเป๊ะ** ใน `<HorizonInstance>\java-mods\` (เช่น `%APPDATA%\horizon\java-mods\`)
   - รัน `Sync-Java-Mods.bat` 1 รอบ (~10 วินาที)
   - เปิด **Official Horizon Launcher** แล้วกด **PLAY**
3. **เช็กลิสต์เทียบพฤติกรรมทั้ง 2 ฝั่ง:**
   - **บล็อกและไอเทม:** เช็กไอคอน โมเดล 3D ตอนวางพื้น สี tint ความแข็ง/แสง และ `DataComponents`
   - **สูตรคราฟต์และ Recipe Book:** เปิดโต๊ะคราฟต์ / Smithing Table หรือพิมพ์ `/recipe give @s *` เพื่อตรวจสูตรคราฟต์และแท็ก `#c:*`
   - **หน้าต่าง GUI และเมนู:** คลิกขวาบล็อก/ไอเทมมอดเพื่อตรวจการวาดผ่าน Virtual `HorizonGuiGraphics`, การหยิบวางช่องไอเทม, ช่องอัปเกรด, ปุ่มกด และช่องค้นหา
   - **อีเวนต์ในโลกและคำสั่ง:** ทดสอบการดูด/เก็บของตกพื้น, ลูกแก้ว XP, `inventoryTick`, สิ่งปลูกสร้าง worldgen และคำสั่ง `/` ของมอด

---

## 4. วิธีดีบักเวลานำมอดใหม่มาทดลอง

1. วางไฟล์ `.jar` ของมอด (พร้อมมอดไลบรารีที่ต้องใช้คู่กัน) ลงใน `<Instance>\java-mods\`
2. รัน `Sync-Java-Mods.bat` แล้วอ่านผลบนหน้าจอคอนโซล:
   - `[DEPENDENCY CHECK]` จะแจ้งทันทีหากขาดมอดเสริม ผิดตัวโหลด หรือผิดเวอร์ชัน MC
   - `[AutoContentHarvester]` จะสรุปจำนวนบล็อก ไอเทม BlockEntity เมนู โมเดล และสูตรคราฟต์ที่ดึงออกมาได้
   - `[MixinRouter]` จะระบุว่า Mixin ตัวไหนโยงเข้า Horizon Hook แล้ว และตัวไหนยัง `[unmapped]`
3. สำหรับ log ตอนเล่นจริงในเกม ให้เปิดดูที่ `<Instance>\logs\horizon-jvm-bridge.log`
4. หากเจอมอดที่ค้างหรือขาด hook/เมธอด สามารถเปิด GitHub Issue พร้อมแนบชื่อมอด เวอร์ชัน ตัวโหลด (Fabric/NeoForge) และบรรทัด error จาก `horizon-jvm-bridge.log` มาช่วยกันแก้ได้เลยครับ!
