//! `mod_api::Hooks` implementation forwarding Horizon events synchronously into the Embedded JVM.

use crate::edit_screen;
use crate::frame::{self, ServerFrameGuard};
use crate::jvm::EmbeddedJvm;
use mod_api::{
    BlockPart, BreakBlockEvent, ChunkLoadEvent, ClientHost, ClientTickPreEvent, Command,
    CommandArgumentValue, CommandSource, ComputeFovModifierEvent, Flow, Hand, HookId, Hooks, Host,
    HostSide, InteractionResult, ItemPart, ItemPickedUpEvent, LevelDimension, LivingDeathEvent,
    LivingEntityUseItemFinishEvent, LivingEntityUseItemStartEvent, LogicalSide, MenuClickedEvent,
    MenuClosedEvent, OnBlockPlacedByEvent, OnUseTickEvent, PickupXpEvent,
    PlayerChangedDimensionEvent, PlayerLoggedInEvent, PlayerLoggedOutEvent, RegisterCommandsEvent,
    Registrar, RegistrationContext, ReleaseUsingEvent, RightClickBlockEvent, RightClickItemEvent,
    RotateEvent, RunModCommandEvent, ScreenCharTypedPreEvent, ScreenClosingEvent,
    ScreenInitPostEvent, ScreenKeyPressedPreEvent, ScreenKeyReleasedPreEvent,
    ScreenMouseButtonPressedPreEvent, ScreenMouseButtonReleasedPreEvent,
    ScreenMouseScrolledPreEvent, ScreenRenderPostEvent, ServerChatEvent, ServerHost,
    ServerStartedEvent, ServerStartingEvent, ServerStoppedEvent, ServerStoppingEvent,
    ServerTickEvent, ServerTickPhase, StructureRotation, Text, TooltipEvent, TriState,
    UseAnimation, UseAnimationEvent, UseDurationEvent, WorldgenHost,
};
use serde::Deserialize;
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicBool, AtomicU8, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

static LAST_BLOCK_USE_HANDLED: Mutex<Option<(u128, Instant)>> = Mutex::new(None);
static LAST_ITEM_USE_HANDLED: Mutex<Option<(u128, Instant)>> = Mutex::new(None);
static LAST_ITEM_FINISH_AT: Mutex<Option<(u128, Instant)>> = Mutex::new(None);
static USE_DURATION_CACHE: Mutex<Option<HashMap<(String, String), i32>>> = Mutex::new(None);
static USE_ANIMATION_CACHE: Mutex<Option<HashMap<String, i32>>> = Mutex::new(None);
static TOOLTIP_CACHE: Mutex<Option<HashMap<(String, u32, String), (Instant, Vec<(String, u32)>)>>> =
    Mutex::new(None);
static ACTIVE_MOD_USE_HAND: Mutex<Option<HashMap<u128, Hand>>> = Mutex::new(None);
static LAST_MOD_USE_ANIM_ID: AtomicU8 = AtomicU8::new(0);
static PENDING_NEW_CHUNKS: Mutex<Vec<(String, i32, i32)>> = Mutex::new(Vec::new());
static OVERLAY_MOUSE_PRESSED: AtomicBool = AtomicBool::new(false);
static SYNCED_PLAYERS: Mutex<Option<HashSet<u128>>> = Mutex::new(None);

fn is_vanilla_overlay_screen(id: &str, menu: Option<&str>) -> bool {
    (id == "inventory" && menu.is_none()) || id == "creative"
}

#[derive(Debug, Default, Deserialize)]
struct StackMetaJson {
    #[serde(default)]
    empty: bool,
    #[serde(default)]
    id: String,
    #[serde(default)]
    count: u32,
    #[serde(default)]
    damage: u32,
    #[serde(default)]
    patch: String,
    #[serde(default)]
    glint: bool,
}

#[derive(Debug, Default, Deserialize)]
struct UseResultJson {
    #[serde(default)]
    result: String,
    #[serde(default, rename = "handChanged")]
    hand_changed: bool,
    #[serde(default)]
    hand: Option<StackMetaJson>,
}

#[derive(Debug, Default, Deserialize)]
struct UseStartJson {
    #[serde(default)]
    cancel: bool,
    #[serde(default)]
    duration: Option<i32>,
    #[serde(default, rename = "handChanged")]
    hand_changed: bool,
    #[serde(default)]
    hand: Option<StackMetaJson>,
}

#[derive(Debug, Default, Deserialize)]
struct ReleaseUsingJson {
    #[serde(default)]
    used: bool,
    #[serde(default, rename = "handChanged")]
    hand_changed: bool,
    #[serde(default)]
    hand: Option<StackMetaJson>,
}

#[derive(Debug, Default, Deserialize)]
struct UseFinishJson {
    #[serde(default)]
    changed: bool,
    #[serde(default)]
    empty: bool,
    #[serde(default)]
    id: String,
    #[serde(default)]
    count: u32,
    #[serde(default)]
    damage: u32,
    #[serde(default)]
    patch: String,
    #[serde(default)]
    glint: bool,
}

#[derive(Debug, Deserialize)]
struct TooltipLineJson {
    text: String,
    #[serde(default = "default_tooltip_color")]
    color: u32,
}

fn default_tooltip_color() -> u32 {
    0xFFAA_AAAA
}

fn cached_use_duration(jvm: &EmbeddedJvm, item_id: &str, count: u32, damage: u32, patch: &str) -> i32 {
    if item_id.is_empty() || item_id.starts_with("minecraft:") {
        return 0;
    }
    let key = (item_id.to_owned(), patch.to_owned());
    if let Ok(guard) = USE_DURATION_CACHE.lock() {
        if let Some(val) = guard.as_ref().and_then(|m| m.get(&key).copied()) {
            return val;
        }
    }
    let val = jvm.dispatch_item_use_duration(item_id, count as i32, damage as i32, patch);
    if let Ok(mut guard) = USE_DURATION_CACHE.lock() {
        let map = guard.get_or_insert_with(HashMap::new);
        if map.len() > 256 {
            map.clear();
        }
        map.insert(key, val);
    }
    val
}

fn cached_use_animation(jvm: &EmbeddedJvm, item_id: &str, count: u32, damage: u32, patch: &str) -> i32 {
    if item_id.is_empty() || item_id.starts_with("minecraft:") {
        return 0;
    }
    if let Ok(guard) = USE_ANIMATION_CACHE.lock() {
        if let Some(val) = guard.as_ref().and_then(|m| m.get(item_id).copied()) {
            return val;
        }
    }
    let val = jvm.dispatch_item_use_animation(item_id, count as i32, damage as i32, patch);
    if let Ok(mut guard) = USE_ANIMATION_CACHE.lock() {
        let map = guard.get_or_insert_with(HashMap::new);
        if map.len() > 256 {
            map.clear();
        }
        map.insert(item_id.to_owned(), val);
    }
    val
}

