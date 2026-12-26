# คู่มือทดลองใช้งานและทดสอบเทียบ Minecraft 26.3 แท้ vs Horizon (JVM Bridge)

เอกสารนี้สอนการใช้งานระบบสะพาน **Hollowed-Out Real MC 26.3 + Embedded JVM + `horizon-mod-jvm`** ตั้งแต่การคอมไพล์ การรันทดสอบใน Sandbox แยก (ไม่แตะเซฟจริงของคุณ) ไปจนถึงการทดสอบเทียบพฤติกรรมกับ Minecraft 26.3 แท้ทีละขั้น

---

## 1. โครงสร้างโฟลเดอร์ที่ต้องรู้จัก

```text
<workspace>\
├── horizon-main\                         <-- โค้ดเกม Horizon (Rust)
│   ├── crates\horizon-mod-jvm\           <-- สะพานฝั่ง Rust (ฝัง JDK 25 jvm.dll + JNI + Hooks)
│   └── target\fast\horizon-client.exe    <-- ตัวเกมที่ build ด้วย --features jvm-bridge
│
└── horizon-jvm-bridge\                   <-- โฟลเดอร์งานสะพานฝั่ง Java & สคริปต์
    ├── bridge-core\                      <-- แกน Java 25 (ClassFile BytecodeTransformer, HollowClassLoader, MixinEngine)
    ├── adapter-fabric\                   <-- Fabric 26.3 Adapter + AutoContentHarvester (สมองดึงบล็อก/ไอเท็ม/โมเดล)
    ├── test-mods\horizon-ruby\           <-- ซอร์สโค้ดมอดทดสอบ Fabric 26.3 แท้
    ├── build\                            <-- ไฟล์ .jar ของสะพานที่คอมไพล์แล้ว
    │   ├── horizon-bridge-core.jar
    │   └── horizon-adapter-fabric.jar
    ├── sandbox\                          <-- พื้นที่ทดลองแยก (ไม่ยุ่งกับ %APPDATA%\horizon จริง!)
    │   ├── java-mods\                    <-- วางมอด Fabric 26.3 (.jar) ที่จะลองรันที่นี่
    │   └── horizon-home\                 <-- เซฟ/คอนฟิก/log ของการทดลอง
    ├── scripts\
    │   ├── build-java.ps1                <-- คอมไพล์ฝั่ง Java 25 (ใช้เวลา ~3 วินาที)
    │   ├── test-parity-java.ps1          <-- ทดสอบฝั่ง Java เดี่ยวๆ โดยไม่ต้องเปิดเกม
    │   └── run-horizon-sandbox.ps1       <-- เปิด Horizon พร้อม JVM Bridge ใน Sandbox
    └── backups\                          <-- ไฟล์ต้นฉบับของ Horizon ก่อนแก้ไข (สำรองไว้ย้อนกลับได้)
```

---

## 2. คำสั่งหลักที่ใช้ประจำ

### ก) แก้โค้ดฝั่ง Java แล้ว Build ใหม่ (~3 วินาที)
```powershell
& '<workspace>\horizon-jvm-bridge\scripts\build-java.ps1'
```

### ข) ทดสอบ Rust ↔ Embedded JVM แบบเร็ว (~6 วินาที ไม่ต้องเปิดหน้าต่างเกม)
```powershell
$env:HORIZON_GAME_BUILD_ID = 'local-jvm-bridge'
Set-Location '<workspace>\horizon-main'
cargo test -p horizon-mod-jvm -- --nocapture
```

### ค) Build ตัวเกม Horizon (ทำเฉพาะตอนแก้ฝั่ง Rust)
```powershell
$env:HORIZON_GAME_BUILD_ID = 'local-jvm-bridge'
Set-Location '<workspace>\horizon-main'
cargo build --profile fast -p horizon-game --features jvm-bridge
```

### ง) เปิดเกม Horizon จริงใน Sandbox (ไม่ยุ่งกับเซฟเดิมของคุณ)
```powershell
# เปิดแบบเห็นหน้าต่างเกมเต็ม (ข้ามขั้น build ถ้าเพิ่ง build ไปแล้ว)
& '<workspace>\horizon-jvm-bridge\scripts\run-horizon-sandbox.ps1' -SkipBuild

# หรือรันทดสอบอัตโนมัติแบบไม่แย่งหน้าจอ (--offscreen)
& '<workspace>\horizon-jvm-bridge\scripts\run-horizon-sandbox.ps1' -SkipBuild -Offscreen
```

---

## 3. การทดลองเทียบ side-by-side: Minecraft 26.3 แท้ vs Horizon

ใช้มอดเดียวกันเป๊ะคือ:
`<workspace>\horizon-jvm-bridge\sandbox\java-mods\horizon_ruby_test.jar`

