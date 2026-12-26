//! Synchronous, re-entrant thread-local Host frame stack.
//!
//! While Rust invokes a Java hook on the Server or Render thread, `ServerFrameGuard`
//! pushes a pointer to the active `&mut dyn ServerHost` onto this thread's stack.
//! When hollowed MC 26.3 bytecode calls back into Rust via JNI (`NativeBridge`),
//! the callback borrows the top frame safely on the exact same OS thread — supporting
//! arbitrary Rust -> JVM -> Rust -> JVM re-entrancy with zero locking overhead.

use mod_api::{
    BlockUpdateFlags, ClientHost, Compound, Identifier, ItemKey, ItemStack, MenuReplace,
    ParticleKey, ParticleOptions, ServerHost, SoundPlay, SoundSource, Tag, Text,
};
use serde::{Deserialize, Serialize};
use std::cell::RefCell;
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

thread_local! {
    static SERVER_FRAMES: RefCell<Vec<*mut dyn ServerHost>> = const { RefCell::new(Vec::new()) };
}

#[derive(Debug, Deserialize)]
struct MenuSlotDesc {
    slot: usize,
    item: String,
    #[serde(default = "default_one")]
    count: u32,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    lore: Vec<String>,
}

fn default_one() -> u32 {
    1
}

struct PendingMenuOpen {
    uuid: u128,
    rows: u8,
    title: String,
    slots_json: String,
}

struct PendingItemGive {
    uuid: u128,
    item_id: String,
    count: u32,
    custom_name: String,
    lore_json: String,
    glint: bool,
}

struct PendingItemGiveFull {
    uuid: u128,
    item_id: String,
    count: u32,
    damage: u32,
    patch_snbt: String,
    glint: bool,
}

struct PendingClientParticle {
    key: ParticleKey,
    pos: [f64; 3],
    delta: [f64; 3],
    speed: f64,
    count: i32,
}

struct PendingClientSound {
    sound_id: String,
    pos: [f64; 3],
    volume: f32,
    pitch: f32,
}

#[derive(Serialize)]
struct InventorySlotJson {
    slot: u32,
    id: String,
    count: u32,
    damage: u32,
    patch: String,
}

static PENDING_MENUS: Mutex<Vec<PendingMenuOpen>> = Mutex::new(Vec::new());
static PENDING_GIVES: Mutex<Vec<PendingItemGive>> = Mutex::new(Vec::new());
static PENDING_GIVES_FULL: Mutex<Vec<PendingItemGiveFull>> = Mutex::new(Vec::new());
static PENDING_CLIENT_PARTICLES: Mutex<Vec<PendingClientParticle>> = Mutex::new(Vec::new());
static PENDING_CLIENT_SOUNDS: Mutex<Vec<PendingClientSound>> = Mutex::new(Vec::new());
static PARTICLE_RNG: AtomicU64 = AtomicU64::new(0x9E37_79B9_7F4A_7C15);
static ITEM_KEYS: Mutex<Option<HashMap<String, ItemKey>>> = Mutex::new(None);
static PARTICLE_KEYS: Mutex<Option<HashMap<String, ParticleKey>>> = Mutex::new(None);

fn next_rand_signed() -> f64 {
    let mut x = PARTICLE_RNG.load(Ordering::Relaxed);
    if x == 0 {
        x = 0x9E37_79B9_7F4A_7C15;
    }
    x ^= x << 13;
    x ^= x >> 7;
    x ^= x << 17;
    PARTICLE_RNG.store(x, Ordering::Relaxed);
    // Map to [-1.0, 1.0]
    let unit = ((x >> 11) as f64) / ((1u64 << 53) as f64);
    (unit * 2.0) - 1.0
}