fn map_mc_use_animation(id: i32) -> UseAnimation {
    match id {
        1 => UseAnimation::Eat,
        2 => UseAnimation::Drink,
        3 => UseAnimation::Block,
        4 => UseAnimation::Bow,
        5 => UseAnimation::Trident,
        6 => UseAnimation::Crossbow,
        7 => UseAnimation::Spyglass,
        8 => UseAnimation::TootHorn,
        9 => UseAnimation::Brush,
        10 => UseAnimation::Bundle,
        _ => UseAnimation::None,
    }
}

fn apply_hand_change_from_meta(
    host: &mut dyn ServerHost,
    player_uuid: u128,
    hand: Hand,
    meta: &StackMetaJson,
) {
    let Some(player) = host
        .player(player_uuid)
        .or_else(|| host.players().acting_player())
    else {
        return;
    };
    let slot: u32 = match hand {
        Hand::Main => player.selected_slot(&*host).unwrap_or(0) as u32,
        Hand::Off => 40,
    };
    let next_stack = if meta.empty || meta.count == 0 || meta.id.is_empty() || meta.id == "minecraft:air" {
        None
    } else {
        frame::build_horizon_stack(&meta.id, meta.count, meta.damage, &meta.patch, meta.glint)
    };
    let _ = player.set_inventory_slot(host, slot, next_stack);
}

fn mark_block_use_handled(player: u128) {
    if let Ok(mut guard) = LAST_BLOCK_USE_HANDLED.lock() {
        *guard = Some((player, Instant::now()));
    }
}

fn was_block_use_just_handled(player: u128) -> bool {
    if let Ok(guard) = LAST_BLOCK_USE_HANDLED.lock() {
        if let Some((last_player, at)) = *guard {
            return last_player == player && at.elapsed() < Duration::from_millis(250);
        }
    }
    false
}

fn mark_item_finish(player: u128) {
    if let Ok(mut guard) = LAST_ITEM_FINISH_AT.lock() {
        *guard = Some((player, Instant::now()));
    }
}

fn was_item_just_finished(player: u128) -> bool {
    if let Ok(guard) = LAST_ITEM_FINISH_AT.lock() {
        if let Some((last_player, at)) = *guard {
            return last_player == player && at.elapsed() < Duration::from_millis(600);
        }
    }
    false
}

fn mark_item_use_handled(player: u128) {
    if let Ok(mut guard) = LAST_ITEM_USE_HANDLED.lock() {
        *guard = Some((player, Instant::now()));
    }
}

fn was_item_use_just_handled(player: u128) -> bool {
    if let Ok(guard) = LAST_ITEM_USE_HANDLED.lock() {
        if let Some((last_player, at)) = *guard {
            return last_player == player && at.elapsed() < Duration::from_millis(350);
        }
    }
    false
}

#[derive(Clone)]
struct JvmItemPart {
    jvm: &'static EmbeddedJvm,
}

#[mod_api::horizon_part]
impl ItemPart for JvmItemPart {
    fn on_block_placed_by(&self, host: &mut dyn ServerHost, event: &mut OnBlockPlacedByEvent<'_>) {
        let state_spec = host
            .block_state_string(event.state)
            .unwrap_or_else(|| "minecraft:air".to_owned());
        let item_id = event.stack.item().id(&*host).to_owned();
        let placer = event.placer.or_else(|| host.players().acting_player());
        let uuid = placer.map(|p| p.uuid()).unwrap_or(0);
        let dim = placer
            .and_then(|p| p.dimension(&*host))
            .map(|id| id.to_string())
            .unwrap_or_else(|| "minecraft:overworld".to_owned());
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm
            .dispatch_place_block(&dim, event.pos, &state_spec, &item_id, 0, uuid);
    }

    fn use_duration(&self, host: &dyn Host, event: &mut UseDurationEvent<'_>) {
        let item_id = event.stack.item().id(host);
        if item_id.starts_with("minecraft:") {
            return;
        }
        let patch = frame::extract_item_patch(event.stack);
        let dur = cached_use_duration(self.jvm, &item_id, event.stack.count(), event.stack.damage(), &patch);
        if dur > 0 {
            event.duration = dur;
        }
    }

    fn use_animation(&self, host: &dyn ClientHost, event: &mut UseAnimationEvent<'_>) {
        let item_id = event.stack.item().id(host);
        if item_id.starts_with("minecraft:") {
            return;
        }
        let patch = frame::extract_item_patch(event.stack);
        let anim_id = cached_use_animation(self.jvm, &item_id, event.stack.count(), event.stack.damage(), &patch);
        LAST_MOD_USE_ANIM_ID.store(anim_id.clamp(0, 255) as u8, Ordering::Relaxed);
        if anim_id > 0 {
            *event.animation = map_mc_use_animation(anim_id);
        }
    }

    fn on_use_tick(&self, host: HostSide<'_>, event: &mut OnUseTickEvent<'_>) {
        let HostSide::Server(host) = host else {
            return;
        };
        if event.entity.is_some() {
            return;
        }
        let item_id = event.stack.item().id(&*host).to_owned();
        if item_id.starts_with("minecraft:") {
            return;
        }
        let Some(player) = host
            .players()
            .acting_player()
            .or_else(|| host.players().server_players().into_iter().next())
        else {
            return;
        };
        let uuid = player.uuid();
        let dim = player
            .dimension(&*host)
            .map(|id| id.to_string())
            .unwrap_or_else(|| "minecraft:overworld".to_owned());
        let pos = player.entity().position(&*host).unwrap_or([0.0, 64.0, 0.0]);
        let rot = player.entity().rotation(&*host).unwrap_or([0.0, 0.0]);
        let hand = ACTIVE_MOD_USE_HAND
            .lock()
            .ok()
            .and_then(|g| g.as_ref().and_then(|m| m.get(&uuid).copied()))
            .unwrap_or(Hand::Main);
        let hand_ord = match hand {
            Hand::Main => 0,
            Hand::Off => 1,
        };
        let patch = frame::extract_item_patch(event.stack);
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm.dispatch_item_use_tick(
            &dim,
            hand_ord,
            &item_id,
            event.stack.count() as i32,
            event.stack.damage() as i32,
            &patch,
            event.remaining,
            0,
            uuid,
            pos,
            rot,
        );
    }