### ขั้นตอนเตรียมฝั่ง Minecraft แท้
1. ติดตั้ง **Fabric Loader สำหรับ Minecraft 26.3** และวาง **Fabric API 26.3** ในโฟลเดอร์ `mods/` ของโปรไฟล์ Fabric 26.3
2. ก็อปปี้ `horizon_ruby_test.jar` ไปวางในโฟลเดอร์ `mods/` ของโปรไฟล์ Fabric 26.3
3. เปิดเกมและสร้างโลก Creative

### ขั้นตอนเปิดฝั่ง Horizon (JVM Bridge)
1. รันสคริปต์:
   ```powershell
   & '<workspace>\horizon-jvm-bridge\scripts\run-horizon-sandbox.ps1' -SkipBuild
   ```
2. Horizon จะบูต Embedded JDK 25, อ่าน `horizon_ruby_test.jar`, ใช้ `AutoContentHarvester` สร้างแพ็กเกจ Horizon 0.2 อัตโนมัติ, โหลดโมเดล/เท็กซ์เจอร์เข้า `wgpu` และเปิดโลก Creative `BridgeParityTest`

### เช็กลิสต์ 5 อย่างที่ลองทดสอบเทียบกันในเกมทั้ง 2 หน้าต่าง

| # | สิ่งที่ลองทำในเกม | ผลที่ควรเห็นเหมือนกันทั้ง Minecraft แท้ และ Horizon |
|---|---|---|
| **1** | พิมพ์ `/give @s horizon_ruby:ruby_block` และ `/give @s horizon_ruby:ruby_wand` | ได้บล็อกสีแดงทับทิมและไม้กายสิทธิ์ทับทิม โมเดลและเท็กซ์เจอร์โหลดจาก `.jar` เองอัตโนมัติ (`ruby_wand` stack สูงสุด 1 ชิ้น และชื่อสีฟ้า `RARE`) |
| **2** | วาง `horizon_ruby:ruby_block` ในที่มืด แล้วลองทุบ | บล็อกเปล่งแสงระดับ 7 (Auto-extracted จาก `lightLevel(s -> 7)`), แข็งระดับ 5.0 (`strength(5.0f, 6.0f)`), และตอนทุบขึ้นข้อความ `[HorizonRuby] Breaking ruby_block at ...` |
| **3** | วาง `minecraft:stone` แล้ว **คลิกขวา** ที่บล็อกหินนั้น | หินถูกเปลี่ยนเป็น `horizon_ruby:ruby_block` ทันที (`world.setBlock` ข้าม JNI กลับเข้า Rust!) พร้อมข้อความ `[HorizonRuby] Transmuted stone -> ruby_block ... (uses=1)` และเลข `uses` เพิ่มขึ้นเรื่อยๆ (ทดสอบ Fabric `AttachmentTarget` บน `ServerPlayer`) |
| **4** | พิมพ์แชทธรรมดา `hello` เทียบกับพิมพ์ `!ruby test` | `hello` ขึ้นแชทปกติ ส่วน `!ruby test` ถูกยกเลิกไม่ให้ขึ้นแชทสาธารณะ และมีข้อความตอบกลับ `[HorizonRuby] Magic ruby reply for: !ruby test` |
| **5** | เปิดดูไฟล์ log ที่ `sandbox\horizon-home\logs\latest.log` | เห็นบรรทัด `Horizon JVM Bridge active: 1 Java mod(s) ["horizon_ruby@1.0.0"], 1 block(s), 2 item(s), 1 routed mixin(s)` และเห็น `RubyDeathGuardMixin -> living_death` |

---

## 4. วิธีลองเอามอด Fabric 26.3 จริงตัวอื่นมาทดสอบกับ “สมอง” ของเรา
1. เอาไฟล์ `.jar` ของมอด Fabric 26.3 ไปวางใน `horizon-jvm-bridge\sandbox\java-mods\`
2. รันทดสอบเร็วฝั่ง Java ก่อนเพื่อดู Diagnostic Report:
   ```powershell
   & '<workspace>\horizon-jvm-bridge\scripts\test-parity-java.ps1'
   ```
3. อ่านผล `=== HARVEST SUMMARY ===`:
   - `loaded_mods`: มอดไหนบูตผ่าน
   - `failed_mods`: ถ้ามอดพัง จะบอกชื่อคลาส/เมธอดของ Fabric API หรือ MC 26.3 ที่ยังขาดชัดเจน
   - `blocks` / `items` / `block_entities` / `menus`: สิ่งที่สมองดึงออกมาได้อัตโนมัติ
   - `routed_mixins` vs `unmapped_mixins`: Mixin ตัวไหนโยงเข้า Horizon Hook แล้ว และตัวไหนยังต้องเพิ่มการรองรับ