/// Flushes queued singleplayer local particles and sounds onto the Horizon ClientHost each client tick.
/// Horizon's `level.send_particles` / `level.play_sound` only broadcast to LAN guests, so singleplayer
/// effects MUST go through `ClientHost::add_particle` and `ClientHost::play_local_sound`.
pub fn flush_client_effects(host: &mut dyn ClientHost) {
    let particles: Vec<PendingClientParticle> = match PENDING_CLIENT_PARTICLES.lock() {
        Ok(mut q) if !q.is_empty() => core::mem::take(&mut *q),
        _ => Vec::new(),
    };
    if !particles.is_empty() {
        let mut submitted: usize = 0;
        let mut accepted: usize = 0;
        for p in particles {
            let opts = ParticleOptions::simple(p.key);
            if p.count <= 1 && p.speed == 0.0 {
                submitted += 1;
                if host.add_particle(&opts, p.pos, p.delta) {
                    accepted += 1;
                }
            } else {
                let n = p.count.clamp(1, 64);
                for _ in 0..n {
                    let px = p.pos[0] + next_rand_signed() * p.delta[0];
                    let py = p.pos[1] + next_rand_signed() * p.delta[1];
                    let pz = p.pos[2] + next_rand_signed() * p.delta[2];
                    let vx = next_rand_signed() * p.speed;
                    let vy = next_rand_signed() * p.speed;
                    let vz = next_rand_signed() * p.speed;
                    submitted += 1;
                    if host.add_particle(&opts, [px, py, pz], [vx, vy, vz]) {
                        accepted += 1;
                    }
                }
            }
        }
        if submitted > 0 && accepted == 0 {
            log::warn!(
                "[horizon-jvm] ClientHost::add_particle rejected all {submitted} queued particle(s)"
            );
        } else if accepted > 0 {
            log::debug!(
                "[horizon-jvm] Flushed {accepted}/{submitted} client particle(s) (live={})",
                host.particle_count()
            );
        }
    }

    let sounds: Vec<PendingClientSound> = match PENDING_CLIENT_SOUNDS.lock() {
        Ok(mut q) if !q.is_empty() => core::mem::take(&mut *q),
        _ => Vec::new(),
    };
    for s in sounds {
        let mut play = SoundPlay::at(&s.sound_id, SoundSource::Players, s.pos);
        play.volume = s.volume.clamp(0.0, 16.0);
        play.pitch = s.pitch.clamp(0.5, 2.0);
        let _ = host.play_local_sound(&play, 0);
    }
}

pub fn register_item_key(id: String, key: ItemKey) {
    if let Ok(mut guard) = ITEM_KEYS.lock() {
        guard.get_or_insert_with(HashMap::new).insert(id, key);
    }
}

pub(crate) fn lookup_item_key(id: &str) -> Option<ItemKey> {
    if let Some(key) = mod_api::__private::item_key(id) {
        return Some(key);
    }
    if !id.contains(':') {
        let qualified = format!("minecraft:{id}");
        if let Some(key) = mod_api::__private::item_key(&qualified) {
            return Some(key);
        }
    }
    ITEM_KEYS
        .lock()
        .ok()
        .and_then(|guard| guard.as_ref().and_then(|m| m.get(id).copied()))
}

pub(crate) fn lookup_item_key_on<H: mod_api::Host + ?Sized>(host: &H, id: &str) -> Option<ItemKey> {
    if let Some(key) = lookup_item_key(id) {
        return Some(key);
    }
    let ident = if id.contains(':') {
        Identifier::parse(id).ok()?
    } else {
        Identifier::from_parts("minecraft", id).ok()?
    };
    let key = host.item_key(&ident)?;
    register_item_key(id.to_owned(), key);
    Some(key)
}

pub fn register_particle_key(id: String, key: ParticleKey) {
    if let Ok(mut guard) = PARTICLE_KEYS.lock() {
        guard.get_or_insert_with(HashMap::new).insert(id, key);
    }
}

pub(crate) fn lookup_particle_key(id: &str) -> Option<ParticleKey> {
    if let Some(key) = mod_api::__private::particle_named_key(id) {
        return Some(key);
    }
    if !id.contains(':') {
        let qualified = format!("minecraft:{id}");
        if let Some(key) = mod_api::__private::particle_named_key(&qualified) {
            return Some(key);
        }
    }
    PARTICLE_KEYS
        .lock()
        .ok()
        .and_then(|guard| guard.as_ref().and_then(|m| m.get(id).copied()))
}

pub struct ServerFrameGuard {
    _private: (),
}

impl ServerFrameGuard {
    /// Safety: caller must keep the guard on the stack strictly within the lifetime of `host`.
    pub unsafe fn push(host: &mut dyn ServerHost) -> Self {
        let raw: *mut dyn ServerHost = unsafe { core::mem::transmute(host as *mut dyn ServerHost) };
        SERVER_FRAMES.with(|stack| stack.borrow_mut().push(raw));
        Self { _private: () }
    }
}

impl Drop for ServerFrameGuard {
    fn drop(&mut self) {
        SERVER_FRAMES.with(|stack| {
            let _ = stack.borrow_mut().pop();
        });
    }
}

pub fn with_server_host<R>(f: impl FnOnce(&mut dyn ServerHost) -> R) -> Option<R> {
    let raw = SERVER_FRAMES.with(|stack| stack.borrow().last().copied())?;
    let host = unsafe { &mut *raw };
    Some(f(host))
}

// ---- Concrete Horizon Host operations called from JNI callbacks ----

pub fn host_get_block_state(dimension: &str, x: i32, y: i32, z: i32) -> Option<String> {
    with_server_host(|host| {
        let level = find_level(host, dimension)?;
        let state = level.block_state(host, [x, y, z])?;
        host.block_state_string(state)
    })
    .flatten()
}