    fn release_using(&self, host: HostSide<'_>, event: &mut ReleaseUsingEvent<'_>) {
        let HostSide::Server(host) = host else {
            return;
        };
        if event.entity.is_some() {
            return;
        }
        let item_id = event.stack.item().id(&*host).to_owned();
        if item_id.starts_with("minecraft:") {
            return;
        }
        let Some(player) = host
            .players()
            .acting_player()
            .or_else(|| host.players().server_players().into_iter().next())
        else {
            return;
        };
        let uuid = player.uuid();
        let dim = player
            .dimension(&*host)
            .map(|id| id.to_string())
            .unwrap_or_else(|| "minecraft:overworld".to_owned());
        let hand = ACTIVE_MOD_USE_HAND
            .lock()
            .ok()
            .and_then(|mut g| g.as_mut().and_then(|m| m.remove(&uuid)))
            .unwrap_or(Hand::Main);
        let hand_ord = match hand {
            Hand::Main => 0,
            Hand::Off => 1,
        };
        let patch = frame::extract_item_patch(event.stack);
        let raw = {
            let _guard = unsafe { ServerFrameGuard::push(host) };
            self.jvm.dispatch_item_release_using(
                &dim,
                hand_ord,
                &item_id,
                event.stack.count() as i32,
                event.stack.damage() as i32,
                &patch,
                event.time_left,
                0,
                uuid,
            )
        };
        if let Ok(parsed) = serde_json::from_str::<ReleaseUsingJson>(&raw) {
            if parsed.used {
                event.used = true;
            }
            if parsed.hand_changed {
                if let Some(meta) = &parsed.hand {
                    apply_hand_change_from_meta(host, uuid, hand, meta);
                }
            }
        }
    }

    fn tooltip(&self, host: &dyn ClientHost, event: &mut TooltipEvent<'_>) {
        let item_id = event.stack.item().id(host);
        if item_id.starts_with("minecraft:") {
            return;
        }
        let damage = event.stack.damage();
        let patch = frame::extract_item_patch(event.stack);
        let cache_key = (item_id.to_owned(), damage, patch.clone());

        let cached_lines = TOOLTIP_CACHE.lock().ok().and_then(|guard| {
            guard.as_ref().and_then(|m| {
                m.get(&cache_key)
                    .filter(|(at, _)| at.elapsed() < Duration::from_millis(750))
                    .map(|(_, lines)| lines.clone())
            })
        });

        let lines = match cached_lines {
            Some(l) => l,
            None => {
                let raw = self.jvm.dispatch_item_tooltip(
                    &item_id,
                    event.stack.count() as i32,
                    damage as i32,
                    &patch,
                    false,
                    false,
                );
                let parsed: Vec<(String, u32)> = serde_json::from_str::<Vec<TooltipLineJson>>(&raw)
                    .unwrap_or_default()
                    .into_iter()
                    .map(|e| (e.text, e.color))
                    .collect();
                if let Ok(mut guard) = TOOLTIP_CACHE.lock() {
                    let map = guard.get_or_insert_with(HashMap::new);
                    if map.len() > 256 {
                        map.clear();
                    }
                    map.insert(cache_key, (Instant::now(), parsed.clone()));
                }
                parsed
            }
        };

        for (text, color) in lines {
            event.lines.push((Text::literal(text), color));
        }
    }
}

fn rotate_horizontal_facing(facing: &str, rot: StructureRotation) -> &'static str {
    const DIRS: [&str; 4] = ["north", "east", "south", "west"];
    let Some(idx) = DIRS.iter().position(|&d| d == facing) else {
        return "north";
    };
    let delta = match rot {
        StructureRotation::None => 0,
        StructureRotation::Clockwise90 => 1,
        StructureRotation::Clockwise180 => 2,
        StructureRotation::Counterclockwise90 => 3,
        _ => 0,
    };
    DIRS[(idx + delta) & 3]
}

/// Universal `BlockPart::rotate` attached to every harvested Java mod block so Horizon's
/// Jigsaw structure generator preserves all extra `state_properties` (`half=upper`, `origin=village`,
/// etc.) instead of resetting rotated mod blocks back to `default_state`.
#[derive(Clone, Copy)]
struct JvmBlockPart;

#[mod_api::horizon_part]
impl BlockPart for JvmBlockPart {
    fn rotate(&self, context: &dyn WorldgenHost, event: &mut RotateEvent<'_>) {
        let mut out = event.state;
        if let Some(cur_facing) = ["north", "east", "south", "west"]
            .into_iter()
            .find(|&dir| context.state_with_property(event.state, "facing", dir) == Some(event.state))
        {
            let turned = rotate_horizontal_facing(cur_facing, event.rotation);
            if let Some(updated) = context.state_with_property(out, "facing", turned) {
                out = updated;
            }
        }
        *event.rotated = out;
    }
}

pub struct JvmMod {
    jvm: &'static EmbeddedJvm,
    subscribed: &'static [Option<HookId>],
    commands: Vec<String>,
    block_ids: Vec<String>,
    block_item_ids: Vec<String>,
    all_item_ids: Vec<String>,
}

fn dimension_name(dim: LevelDimension) -> &'static str {
    match dim {
        LevelDimension::Overworld => "minecraft:overworld",
        LevelDimension::Nether => "minecraft:the_nether",
        LevelDimension::End => "minecraft:the_end",
        LevelDimension::Custom(key) => key.id(),
    }
}

fn face_normal_to_ordinal(face: [i32; 3]) -> i32 {
    match face {
        [0, -1, 0] => 0, // DOWN
        [0, 1, 0] => 1,  // UP
        [0, 0, -1] => 2, // NORTH
        [0, 0, 1] => 3,  // SOUTH
        [-1, 0, 0] => 4, // WEST
        [1, 0, 0] => 5,  // EAST
        _ => 1,
    }
}