pub fn host_set_block_state(
    dimension: &str,
    x: i32,
    y: i32,
    z: i32,
    state_spec: &str,
    flags: i32,
) -> bool {
    with_server_host(|host| {
        let Some(level) = find_level(host, dimension) else {
            return false;
        };
        let Some(state) = host.block_state_id(state_spec) else {
            return false;
        };
        let mut update_flags = BlockUpdateFlags::NONE;
        if flags & 1 != 0 {
            update_flags = update_flags | BlockUpdateFlags::NEIGHBORS;
        }
        if flags & 2 != 0 {
            update_flags = update_flags | BlockUpdateFlags::CLIENTS;
        }
        if flags & 4 != 0 {
            update_flags = update_flags | BlockUpdateFlags::INVISIBLE;
        }
        if flags & 16 != 0 {
            update_flags = update_flags | BlockUpdateFlags::KNOWN_SHAPE;
        }
        level
            .set_block(host, [x, y, z], state, update_flags)
            .unwrap_or(false)
    })
    .unwrap_or(false)
}

pub fn host_player_tell(uuid_hi: i64, uuid_lo: i64, text: &str, overlay: bool) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let Some(player) = resolve_player(host, uuid) else {
            return false;
        };
        let msg = Text::literal(text.to_owned());
        if overlay {
            player.action_bar(host, msg).unwrap_or(false)
        } else {
            player.tell(host, msg).unwrap_or(false)
        }
    })
    .unwrap_or(false)
}

pub fn host_server_broadcast(text: &str) -> bool {
    with_server_host(|host| host.messages().broadcast(Text::literal(text.to_owned())).is_ok())
        .unwrap_or(false)
}

pub fn host_get_player_pos(uuid_hi: i64, uuid_lo: i64) -> Option<[f64; 5]> {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let player = resolve_player(host, uuid)?;
        let pos = player.entity().position(&*host)?;
        let rot = player.entity().rotation(&*host).unwrap_or([0.0, 0.0]);
        Some([pos[0], pos[1], pos[2], f64::from(rot[0]), f64::from(rot[1])])
    })
    .flatten()
}

pub fn host_play_sound(
    dimension: &str,
    sound_id: &str,
    x: f64,
    y: f64,
    z: f64,
    volume: f32,
    pitch: f32,
) -> bool {
    if !sound_id.is_empty() {
        if let Ok(mut q) = PENDING_CLIENT_SOUNDS.lock() {
            if q.len() < 64 {
                q.push(PendingClientSound {
                    sound_id: sound_id.to_owned(),
                    pos: [x, y, z],
                    volume,
                    pitch,
                });
            }
        }
    }
    let lan_ok = with_server_host(|host| {
        let Some(level) = find_level(host, dimension) else {
            return false;
        };
        level.play_sound(host, sound_id, [x, y, z], SoundSource::Players, volume, pitch)
    })
    .unwrap_or(false);
    lan_ok || !sound_id.is_empty()
}

#[allow(clippy::too_many_arguments)]
pub fn host_spawn_particles(
    dimension: &str,
    particle_id: &str,
    x: f64,
    y: f64,
    z: f64,
    dx: f64,
    dy: f64,
    dz: f64,
    speed: f64,
    count: i32,
) -> bool {
    let key = lookup_particle_key(particle_id)
        .or_else(|| lookup_particle_key("minecraft:portal"));
    let Some(key) = key else {
        return false;
    };
    if let Ok(mut q) = PENDING_CLIENT_PARTICLES.lock() {
        if q.len() < 2048 {
            q.push(PendingClientParticle {
                key,
                pos: [x, y, z],
                delta: [dx, dy, dz],
                speed,
                count,
            });
        }
    }
    let _ = with_server_host(|host| {
        let Some(level) = find_level(host, dimension) else {
            return false;
        };
        let opts = ParticleOptions::simple(key);
        level.send_particles(host, &opts, None, [x, y, z], [dx, dy, dz], speed, count.max(1))
    });
    true
}

pub fn host_teleport_entity(
    uuid_hi: i64,
    uuid_lo: i64,
    dimension: &str,
    x: f64,
    y: f64,
    z: f64,
    yaw: f32,
    pitch: f32,
) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let Some(player) = resolve_player(host, uuid) else {
            return false;
        };
        let current_dim = player
            .dimension(&*host)
            .map(|id| id.to_string())
            .unwrap_or_else(|| "minecraft:overworld".to_owned());
        let target_dim = if dimension.is_empty() {
            current_dim.as_str()
        } else {
            dimension
        };
        if target_dim == current_dim {
            player
                .entity()
                .teleport_to(host, [x, y, z], Some([yaw, pitch]))
        } else {
            player
                .entity()
                .teleport_to_level(host, target_dim, [x, y, z], Some([yaw, pitch]))
        }
    })
    .unwrap_or(false)
}

pub fn host_give_item_with_meta(
    uuid_hi: i64,
    uuid_lo: i64,
    item_id: &str,
    count: i32,
    custom_name: &str,
    lore_json: &str,
    glint: bool,
) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    let cnt = count.max(1) as u32;
    let given_now = with_server_host(|host| {
        try_give_item_now(host, uuid, item_id, cnt, custom_name, lore_json, glint)
    })
    .unwrap_or(false);
    if !given_now {
        if let Ok(mut q) = PENDING_GIVES.lock() {
            q.push(PendingItemGive {
                uuid,
                item_id: item_id.to_owned(),
                count: cnt,
                custom_name: custom_name.to_owned(),
                lore_json: lore_json.to_owned(),
                glint,
            });
        }
    }
    true
}

fn try_give_item_now(
    host: &mut dyn ServerHost,
    uuid: u128,
    item_id: &str,
    count: u32,
    custom_name: &str,
    lore_json: &str,
    glint: bool,
) -> bool {
    let Some(player) = resolve_player(host, uuid) else {
        return false;
    };
    let Some(key) = lookup_item_key_on(&*host, item_id) else {
        log::warn!("[horizon-jvm] host_give_item: unknown item `{item_id}`");
        return false;
    };
    let Some(mut stack) = ItemStack::new(key, count.max(1)) else {
        return false;
    };
    if glint {
        let mut patch = Compound::new();
        patch.insert("minecraft:enchantment_glint_override".into(), Tag::Byte(1));
        let _ = stack.set_components(patch);
    }
    let name_text = (!custom_name.is_empty()).then(|| Text::literal(custom_name.to_owned()));
    let lore_lines: Vec<String> = serde_json::from_str(lore_json).unwrap_or_default();
    let lore_texts: Vec<Text> = lore_lines.into_iter().map(Text::literal).collect();
    if name_text.is_some() || !lore_texts.is_empty() {
        let _ = stack.set_display(&*host, name_text.as_ref(), &lore_texts);
    }
    match player.give_stack(host, stack) {
        Ok(()) => {
            log::info!("[horizon-jvm] Gave {item_id} x{count} (glint={glint}) to player");
            true
        }
        Err(e) => {
            log::debug!("[horizon-jvm] Deferred give {item_id} x{count} ({e:?})");
            false
        }
    }
}

/// Extract the SNBT-encoded MC 26.3 DataComponentPatch stored inside Horizon's `minecraft:custom_data`.
pub fn extract_item_patch(stack: &ItemStack) -> String {
    let Some(comps) = stack.components() else {
        return String::new();
    };
    let nbt = comps.as_nbt();
    let Some(Tag::Compound(custom_data)) = nbt.get(&"minecraft:custom_data".into()) else {
        return String::new();
    };
    match custom_data.get(&"horizon_jvm_patch".into()) {
        Some(Tag::String(s)) => s.to_string_lossy(),
        _ => String::new(),
    }
}

/// Build a Horizon `ItemStack` carrying lossless MC 26.3 `DataComponentPatch` inside `minecraft:custom_data`.
pub fn build_horizon_stack(
    item_id: &str,
    count: u32,
    damage: u32,
    patch_snbt: &str,
    glint: bool,
) -> Option<ItemStack> {
    if count == 0 || item_id.is_empty() || item_id == "minecraft:air" {
        return None;
    }
    let key = lookup_item_key(item_id)?;
    build_horizon_stack_with_key(key, count, damage, patch_snbt, glint)
}

pub(crate) fn build_horizon_stack_on<H: mod_api::Host + ?Sized>(
    host: &H,
    item_id: &str,
    count: u32,
    damage: u32,
    patch_snbt: &str,
    glint: bool,
) -> Option<ItemStack> {
    if count == 0 || item_id.is_empty() || item_id == "minecraft:air" {
        return None;
    }
    let key = lookup_item_key_on(host, item_id)?;
    build_horizon_stack_with_key(key, count, damage, patch_snbt, glint)
}

fn build_horizon_stack_with_key(
    key: ItemKey,
    count: u32,
    damage: u32,
    patch_snbt: &str,
    glint: bool,
) -> Option<ItemStack> {
    let mut stack = ItemStack::new(key, count)?;
    if damage > 0 {
        stack.set_damage(damage);
    }
    let mut patch = Compound::new();
    if !patch_snbt.is_empty() {
        let mut custom_data = Compound::new();
        custom_data.insert(
            "horizon_jvm_patch".into(),
            Tag::String(patch_snbt.into()),
        );
        patch.insert("minecraft:custom_data".into(), Tag::Compound(custom_data));
    }
    if glint {
        patch.insert("minecraft:enchantment_glint_override".into(), Tag::Byte(1));
    }
    if !patch.is_empty() {
        let _ = stack.set_components(patch);
    }
    Some(stack)
}