impl JvmMod {
    pub fn new(
        jvm: &'static EmbeddedJvm,
        hook_names_csv: &str,
        commands: Vec<String>,
        block_ids: Vec<String>,
        block_item_ids: Vec<String>,
        all_item_ids: Vec<String>,
    ) -> Self {
        let mut ids = Vec::new();
        let mut seen = HashSet::new();
        for raw in hook_names_csv.split(',') {
            let name = raw.trim();
            let hook = match name {
                "server_starting" => Some(HookId::ServerStarting),
                "server_started" => Some(HookId::ServerStarted),
                "server_stopping" => Some(HookId::ServerStopping),
                "server_stopped" => Some(HookId::ServerStopped),
                "server_tick" => Some(HookId::ServerTick),
                "server_chat" => Some(HookId::ServerChat),
                "break_block" => Some(HookId::BreakBlock),
                "right_click_block" | "use_item_on_block" => Some(HookId::RightClickBlock),
                "right_click_item" => Some(HookId::RightClickItem),
                "living_death" => Some(HookId::LivingDeath),
                "player_logged_in" => Some(HookId::PlayerLoggedIn),
                "player_logged_out" => Some(HookId::PlayerLoggedOut),
                "register_commands" => Some(HookId::RegisterCommands),
                "run_mod_command" => Some(HookId::RunModCommand),
                "menu_clicked" => Some(HookId::MenuClicked),
                "menu_closed" => Some(HookId::MenuClosed),
                _ => None,
            };
            if let Some(h) = hook
                && seen.insert(h as usize)
            {
                ids.push(Some(h));
            }
        }
        // Always subscribe player connection, worldgen, client UI & item-use lifecycle hooks!
        for extra_hook in [
            HookId::PlayerLoggedIn,
            HookId::PlayerLoggedOut,
            HookId::PlayerChangedDimension,
            HookId::ChunkLoad,
            HookId::ItemPickedUp,
            HookId::PickupXp,
            HookId::LivingEntityUseItemStart,
            HookId::LivingEntityUseItemFinish,
            HookId::ComputeFovModifier,
            HookId::ClientTickPre,
            HookId::ScreenInitPost,
            HookId::ScreenRenderPost,
            HookId::ScreenMouseButtonPressedPre,
            HookId::ScreenMouseButtonReleasedPre,
            HookId::ScreenMouseScrolledPre,
            HookId::ScreenKeyPressedPre,
            HookId::ScreenKeyReleasedPre,
            HookId::ScreenCharTypedPre,
            HookId::ScreenClosing,
        ] {
            if seen.insert(extra_hook as usize) {
                ids.push(Some(extra_hook));
            }
        }
        let subscribed: &'static [Option<HookId>] = Box::leak(ids.into_boxed_slice());
        Self {
            jvm,
            subscribed,
            commands,
            block_ids,
            block_item_ids,
            all_item_ids,
        }
    }
}