pub fn host_give_item_full(
    uuid_hi: i64,
    uuid_lo: i64,
    item_id: &str,
    count: i32,
    damage: i32,
    patch_snbt: &str,
    glint: bool,
) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    let cnt = count.max(1) as u32;
    let dmg = damage.max(0) as u32;
    let given_now = with_server_host(|host| {
        try_give_item_full_now(host, uuid, item_id, cnt, dmg, patch_snbt, glint)
    })
    .unwrap_or(false);
    if !given_now {
        if let Ok(mut q) = PENDING_GIVES_FULL.lock() {
            q.push(PendingItemGiveFull {
                uuid,
                item_id: item_id.to_owned(),
                count: cnt,
                damage: dmg,
                patch_snbt: patch_snbt.to_owned(),
                glint,
            });
        }
    }
    true
}

fn try_give_item_full_now(
    host: &mut dyn ServerHost,
    uuid: u128,
    item_id: &str,
    count: u32,
    damage: u32,
    patch_snbt: &str,
    glint: bool,
) -> bool {
    let Some(player) = resolve_player(host, uuid) else {
        return false;
    };
    let Some(stack) = build_horizon_stack_on(&*host, item_id, count, damage, patch_snbt, glint) else {
        log::warn!("[horizon-jvm] host_give_item_full: unknown or empty item `{item_id}`");
        return false;
    };
    match player.give_stack(host, stack) {
        Ok(()) => {
            log::info!(
                "[horizon-jvm] Gave {item_id} x{count} (dmg={damage}, glint={glint}, patch_len={}) to player",
                patch_snbt.len()
            );
            true
        }
        Err(e) => {
            log::debug!("[horizon-jvm] Deferred give_full {item_id} x{count} ({e:?})");
            false
        }
    }
}

#[allow(clippy::too_many_arguments)]
pub fn host_set_hand_item(
    uuid_hi: i64,
    uuid_lo: i64,
    hand_ord: i32,
    item_id: &str,
    count: i32,
    damage: i32,
    patch_snbt: &str,
    glint: bool,
) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let Some(player) = resolve_player(host, uuid) else {
            return false;
        };
        let slot: u32 = if (hand_ord & 1) == 1 {
            40 // Offhand
        } else {
            player.selected_slot(&*host).unwrap_or(0) as u32
        };
        let opt_stack = if count <= 0 || item_id.is_empty() || item_id == "minecraft:air" {
            None
        } else {
            build_horizon_stack_on(&*host, item_id, count as u32, damage.max(0) as u32, patch_snbt, glint)
        };
        player.set_inventory_slot(host, slot, opt_stack).is_ok()
    })
    .unwrap_or(false)
}

pub fn host_set_item_cooldown(uuid_hi: i64, uuid_lo: i64, group: &str, ticks: i32) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let Some(player) = resolve_player(host, uuid) else {
            return false;
        };
        player.set_item_cooldown(host, group, ticks)
    })
    .unwrap_or(false)
}

pub fn host_remove_item_cooldown(uuid_hi: i64, uuid_lo: i64, group: &str) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let Some(player) = resolve_player(host, uuid) else {
            return false;
        };
        player.remove_item_cooldown(host, group)
    })
    .unwrap_or(false)
}

pub fn host_is_player_creative(uuid_hi: i64, uuid_lo: i64) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        resolve_player(host, uuid)
            .and_then(|p| p.is_creative(&*host))
            .unwrap_or(true)
    })
    .unwrap_or(true)
}

/// Returns player survival vitals as a compact CSV string:
/// `xp_level,xp_progress,xp_total,food_level,saturation,exhaustion,creative_u8,dimension`
pub fn host_get_player_vitals(uuid_hi: i64, uuid_lo: i64) -> Option<String> {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let player = resolve_player(host, uuid)?;
        let xp = player.experience(&*host);
        let food = player.food(&*host);
        let creative = player.is_creative(&*host).unwrap_or(true);
        let dim = player
            .dimension(&*host)
            .map(|id| id.to_string())
            .unwrap_or_else(|| "minecraft:overworld".to_owned());
        let (xp_level, xp_progress, xp_total) = match xp {
            Some(e) => (e.level, e.progress, e.total),
            None => (0, 0.0, 0),
        };
        let (food_level, saturation, exhaustion) = match food {
            Some(f) => (f.level, f.saturation, f.exhaustion),
            None => (20, 5.0, 0.0),
        };
        let creative_u8 = u8::from(creative);
        Some(format!(
            "{xp_level},{xp_progress},{xp_total},{food_level},{saturation},{exhaustion},{creative_u8},{dim}"
        ))
    })
    .flatten()
}

pub fn host_set_player_experience(
    uuid_hi: i64,
    uuid_lo: i64,
    level: i32,
    points_in_level: i32,
) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let Some(player) = resolve_player(host, uuid) else {
            return false;
        };
        let lvl_ok = player.set_experience_levels(host, level.max(0));
        let pts_ok = player.set_experience_points(host, points_in_level.max(0));
        lvl_ok || pts_ok
    })
    .unwrap_or(false)
}

pub fn host_set_player_food(
    uuid_hi: i64,
    uuid_lo: i64,
    food_level: i32,
    saturation: f32,
    exhaustion: f32,
) -> bool {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let Some(player) = resolve_player(host, uuid) else {
            return false;
        };
        let a = player.set_food_level(host, food_level);
        let b = player.set_saturation(host, saturation);
        let c = player.set_exhaustion(host, exhaustion);
        a || b || c
    })
    .unwrap_or(false)
}

pub fn host_get_level_seed(dimension: &str) -> i64 {
    with_server_host(|host| {
        find_level(host, dimension)
            .and_then(|lvl| lvl.seed(&*host))
            .unwrap_or(0)
    })
    .unwrap_or(0)
}

/// Scans downward at `(x, z)` in `dimension` to find the first solid surface Y with 2 air blocks above it,
/// and returns `"surface_y,biome_id"` in a single JNI round-trip.
pub fn host_find_surface(dimension: &str, x: i32, z: i32) -> Option<String> {
    with_server_host(|host| {
        let level = find_level(host, dimension)?;
        let (min_y, total_h) = level.height(&*host).unwrap_or((-64, 384));
        let max_y = (min_y + total_h - 1).min(200);
        let start_y = if dimension == "minecraft:the_nether" {
            120.min(max_y)
        } else {
            max_y
        };
        let mut surface_y = if dimension == "minecraft:the_nether" { 64 } else { 64 };
        let mut air_above = 0u32;
        for y in (min_y..=start_y).rev() {
            let Some(st) = level.block_state(host, [x, y, z]) else {
                continue;
            };
            let spec = host.block_state_string(st).unwrap_or_default();
            let is_air = spec.is_empty()
                || spec == "minecraft:air"
                || spec == "minecraft:cave_air"
                || spec == "minecraft:void_air";
            if is_air {
                air_above = air_above.saturating_add(1);
            } else if air_above >= 2 && !spec.starts_with("minecraft:water") && !spec.starts_with("minecraft:lava") {
                surface_y = y + 1;
                break;
            } else {
                air_above = 0;
            }
        }
        let biome = level
            .biome_at(&*host, [x, surface_y, z])
            .unwrap_or_else(|| "minecraft:plains".to_owned());
        Some(format!("{surface_y},{biome}"))
    })
    .flatten()
}

pub fn host_get_player_inventory_json(uuid_hi: i64, uuid_lo: i64) -> String {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let Some(player) = resolve_player(host, uuid) else {
            return "[]".to_owned();
        };
        let Some(slots) = player.inventory_slots(&*host) else {
            return "[]".to_owned();
        };
        let mut out = Vec::new();
        for (slot, stack) in slots {
            if slot >= 36 {
                continue;
            }
            let id = stack.item().id(&*host).to_owned();
            let count = stack.count();
            if count == 0 || id == "minecraft:air" {
                continue;
            }
            out.push(InventorySlotJson {
                slot,
                id,
                count,
                damage: stack.damage(),
                patch: extract_item_patch(&stack),
            });
        }
        serde_json::to_string(&out).unwrap_or_else(|_| "[]".to_owned())
    })
    .unwrap_or_else(|| "[]".to_owned())
}

#[allow(clippy::too_many_arguments)]
pub fn host_set_inventory_slot(
    uuid_hi: i64,
    uuid_lo: i64,
    slot: i32,
    item_id: &str,
    count: i32,
    damage: i32,
    patch_snbt: &str,
    glint: bool,
) -> bool {
    if !(0..=42).contains(&slot) {
        return false;
    }
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    with_server_host(|host| {
        let Some(player) = resolve_player(host, uuid) else {
            return false;
        };
        let opt_stack = if count <= 0 || item_id.is_empty() || item_id == "minecraft:air" {
            None
        } else {
            build_horizon_stack_on(&*host, item_id, count as u32, damage.max(0) as u32, patch_snbt, glint)
        };
        player.set_inventory_slot(host, slot as u32, opt_stack).is_ok()
    })
    .unwrap_or(false)
}

#[derive(Serialize)]
struct GroundItemJson {
    id: u32,
    x: f64,
    y: f64,
    z: f64,
    item: String,
    count: u32,
    damage: u32,
    patch: String,
    delay: i32,
    age: i32,
}