impl Hooks for JvmMod {
    fn subscribed(&self) -> &'static [Option<HookId>] {
        self.subscribed
    }

    fn register(&self, r: &mut dyn Registrar, _ctx: &RegistrationContext) {
        // Resolve fallback vanilla & all mod ItemKeys so interactive menus can render real item icons
        for vanilla in ["minecraft:lodestone", "minecraft:compass", "minecraft:ender_pearl", "minecraft:paper"] {
            let k = r.item_key(vanilla);
            frame::register_item_key(vanilla.to_owned(), k);
        }
        for particle in [
            "minecraft:portal",
            "minecraft:reverse_portal",
            "minecraft:crimson_spore",
            "minecraft:enchant",
            "minecraft:end_rod",
            "minecraft:witch",
            "minecraft:smoke",
            "minecraft:happy_villager",
            "minecraft:poof",
        ] {
            let pk = r.particle_key(particle);
            frame::register_particle_key(particle.to_owned(), pk);
        }
        let part = JvmItemPart { jvm: self.jvm };
        let mut attached = HashSet::new();
        for id in &self.all_item_ids {
            let k = r.item_key(id);
            frame::register_item_key(id.clone(), k);
            if attached.insert(id.as_str()) {
                r.item_part(k, part.clone());
            }
        }
        let mut attached_blocks = HashSet::new();
        for id in &self.block_ids {
            if attached_blocks.insert(id.as_str()) {
                let bk = r.block_key(id);
                r.block_part(bk, JvmBlockPart);
            }
        }
        let _ = &self.block_item_ids;
    }

    fn server_starting(&self, host: &mut dyn ServerHost, event: &mut ServerStartingEvent) {
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm.dispatch_server_lifecycle("starting", event.dedicated);
    }

    fn server_started(&self, host: &mut dyn ServerHost, event: &mut ServerStartedEvent) {
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm.dispatch_server_lifecycle("started", event.dedicated);
    }

    fn server_stopping(&self, host: &mut dyn ServerHost, event: &mut ServerStoppingEvent) {
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm.dispatch_server_lifecycle("stopping", event.dedicated);
    }

    fn server_stopped(&self, host: &mut dyn ServerHost, event: &mut ServerStoppedEvent) {
        if let Ok(mut g) = SYNCED_PLAYERS.lock() {
            if let Some(set) = g.as_mut() {
                set.clear();
            }
        }
        if let Ok(mut q) = PENDING_NEW_CHUNKS.lock() {
            q.clear();
        }
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm.dispatch_server_lifecycle("stopped", event.dedicated);
    }

    fn server_tick(&self, host: &mut dyn ServerHost, event: &mut ServerTickEvent<'_>) {
        let post = matches!(event.phase, ServerTickPhase::ServerTickEnd { .. });
        if !post {
            // Ensure any connected player is always registered with Java (guarantees non-null ServerPlayer
            // for C2S packets, commands, and screen overlays even if world joined before PlayerLoggedIn).
            let mut newly_joined: Vec<(u128, String)> = Vec::new();
            for p in host.players().server_players() {
                let uuid = p.uuid();
                let should_sync = SYNCED_PLAYERS
                    .lock()
                    .ok()
                    .map(|mut g| g.get_or_insert_with(HashSet::new).insert(uuid))
                    .unwrap_or(false);
                if should_sync {
                    let name = p.name(&*host).unwrap_or_else(|| "Player".to_owned());
                    newly_joined.push((uuid, name));
                }
            }
            if !newly_joined.is_empty() {
                let _guard = unsafe { ServerFrameGuard::push(host) };
                for (uuid, name) in newly_joined {
                    self.jvm.dispatch_player_connection(true, 0, uuid, &name);
                }
            }

            frame::flush_pending_menus(host);
            let submits = edit_screen::take_pending_submits();
            if !submits.is_empty() {
                let _guard = unsafe { ServerFrameGuard::push(host) };
                for (uuid, new_text) in submits {
                    self.jvm.dispatch_edit_screen_submit(uuid, &new_text);
                }
            }
            let select_clicks = edit_screen::take_pending_select_clicks();
            if !select_clicks.is_empty() {
                let _guard = unsafe { ServerFrameGuard::push(host) };
                for (uuid, slot) in select_clicks {
                    self.jvm.dispatch_menu_click(uuid, 1, slot, 0, 0);
                }
            }
            // Drain up to 4 newly generated chunks per tick for universal Java worldgen Features
            let chunk_batch: Vec<(String, i32, i32)> = match PENDING_NEW_CHUNKS.lock() {
                Ok(mut q) if !q.is_empty() => {
                    let take = q.len().min(4);
                    q.drain(..take).collect()
                }
                _ => Vec::new(),
            };
            if !chunk_batch.is_empty() {
                let _guard = unsafe { ServerFrameGuard::push(host) };
                for (dim, cx, cz) in chunk_batch {
                    let seed = frame::host_get_level_seed(&dim);
                    let (sy, biome) = match frame::host_find_surface(&dim, cx * 16 + 8, cz * 16 + 8) {
                        Some(raw) => match raw.split_once(',') {
                            Some((y_s, b_s)) => (y_s.parse::<i32>().unwrap_or(64), b_s.to_owned()),
                            None => (raw.parse::<i32>().unwrap_or(64), "minecraft:plains".to_owned()),
                        },
                        None => (64, "minecraft:plains".to_owned()),
                    };
                    self.jvm.dispatch_new_chunk(&dim, cx, cz, seed, sy, &biome);
                }
            }

            // Pre-tick ground item touch check for resident items (ensures ItemEntityPickupEvent.Pre
            // works in singleplayer where Horizon's own pickup pass lifts `self.dropped` out of the level).
            let mut touch_candidates: Vec<(String, i32, [f64; 3], String, i32, i32, String, i32, i32, u128)> = Vec::new();
            for p in host.players().server_players() {
                let Some(dim_id) = p.dimension(&*host) else { continue };
                let dim = dim_id.to_string();
                let Some(pos) = p.entity().position(&*host) else { continue };
                let Some(level) = host.levels().list_levels().into_iter().find(|l| {
                    l.dimension().id(&*host).as_deref() == Some(dim.as_str())
                }) else {
                    continue;
                };
                // Vanilla Player.aiStep() pickup touch box: player AABB (0.6x1.8) inflated by (1.0, 0.5, 1.0)
                let min = [pos[0] - 1.3, pos[1] - 0.5, pos[2] - 1.3];
                let max = [pos[0] + 1.3, pos[1] + 2.3, pos[2] + 1.3];
                let Some(entities) = level.entities_in(&*host, min, max) else { continue };
                let uuid = p.uuid();
                for e in entities {
                    let Some(ie) = host.item_entity(e) else { continue };
                    let delay = ie.pickup_delay(&*host).unwrap_or(0);
                    if delay > 0 {
                        continue;
                    }
                    let Some(stack) = ie.stack(&*host) else { continue };
                    if stack.count() == 0 {
                        continue;
                    }
                    let item_id = stack.item().id(&*host).to_owned();
                    if item_id.is_empty() || item_id == "minecraft:air" {
                        continue;
                    }
                    let epos = e.position(&*host).unwrap_or(pos);
                    let age = ie.age(&*host).unwrap_or(0);
                    let patch = frame::extract_item_patch(&stack);
                    touch_candidates.push((
                        dim.clone(),
                        e.id() as i32,
                        epos,
                        item_id,
                        stack.count() as i32,
                        stack.damage() as i32,
                        patch,
                        delay,
                        age,
                        uuid,
                    ));
                }
            }
            if !touch_candidates.is_empty() {
                let _guard = unsafe { ServerFrameGuard::push(host) };
                for (dim, eid, epos, item_id, count, damage, patch, delay, age, uuid) in touch_candidates {
                    let _ = self.jvm.dispatch_item_pickup(
                        &dim, eid, epos, &item_id, count, damage, &patch, delay, age, uuid,
                    );
                }
            }
        }
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm.dispatch_server_tick(post);
    }

    fn item_picked_up(&self, host: &mut dyn ServerHost, event: &mut ItemPickedUpEvent<'_>) {
        // In singleplayer's lifted pickup pass, `event.item.stack()` is None (already handled in pre-tick above).
        // On multiplayer/guest/resident paths, `event.item.stack()` is Some and handled synchronously here.
        let Some(stack) = event.item.stack(&*host) else {
            return;
        };
        let count = stack.count() as i32;
        if count <= 0 {
            return;
        }
        let item_id = stack.item().id(&*host).to_owned();
        if item_id.is_empty() || item_id == "minecraft:air" {
            return;
        }
        let ent = event.item.entity();
        let pos = ent.position(&*host).unwrap_or([0.0, 0.0, 0.0]);
        let delay = event.item.pickup_delay(&*host).unwrap_or(0);
        let age = event.item.age(&*host).unwrap_or(0);
        let patch = frame::extract_item_patch(&stack);
        let dim = host
            .player(event.player)
            .and_then(|p| p.dimension(&*host))
            .map(|d| d.to_string())
            .unwrap_or_else(|| "minecraft:overworld".to_owned());
        let res = {
            let _guard = unsafe { ServerFrameGuard::push(host) };
            self.jvm.dispatch_item_pickup(
                &dim,
                ent.id() as i32,
                pos,
                &item_id,
                count,
                stack.damage() as i32,
                &patch,
                delay,
                age,
                event.player,
            )
        };
        match res {
            -1 => *event.can_pickup = TriState::False,
            1 => *event.can_pickup = TriState::True,
            _ => {}
        }
    }

    fn pickup_xp(&self, host: &mut dyn ServerHost, event: &mut PickupXpEvent<'_>) -> Flow {
        let pos = host
            .entity(event.orb)
            .and_then(|e| e.position(&*host))
            .or_else(|| host.player(event.player).and_then(|p| p.entity().position(&*host)))
            .unwrap_or([0.0, 0.0, 0.0]);
        let cancelled = {
            let _guard = unsafe { ServerFrameGuard::push(host) };
            self.jvm.dispatch_xp_pickup(
                event.dimension,
                event.orb as i32,
                pos,
                event.value,
                event.count as i32,
                event.player,
            )
        };
        if cancelled {
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn server_chat(&self, host: &mut dyn ServerHost, event: &mut ServerChatEvent<'_>) -> Flow {
        let _guard = unsafe { ServerFrameGuard::push(host) };
        let cancel = self.jvm.dispatch_server_chat(
            event.player_id,
            event.player,
            event.username,
            event.raw_text,
        );
        if cancel {
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn break_block(&self, host: &mut dyn ServerHost, event: &mut BreakBlockEvent<'_>) -> Flow {
        let state_spec = host
            .block_state_string(event.state)
            .unwrap_or_else(|| "minecraft:air".to_owned());
        let acting = host.players().acting_player();
        let player_uuid = acting.map(|p| p.uuid()).unwrap_or(0);
        let dim = acting
            .and_then(|p| p.dimension(&*host))
            .map(|id| id.to_string())
            .unwrap_or_else(|| "minecraft:overworld".to_owned());
        let _guard = unsafe { ServerFrameGuard::push(host) };
        let cancel = self
            .jvm
            .dispatch_break_block(&dim, event.pos, &state_spec, 0, player_uuid);
        if cancel {
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn register_commands(
        &self,
        _host: &mut dyn ServerHost,
        event: &mut RegisterCommandsEvent<'_>,
    ) {
        for usage in &self.commands {
            event.commands.push(Command::new(usage));
        }
    }

    fn run_mod_command(
        &self,
        host: &mut dyn ServerHost,
        event: &mut RunModCommandEvent<'_>,
    ) -> Flow {
        let raw_line = host.mod_command_raw().unwrap_or_else(|| {
            let mut parts = event.command.literals.clone();
            if let Some(CommandArgumentValue::String(rest)) = event.command.argument("args") {
                parts.push(rest.clone());
            }
            parts.join(" ")
        });
        let (player_uuid, sender_name) = match event.source {
            CommandSource::Player { player, .. } => (
                player.uuid(),
                player
                    .name(&*host)
                    .unwrap_or_else(|| "Player".to_owned()),
            ),
            _ => (0, "Server".to_owned()),
        };
        let _guard = unsafe { ServerFrameGuard::push(host) };
        if self.jvm.dispatch_command(&raw_line, 0, player_uuid, &sender_name) {
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn right_click_block(
        &self,
        host: HostSide<'_>,
        event: &mut RightClickBlockEvent<'_>,
    ) -> Flow {
        if event.click.side != LogicalSide::Server {
            return Flow::Continue;
        }
        let HostSide::Server(host) = host else {
            return Flow::Continue;
        };
        if was_item_just_finished(event.click.player) {
            *event.cancellation_result = InteractionResult::Consume;
            return Flow::Cancel;
        }
        if event.click.hand == Hand::Off && was_block_use_just_handled(event.click.player) {
            return Flow::Cancel;
        }
        let dim = dimension_name(event.click.dimension);
        let base_hand_ord = match event.click.hand {
            Hand::Main => 0,
            Hand::Off => 1,
        };
        let sneaking = host
            .player(event.click.player)
            .and_then(|p| p.entity().is_shift_key_down(&*host))
            .unwrap_or(false);
        let hand_ord = if sneaking {
            base_hand_ord | 2
        } else {
            base_hand_ord
        };
        let face_ord = face_normal_to_ordinal(event.click.hit.face);
        let (held_item_id, held_count, held_damage, held_patch) = match event.click.stack {
            Some(s) => (
                s.item().id(&*host).to_owned(),
                s.count() as i32,
                s.damage() as i32,
                frame::extract_item_patch(s),
            ),
            None => (String::new(), 0, 0, String::new()),
        };
        let raw = {
            let _guard = unsafe { ServerFrameGuard::push(host) };
            self.jvm.dispatch_use_block_ex(
                dim,
                event.click.pos,
                face_ord,
                &held_item_id,
                held_count,
                held_damage,
                &held_patch,
                hand_ord,
                event.click.player_entity_id,
                event.click.player,
            )
        };
        let parsed: UseResultJson = serde_json::from_str(&raw).unwrap_or_default();
        if parsed.hand_changed {
            if let Some(meta) = &parsed.hand {
                apply_hand_change_from_meta(host, event.click.player, event.click.hand, meta);
            }
        }
        match parsed.result.as_str() {
            "SUCCESS" => {
                mark_block_use_handled(event.click.player);
                *event.cancellation_result = InteractionResult::Success;
                Flow::Cancel
            }
            "CONSUME" => {
                mark_block_use_handled(event.click.player);
                *event.cancellation_result = InteractionResult::Consume;
                Flow::Cancel
            }
            "FAIL" => {
                *event.cancellation_result = InteractionResult::Fail;
                Flow::Cancel
            }
            _ => Flow::Continue,
        }
    }

    fn right_click_item(
        &self,
        host: HostSide<'_>,
        event: &mut RightClickItemEvent<'_>,
    ) -> Flow {
        if event.click.side != LogicalSide::Server {
            return Flow::Continue;
        }
        let HostSide::Server(host) = host else {
            return Flow::Continue;
        };
        if was_item_just_finished(event.click.player)
            || was_block_use_just_handled(event.click.player)
            || was_item_use_just_handled(event.click.player)
        {
            return Flow::Cancel;
        }
        let item_id = event.click.stack.item().id(&*host).to_owned();
        if item_id.starts_with("minecraft:") {
            return Flow::Continue;
        }
        let count = event.click.stack.count();
        let damage = event.click.stack.damage();
        let patch = frame::extract_item_patch(event.click.stack);

        // If this mod item has a positive use duration (hold-to-use item like Scrolls, Warp Stone, bows, etc.),
        // let Horizon's native hold-to-use engine handle it via `use_duration` + `living_entity_use_item_start/finish`!
        let duration = cached_use_duration(self.jvm, &item_id, count, damage, &patch);
        if duration > 0 {
            return Flow::Continue;
        }

        let dim = dimension_name(event.click.dimension);
        let base_hand_ord = match event.click.hand {
            Hand::Main => 0,
            Hand::Off => 1,
        };
        let sneaking = host
            .player(event.click.player)
            .and_then(|p| p.entity().is_shift_key_down(&*host))
            .unwrap_or(false);
        let hand_ord = if sneaking {
            base_hand_ord | 2
        } else {
            base_hand_ord
        };
        let raw = {
            let _guard = unsafe { ServerFrameGuard::push(host) };
            self.jvm.dispatch_use_item_ex(
                dim,
                hand_ord,
                &item_id,
                count as i32,
                damage as i32,
                &patch,
                event.click.player_entity_id,
                event.click.player,
            )
        };
        let parsed: UseResultJson = serde_json::from_str(&raw).unwrap_or_default();
        if parsed.hand_changed {
            if let Some(meta) = &parsed.hand {
                apply_hand_change_from_meta(host, event.click.player, event.click.hand, meta);
            }
        }
        match parsed.result.as_str() {
            "SUCCESS" => {
                mark_item_use_handled(event.click.player);
                *event.cancellation_result = InteractionResult::Success;
                Flow::Cancel
            }
            "CONSUME" => {
                mark_item_use_handled(event.click.player);
                *event.cancellation_result = InteractionResult::Consume;
                Flow::Cancel
            }
            "FAIL" => {
                *event.cancellation_result = InteractionResult::Fail;
                Flow::Cancel
            }
            _ => Flow::Continue,
        }
    }

    fn living_entity_use_item_start(
        &self,
        host: HostSide<'_>,
        event: &mut LivingEntityUseItemStartEvent<'_>,
    ) -> Flow {
        let HostSide::Server(host) = host else {
            return Flow::Continue;
        };
        if event.entity.is_some() {
            return Flow::Continue;
        }
        let item_id = event.stack.item().id(&*host).to_owned();
        if item_id.starts_with("minecraft:") {
            return Flow::Continue;
        }
        let Some(player) = host
            .players()
            .acting_player()
            .or_else(|| host.players().server_players().into_iter().next())
        else {
            return Flow::Continue;
        };
        let uuid = player.uuid();
        let dim = player
            .dimension(&*host)
            .map(|id| id.to_string())
            .unwrap_or_else(|| "minecraft:overworld".to_owned());
        let base_hand_ord = match event.hand {
            Hand::Main => 0,
            Hand::Off => 1,
        };
        let sneaking = player.entity().is_shift_key_down(&*host).unwrap_or(false);
        let hand_ord = if sneaking { base_hand_ord | 2 } else { base_hand_ord };
        let patch = frame::extract_item_patch(event.stack);

        if let Ok(mut g) = ACTIVE_MOD_USE_HAND.lock() {
            g.get_or_insert_with(HashMap::new).insert(uuid, event.hand);
        }

        let raw = {
            let _guard = unsafe { ServerFrameGuard::push(host) };
            self.jvm.dispatch_item_use_start(
                &dim,
                hand_ord,
                &item_id,
                event.stack.count() as i32,
                event.stack.damage() as i32,
                &patch,
                0,
                uuid,
            )
        };
        if let Ok(parsed) = serde_json::from_str::<UseStartJson>(&raw) {
            if parsed.hand_changed {
                if let Some(meta) = &parsed.hand {
                    apply_hand_change_from_meta(host, uuid, event.hand, meta);
                }
            }
            if let Some(d) = parsed.duration {
                if d > 0 {
                    event.duration = d;
                }
            }
            if parsed.cancel {
                if let Ok(mut g) = ACTIVE_MOD_USE_HAND.lock() {
                    if let Some(m) = g.as_mut() {
                        m.remove(&uuid);
                    }
                }
                return Flow::Cancel;
            }
        }
        Flow::Continue
    }

    fn living_entity_use_item_finish(
        &self,
        host: HostSide<'_>,
        event: &mut LivingEntityUseItemFinishEvent<'_>,
    ) {
        let HostSide::Server(host) = host else {
            return;
        };
        if event.entity.is_some() {
            return;
        }
        let item_id = event.stack.item().id(&*host).to_owned();
        if item_id.starts_with("minecraft:") {
            return;
        }
        let Some(player) = host
            .players()
            .acting_player()
            .or_else(|| host.players().server_players().into_iter().next())
        else {
            return;
        };
        let uuid = player.uuid();
        if let Ok(mut g) = ACTIVE_MOD_USE_HAND.lock() {
            if let Some(m) = g.as_mut() {
                m.remove(&uuid);
            }
        }
        let dim = player
            .dimension(&*host)
            .map(|id| id.to_string())
            .unwrap_or_else(|| "minecraft:overworld".to_owned());
        let hand_ord = match event.hand {
            Hand::Main => 0,
            Hand::Off => 1,
        };
        let patch = frame::extract_item_patch(event.stack);
        let raw = {
            let _guard = unsafe { ServerFrameGuard::push(host) };
            self.jvm.dispatch_item_use_finish(
                &dim,
                hand_ord,
                &item_id,
                event.stack.count() as i32,
                event.stack.damage() as i32,
                &patch,
                0,
                uuid,
            )
        };
        if let Ok(parsed) = serde_json::from_str::<UseFinishJson>(&raw) {
            if parsed.changed {
                if parsed.empty || parsed.count == 0 || parsed.id.is_empty() || parsed.id == "minecraft:air" {
                    *event.result = None;
                } else if let Some(next_stack) = frame::build_horizon_stack(
                    &parsed.id,
                    parsed.count,
                    parsed.damage,
                    &parsed.patch,
                    parsed.glint,
                ) {
                    *event.result = Some(next_stack);
                }
            }
        }
        // Prevent holding right-click past a warp/item-finish from immediately clicking
        // the destination block (e.g. opening the target Waystone GUI right after scroll warp!).
        mark_item_finish(uuid);
        mark_block_use_handled(uuid);
        mark_item_use_handled(uuid);
    }

    fn compute_fov_modifier(
        &self,
        _host: &dyn ClientHost,
        event: &mut ComputeFovModifierEvent<'_>,
    ) {
        if let Some((mod_api::client::camera::UseItem::Other, ticks)) = event.player.using {
            // Smooth authentic pull-in FOV zoom for mod items using BOW animation (scrolls, warp stones, charged items)
            if LAST_MOD_USE_ANIM_ID.load(Ordering::Relaxed) == 4 && ticks > 0 {
                let progress = (ticks as f32 / 20.0).min(1.0);
                let zoom = 1.0 - (progress * progress * 0.15);
                event.modifier *= zoom;
            }
        }
    }

    fn menu_clicked(&self, host: &mut dyn ServerHost, event: &mut MenuClickedEvent) {
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm
            .dispatch_menu_click(event.uuid, event.window, event.slot, event.button, event.mode);
    }

    fn menu_closed(&self, host: &mut dyn ServerHost, event: &mut MenuClosedEvent) {
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm.dispatch_menu_closed(event.uuid, event.window);
    }

    fn living_death(&self, host: &mut dyn ServerHost, event: &mut LivingDeathEvent<'_>) -> Flow {
        let mut uuid: u128 = 0;
        let mut dim = "minecraft:overworld".to_owned();
        if event.kind == "minecraft:player" {
            let matched = host
                .players()
                .server_players()
                .into_iter()
                .find(|p| p.entity().id() == event.entity)
                .or_else(|| host.players().acting_player())
                .or_else(|| host.players().server_players().into_iter().next());
            if let Some(player) = matched {
                uuid = player.uuid();
                if let Some(d) = player.dimension(&*host) {
                    dim = d.to_string();
                }
            }
        }
        let _guard = unsafe { ServerFrameGuard::push(host) };
        let cancel = self.jvm.dispatch_living_death(
            &dim,
            event.entity as i32,
            uuid,
            event.kind,
            event.source.damage_type,
        );
        if cancel {
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn player_logged_in(&self, host: &mut dyn ServerHost, event: &mut PlayerLoggedInEvent<'_>) {
        let inserted = SYNCED_PLAYERS
            .lock()
            .ok()
            .map(|mut g| g.get_or_insert_with(HashSet::new).insert(event.player))
            .unwrap_or(true);
        if !inserted {
            return;
        }
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm
            .dispatch_player_connection(true, 0, event.player, event.name);
    }

    fn player_logged_out(&self, host: &mut dyn ServerHost, event: &mut PlayerLoggedOutEvent<'_>) {
        if let Ok(mut g) = SYNCED_PLAYERS.lock() {
            if let Some(set) = g.as_mut() {
                set.remove(&event.player);
            }
        }
        let _guard = unsafe { ServerFrameGuard::push(host) };
        self.jvm
            .dispatch_player_connection(false, 0, event.player, event.name);
    }

    fn player_changed_dimension(
        &self,
        _host: &mut dyn ServerHost,
        event: &mut PlayerChangedDimensionEvent<'_>,
    ) {
        log::info!(
            "[horizon-jvm] Player {} changed dimension: {} -> {}",
            event.name,
            event.from,
            event.to
        );
    }

    fn chunk_load(&self, _host: &mut dyn ServerHost, event: &mut ChunkLoadEvent<'_>) {
        if !event.new {
            return;
        }
        let dim = event.dimension.to_owned();
        if let Ok(mut q) = PENDING_NEW_CHUNKS.lock() {
            if q.len() < 256 {
                q.push((dim, event.chunk[0], event.chunk[1]));
            }
        }
    }

    fn client_tick_pre(&self, host: &mut dyn ClientHost, _event: &mut ClientTickPreEvent) {
        frame::flush_client_effects(host);
        edit_screen::on_client_tick(host, self.jvm);
    }

    fn screen_init_post(&self, host: &dyn ClientHost, event: &mut ScreenInitPostEvent<'_>) {
        OVERLAY_MOUSE_PRESSED.store(false, Ordering::Relaxed);
        if edit_screen::is_our_screen_open(host, event.screen.id) {
            return;
        }
        if is_vanilla_overlay_screen(event.screen.id, event.screen.menu) {
            let r = event.screen.rect;
            let gui_w = (r[0] * 2.0 + r[2]).max(427.0).round() as i32;
            let gui_h = (r[1] * 2.0 + r[3]).max(240.0).round() as i32;
            self.jvm.dispatch_vanilla_screen_init(
                event.screen.id,
                event.screen.menu.is_some(),
                gui_w,
                gui_h,
                r[0].round() as i32,
                r[1].round() as i32,
                r[2].round() as i32,
                r[3].round() as i32,
            );
        }
    }

    fn screen_render_post(&self, host: &dyn ClientHost, event: &mut ScreenRenderPostEvent<'_>) {
        if edit_screen::is_our_screen_open(host, event.screen.id) {
            edit_screen::render(host, event.draw, event.screen.mouse, self.jvm);
        } else if is_vanilla_overlay_screen(event.screen.id, event.screen.menu) {
            let size = event.draw.size();
            let r = event.screen.rect;
            let json = self.jvm.dispatch_vanilla_screen_render(
                event.screen.id,
                size[0].round() as i32,
                size[1].round() as i32,
                r[0].round() as i32,
                r[1].round() as i32,
                r[2].round() as i32,
                r[3].round() as i32,
                event.screen.mouse[0].round() as i32,
                event.screen.mouse[1].round() as i32,
                event.screen.partial_tick,
            );
            edit_screen::render_virtual_commands(host, event.draw, &json);
        }
    }

    fn screen_mouse_button_pressed_pre(
        &self,
        host: &dyn ClientHost,
        event: &mut ScreenMouseButtonPressedPreEvent<'_>,
    ) -> Flow {
        if edit_screen::is_our_screen_open(host, event.screen.id) {
            edit_screen::on_mouse_click(event.screen.mouse, event.button, self.jvm);
            Flow::Cancel
        } else if is_vanilla_overlay_screen(event.screen.id, event.screen.menu)
            && self.jvm.dispatch_vanilla_screen_mouse(
                event.screen.id,
                f64::from(event.screen.mouse[0]),
                f64::from(event.screen.mouse[1]),
                event.button as i32,
                true,
            )
        {
            OVERLAY_MOUSE_PRESSED.store(true, Ordering::Relaxed);
            Flow::Cancel
        } else {
            OVERLAY_MOUSE_PRESSED.store(false, Ordering::Relaxed);
            Flow::Continue
        }
    }

    fn screen_mouse_button_released_pre(
        &self,
        host: &dyn ClientHost,
        event: &mut ScreenMouseButtonReleasedPreEvent<'_>,
    ) -> Flow {
        if edit_screen::is_our_screen_open(host, event.screen.id) {
            edit_screen::on_mouse_release(event.screen.mouse, event.button, self.jvm);
            Flow::Cancel
        } else if OVERLAY_MOUSE_PRESSED.swap(false, Ordering::Relaxed)
            && is_vanilla_overlay_screen(event.screen.id, event.screen.menu)
        {
            self.jvm.dispatch_vanilla_screen_mouse(
                event.screen.id,
                f64::from(event.screen.mouse[0]),
                f64::from(event.screen.mouse[1]),
                event.button as i32,
                false,
            );
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn screen_mouse_scrolled_pre(
        &self,
        host: &dyn ClientHost,
        event: &mut ScreenMouseScrolledPreEvent<'_>,
    ) -> Flow {
        if edit_screen::is_our_screen_open(host, event.screen.id) {
            edit_screen::on_mouse_scroll(
                event.screen.mouse,
                [event.scroll[0] as f64, event.scroll[1] as f64],
                self.jvm,
            );
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn screen_key_pressed_pre(
        &self,
        host: &dyn ClientHost,
        event: &mut ScreenKeyPressedPreEvent<'_>,
    ) -> Flow {
        if edit_screen::is_our_screen_open(host, event.screen.id) {
            edit_screen::on_key_pressed(event.key, event.modifiers, self.jvm);
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn screen_key_released_pre(
        &self,
        host: &dyn ClientHost,
        event: &mut ScreenKeyReleasedPreEvent<'_>,
    ) -> Flow {
        if edit_screen::is_our_screen_open(host, event.screen.id) {
            edit_screen::on_key_released(event.key, event.modifiers, self.jvm);
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn screen_char_typed_pre(
        &self,
        host: &dyn ClientHost,
        event: &mut ScreenCharTypedPreEvent<'_>,
    ) -> Flow {
        if edit_screen::is_our_screen_open(host, event.screen.id) {
            edit_screen::on_char_typed(event.c, self.jvm);
            Flow::Cancel
        } else {
            Flow::Continue
        }
    }

    fn screen_closing(&self, host: &dyn ClientHost, event: &mut ScreenClosingEvent<'_>) {
        OVERLAY_MOUSE_PRESSED.store(false, Ordering::Relaxed);
        if edit_screen::is_our_screen_open(host, event.screen.id) {
            edit_screen::on_screen_closed(self.jvm);
        } else if is_vanilla_overlay_screen(event.screen.id, event.screen.menu) {
            self.jvm.dispatch_vanilla_screen_closed(event.screen.id);
        }
    }
}