#[derive(Serialize)]
struct GroundOrbJson {
    id: u32,
    x: f64,
    y: f64,
    z: f64,
    value: i32,
    count: u32,
}

#[allow(clippy::too_many_arguments)]
pub fn host_query_item_entities_json(
    dimension: &str,
    min_x: f64,
    min_y: f64,
    min_z: f64,
    max_x: f64,
    max_y: f64,
    max_z: f64,
) -> String {
    with_server_host(|host| {
        let Some(level) = find_level(host, dimension) else {
            return "[]".to_owned();
        };
        let Some(entities) = level.entities_in(&*host, [min_x, min_y, min_z], [max_x, max_y, max_z]) else {
            return "[]".to_owned();
        };
        let mut out = Vec::new();
        for e in entities {
            let Some(ie) = host.item_entity(e) else {
                continue;
            };
            let Some(stack) = ie.stack(&*host) else {
                continue;
            };
            let count = stack.count();
            if count == 0 {
                continue;
            }
            let item = stack.item().id(&*host).to_owned();
            if item.is_empty() || item == "minecraft:air" {
                continue;
            }
            let pos = e.position(&*host).unwrap_or([0.0, 0.0, 0.0]);
            out.push(GroundItemJson {
                id: e.id(),
                x: pos[0],
                y: pos[1],
                z: pos[2],
                item,
                count,
                damage: stack.damage(),
                patch: extract_item_patch(&stack),
                delay: ie.pickup_delay(&*host).unwrap_or(0),
                age: ie.age(&*host).unwrap_or(0),
            });
        }
        serde_json::to_string(&out).unwrap_or_else(|_| "[]".to_owned())
    })
    .unwrap_or_else(|| "[]".to_owned())
}

#[allow(clippy::too_many_arguments)]
pub fn host_query_xp_orbs_json(
    dimension: &str,
    min_x: f64,
    min_y: f64,
    min_z: f64,
    max_x: f64,
    max_y: f64,
    max_z: f64,
) -> String {
    with_server_host(|host| {
        let orbs = host.experience_orbs(dimension, [min_x, min_y, min_z], [max_x, max_y, max_z]);
        if orbs.is_empty() {
            return "[]".to_owned();
        }
        let out: Vec<GroundOrbJson> = orbs
            .into_iter()
            .filter(|o| o.value > 0 && o.count > 0)
            .map(|o| GroundOrbJson {
                id: o.id,
                x: o.position[0],
                y: o.position[1],
                z: o.position[2],
                value: o.value,
                count: o.count,
            })
            .collect();
        serde_json::to_string(&out).unwrap_or_else(|_| "[]".to_owned())
    })
    .unwrap_or_else(|| "[]".to_owned())
}

pub fn host_update_item_entity(
    entity_id: i32,
    item_id: &str,
    count: i32,
    damage: i32,
    patch_snbt: &str,
    glint: bool,
) -> bool {
    if entity_id <= 0 {
        return false;
    }
    with_server_host(|host| {
        let Some(ent) = host.entity(entity_id as u32) else {
            return false;
        };
        if count <= 0 || item_id.is_empty() || item_id == "minecraft:air" {
            return ent.discard(host);
        }
        let Some(ie) = host.item_entity(ent) else {
            return false;
        };
        let Some(stack) = build_horizon_stack_on(&*host, item_id, count as u32, damage.max(0) as u32, patch_snbt, glint) else {
            return ent.discard(host);
        };
        ie.set_stack(host, stack).unwrap_or(false)
    })
    .unwrap_or(false)
}

pub fn host_discard_entity(entity_id: i32) -> bool {
    if entity_id <= 0 {
        return false;
    }
    with_server_host(|host| {
        let Some(ent) = host.entity(entity_id as u32) else {
            return false;
        };
        ent.discard(host)
    })
    .unwrap_or(false)
}

#[allow(clippy::too_many_arguments)]
pub fn host_spawn_item_entity(
    dimension: &str,
    x: f64,
    y: f64,
    z: f64,
    item_id: &str,
    count: i32,
    damage: i32,
    patch_snbt: &str,
    glint: bool,
) -> bool {
    if count <= 0 || item_id.is_empty() || item_id == "minecraft:air" {
        return false;
    }
    with_server_host(|host| {
        let Some(stack) = build_horizon_stack_on(&*host, item_id, count as u32, damage.max(0) as u32, patch_snbt, glint) else {
            return false;
        };
        let Some(level) = find_level(host, dimension) else {
            return false;
        };
        level
            .spawn_item(host, x, y, z, stack, 10)
            .ok()
            .flatten()
            .is_some()
    })
    .unwrap_or(false)
}

/// Queue a Horizon native chest menu open for the next server tick so it never collides
/// with swapped-in player state during `use_item_on_block` / `right_click_item`.
pub fn host_open_chest_menu(
    uuid_hi: i64,
    uuid_lo: i64,
    rows: i32,
    title: &str,
    slots_json: &str,
) -> i32 {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    let clamped_rows = rows.clamp(1, 6) as u8;
    if let Ok(mut q) = PENDING_MENUS.lock() {
        q.push(PendingMenuOpen {
            uuid,
            rows: clamped_rows,
            title: title.to_owned(),
            slots_json: slots_json.to_owned(),
        });
    }
    1
}

/// Flush any queued item gives and chest menu opens on `server_tick` when player state is unswapped.
pub fn flush_pending_menus(host: &mut dyn ServerHost) {
    let pending_gives: Vec<PendingItemGive> = match PENDING_GIVES.lock() {
        Ok(mut q) if !q.is_empty() => core::mem::take(&mut *q),
        _ => Vec::new(),
    };
    for g in pending_gives {
        let _ = try_give_item_now(
            host,
            g.uuid,
            &g.item_id,
            g.count,
            &g.custom_name,
            &g.lore_json,
            g.glint,
        );
    }
    let pending_gives_full: Vec<PendingItemGiveFull> = match PENDING_GIVES_FULL.lock() {
        Ok(mut q) if !q.is_empty() => core::mem::take(&mut *q),
        _ => Vec::new(),
    };
    for g in pending_gives_full {
        let _ = try_give_item_full_now(
            host,
            g.uuid,
            &g.item_id,
            g.count,
            g.damage,
            &g.patch_snbt,
            g.glint,
        );
    }
    let pending: Vec<PendingMenuOpen> = match PENDING_MENUS.lock() {
        Ok(mut q) if !q.is_empty() => core::mem::take(&mut *q),
        _ => return,
    };
    for req in pending {
        let Some(player) = resolve_player(host, req.uuid) else {
            continue;
        };
        let total_slots = usize::from(req.rows) * 9;
        let mut items: Vec<Option<ItemStack>> = vec![None; total_slots];
        if let Ok(descs) = serde_json::from_str::<Vec<MenuSlotDesc>>(&req.slots_json) {
            for d in descs {
                if d.slot >= total_slots {
                    continue;
                }
                let key = lookup_item_key_on(&*host, &d.item)
                    .or_else(|| lookup_item_key_on(&*host, "minecraft:lodestone"))
                    .or_else(|| lookup_item_key_on(&*host, "minecraft:compass"));
                let Some(key) = key else {
                    continue;
                };
                if let Some(mut stack) = ItemStack::new(key, d.count.max(1)) {
                    let name_text = d.name.as_deref().map(|n| Text::literal(n.to_owned()));
                    let lore_texts: Vec<Text> = d.lore.into_iter().map(Text::literal).collect();
                    let _ = stack.set_display(&*host, name_text.as_ref(), &lore_texts);
                    items[d.slot] = Some(stack);
                }
            }
        }
        match host.open_menu(
            player.uuid(),
            req.rows,
            Text::literal(req.title.clone()),
            items,
            MenuReplace::CloseFirst,
        ) {
            Ok(Some(win)) => {
                log::info!(
                    "[horizon-jvm] Opened Horizon chest menu `{}` (window={win}, rows={})",
                    req.title,
                    req.rows
                );
            }
            Ok(None) => {
                log::warn!("[horizon-jvm] Menu `{}` open was cancelled", req.title);
            }
            Err(e) => {
                log::warn!("[horizon-jvm] Menu `{}` open error: {e:?}", req.title);
            }
        }
    }
}

pub fn host_close_menu(uuid_hi: i64, uuid_lo: i64) {
    let uuid = combine_uuid(uuid_hi, uuid_lo);
    let _ = with_server_host(|host| {
        if let Some(player) = resolve_player(host, uuid) {
            host.close_menu(player.uuid());
        }
    });
}

fn combine_uuid(uuid_hi: i64, uuid_lo: i64) -> u128 {
    ((uuid_hi as u64 as u128) << 64) | (uuid_lo as u64 as u128)
}

fn resolve_player(host: &dyn ServerHost, uuid: u128) -> Option<mod_api::PlayerRef> {
    if uuid != 0 {
        host.player(uuid)
    } else {
        None
    }
    .or_else(|| host.players().acting_player())
    .or_else(|| host.players().server_players().into_iter().next())
}

fn find_level(host: &dyn ServerHost, dimension: &str) -> Option<mod_api::LevelRef> {
    host.levels()
        .list_levels()
        .into_iter()
        .find(|lvl| lvl.dimension().id(host).as_deref() == Some(dimension))
}
