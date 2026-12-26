//! Native Horizon client modal GUI screens for Java mods.
//!
//! Renders authentic Minecraft 26.3 modal screens over Horizon's live blurred world:
//! 1. **Edit / Rename Screen** (`Edit Waystone`, etc.): text input, blinking cursor,
//!    random-name button (`?`), status row, and crisp Minecraft beveled `Save`/`Cancel` buttons.
//! 2. **Destination Selection Screen** (`Select your destination`, etc.): centered title,
//!    `Current Location: ...` subtitle, live search filter input, vertical stack of crisp
//!    Minecraft beveled destination buttons with live meter distances (`84m`, `3m`), disabled
//!    current-location row, and pagination when > 6 entries.

use crate::BRIDGE_MOD_ID;
use crate::frame;
use crate::jvm::EmbeddedJvm;
use mod_api::client::hud_layout::Blend;
use mod_api::{ClientHost, DrawContext, GuiDraw, Identifier, Text};
use serde::Deserialize;
use std::borrow::Cow;
use std::sync::Mutex;

const MAX_TEXT_CHARS: usize = 40;
const ITEMS_PER_PAGE: usize = 6;

#[derive(Clone, Copy, PartialEq, Eq)]
enum ScreenKind {
    Edit,
    Select,
    Virtual,
}

#[derive(Deserialize)]
#[serde(tag = "op")]
enum VirtualDrawCmd {
    #[serde(rename = "blur")]
    Blur,
    #[serde(rename = "fill")]
    Fill { x0: i32, y0: i32, x1: i32, y1: i32, c: u64 },
    #[serde(rename = "grad")]
    Grad { x0: i32, y0: i32, x1: i32, y1: i32, top: u64, bot: u64 },
    #[serde(rename = "sprite")]
    Sprite {
        id: String,
        x: i32,
        y: i32,
        w: i32,
        h: i32,
        c: u64,
        #[serde(default)]
        reg: Option<[i32; 4]>,
    },
    #[serde(rename = "tex")]
    Tex {
        id: String,
        x: i32,
        y: i32,
        w: i32,
        h: i32,
        u: f32,
        v: f32,
        sw: i32,
        sh: i32,
        tw: i32,
        th: i32,
        c: u64,
    },
    #[serde(rename = "text")]
    Text { s: String, x: i32, y: i32, c: u64, sh: bool },
    #[serde(rename = "item")]
    Item { id: String, x: i32, y: i32, #[serde(default)] cnt: i32 },
    #[serde(rename = "tooltip")]
    Tooltip { lines: Vec<String>, x: i32, y: i32 },
    #[serde(rename = "clip_push")]
    ClipPush { x: i32, y: i32, w: i32, h: i32 },
    #[serde(rename = "clip_pop")]
    ClipPop,
}

#[derive(Clone, Deserialize)]
struct SelectEntry {
    slot: i32,
    name: String,
    #[serde(default)]
    distance: String,
    #[serde(default)]
    current: bool,
}

struct ModScreenState {
    active: bool,
    kind: ScreenKind,
    wants_open: bool,
    wants_close: bool,
    uuid: u128,
    title: String,
    subtitle: String,
    text: String,
    cursor: usize, // character index into `text` (Edit name OR Selection search filter)
    candidates: Vec<String>,
    candidate_idx: usize,
    entries: Vec<SelectEntry>,
    page: usize,
    tick: u64,
    last_size: [f32; 2],
}

static STATE: Mutex<ModScreenState> = Mutex::new(ModScreenState {
    active: false,
    kind: ScreenKind::Edit,
    wants_open: false,
    wants_close: false,
    uuid: 0,
    title: String::new(),
    subtitle: String::new(),
    text: String::new(),
    cursor: 0,
    candidates: Vec::new(),
    candidate_idx: 0,
    entries: Vec::new(),
    page: 0,
    tick: 0,
    last_size: [427.0, 240.0],
});

static PENDING_SUBMITS: Mutex<Vec<(u128, String)>> = Mutex::new(Vec::new());
static PENDING_SELECT_CLICKS: Mutex<Vec<(u128, i32)>> = Mutex::new(Vec::new());

/// Called from Java server thread (`NativeBridge.openEditScreen`).
pub fn request_open(
    uuid: u128,
    title: &str,
    initial_text: &str,
    subtitle: &str,
    candidates_json: &str,
) {
    let candidates: Vec<String> = serde_json::from_str(candidates_json).unwrap_or_default();
    if let Ok(mut st) = STATE.lock() {
        st.kind = ScreenKind::Edit;
        st.uuid = uuid;
        st.title = if title.is_empty() {
            "Edit".to_owned()
        } else {
            title.to_owned()
        };
        st.subtitle = subtitle.to_owned();
        st.text = initial_text.chars().take(MAX_TEXT_CHARS).collect();
        st.cursor = st.text.chars().count();
        st.candidates = candidates;
        st.candidate_idx = 0;
        st.entries.clear();
        st.page = 0;
        st.active = true;
        st.wants_open = true;
        st.wants_close = false;
        st.tick = 0;
    }
}

/// Called from Java server thread (`NativeBridge.openSelectionScreen`).
pub fn request_open_selection(
    uuid: u128,
    title: &str,
    subtitle: &str,
    entries_json: &str,
) {
    let entries: Vec<SelectEntry> = serde_json::from_str(entries_json).unwrap_or_default();
    if let Ok(mut st) = STATE.lock() {
        st.kind = ScreenKind::Select;
        st.uuid = uuid;
        st.title = if title.is_empty() {
            "Select your destination".to_owned()
        } else {
            title.to_owned()
        };
        st.subtitle = subtitle.to_owned();
        st.text.clear();
        st.cursor = 0;
        st.candidates.clear();
        st.candidate_idx = 0;
        st.entries = entries;
        st.page = 0;
        st.active = true;
        st.wants_open = true;
        st.wants_close = false;
        st.tick = 0;
    }
}

/// Drained on the server thread (`server_tick`) to deliver confirmed edits into the JVM.
pub fn take_pending_submits() -> Vec<(u128, String)> {
    match PENDING_SUBMITS.lock() {
        Ok(mut q) if !q.is_empty() => core::mem::take(&mut *q),
        _ => Vec::new(),
    }
}

/// Drained on the server thread (`server_tick`) to deliver destination clicks into the JVM.
pub fn take_pending_select_clicks() -> Vec<(u128, i32)> {
    match PENDING_SELECT_CLICKS.lock() {
        Ok(mut q) if !q.is_empty() => core::mem::take(&mut *q),
        _ => Vec::new(),
    }
}

/// Called from Java (`NativeBridge.setClientScreenOpen`) when a REAL MC 26.3 Screen opens or closes!
pub fn set_virtual_screen_open(open: bool) {
    if let Ok(mut st) = STATE.lock() {
        if open {
            st.kind = ScreenKind::Virtual;
            st.active = true;
            st.wants_open = true;
            st.wants_close = false;
            st.tick = 0;
        } else if st.kind == ScreenKind::Virtual {
            st.active = false;
            st.wants_open = false;
            st.wants_close = true;
        }
    }
}

pub fn is_virtual_active() -> bool {
    STATE
        .lock()
        .map(|st| st.active && st.kind == ScreenKind::Virtual)
        .unwrap_or(false)
}

/// Polled on `client_tick_pre` to open/close Horizon's native mod screen safely on the client thread.
pub fn on_client_tick(host: &mut dyn ClientHost, jvm: &EmbeddedJvm) {
    let (open_now, close_now, tick_virtual) = match STATE.lock() {
        Ok(mut st) => {
            if st.active {
                st.tick = st.tick.wrapping_add(1);
            }
            let o = core::mem::take(&mut st.wants_open);
            let c = core::mem::take(&mut st.wants_close);
            let tv = st.active && st.kind == ScreenKind::Virtual;
            (o, c, tv)
        }
        Err(_) => (false, false, false),
    };
    if close_now {
        host.mod_screen_close(BRIDGE_MOD_ID);
    } else if open_now {
        let _ = host.mod_screen_open(BRIDGE_MOD_ID);
    }
    if tick_virtual && host.mod_screen() == Some(BRIDGE_MOD_ID) {
        jvm.dispatch_client_screen_tick();
    }
}

pub fn is_our_screen_open(host: &dyn ClientHost, screen_id: &str) -> bool {
    screen_id == "mod" && host.mod_screen() == Some(BRIDGE_MOD_ID)
}

fn contains(rect: [f32; 4], pt: [f32; 2]) -> bool {
    pt[0] >= rect[0]
        && pt[0] <= rect[0] + rect[2]
        && pt[1] >= rect[1]
        && pt[1] <= rect[1] + rect[3]
}

fn draw_button_box(draw: &mut dyn DrawContext, rect: [f32; 4], hovered: bool, disabled: bool) {
    let [x, y, w, h] = rect;
    if disabled {
        draw.fill([x, y, w, h], 0xFF000000);
        draw.fill([x + 1.0, y + 1.0, w - 2.0, h - 2.0], 0xFF383838);
        return;
    }
    let border = if hovered { 0xFFFFFFFF } else { 0xFF000000 };
    let face = if hovered { 0xFF6A749A } else { 0xFF6E6E6E };
    let top_hi = if hovered { 0xFF8B97C4 } else { 0xFF9A9A9A };
    let bot_sh = if hovered { 0xFF474E6B } else { 0xFF444444 };
    draw.fill([x, y, w, h], border);
    draw.fill([x + 1.0, y + 1.0, w - 2.0, h - 2.0], face);
    draw.fill([x + 1.0, y + 1.0, w - 2.0, 1.0], top_hi);
    draw.fill([x + 1.0, y + 1.0, 1.0, h - 2.0], top_hi);
    draw.fill([x + 1.0, y + h - 2.0, w - 2.0, 1.0], bot_sh);
    draw.fill([x + w - 2.0, y + 1.0, 1.0, h - 2.0], bot_sh);
}

fn draw_button(draw: &mut dyn DrawContext, rect: [f32; 4], label: &str, hovered: bool) {
    draw_button_box(draw, rect, hovered, false);
    let [x, y, w, h] = rect;
    let tw = draw.text_width(label);
    let tx = x + ((w - tw) * 0.5).floor();
    let ty = y + ((h - 8.0) * 0.5).floor();
    let color = if hovered { 0xFFFFFFA0 } else { 0xFFFFFFFF };
    draw.text(label, [tx, ty], color, true);
}

fn draw_destination_button(
    draw: &mut dyn DrawContext,
    rect: [f32; 4],
    entry: &SelectEntry,
    hovered: bool,
) {
    draw_button_box(draw, rect, hovered, entry.current);
    let [x, y, w, h] = rect;
    let ty = y + ((h - 8.0) * 0.5).floor();

    // Right-aligned live distance label (e.g. "84m", "3m"), matching Official MC 26.3
    let dist_w = if !entry.current && !entry.distance.is_empty() {
        let dw = draw.text_width(&entry.distance);
        let dx = x + w - dw - 6.0;
        let dist_color = if hovered { 0xFFE8E8FF } else { 0xFFC8C8C8 };
        draw.text(&entry.distance, [dx, ty], dist_color, true);
        dw + 10.0
    } else {
        0.0
    };

    // Centered Waystone name (shifted slightly left if distance is shown)
    let name_w = draw.text_width(&entry.name);
    let avail_w = (w - dist_w).max(40.0);
    let tx = x + ((avail_w - name_w) * 0.5).floor().max(6.0);
    let name_color = if entry.current {
        0xFF888888
    } else if hovered {
        0xFF55FFFF
    } else {
        0xFFFFFFFF
    };
    draw.text(&entry.name, [tx, ty], name_color, true);
}

// ---- Edit Screen Layout ----

#[derive(Clone, Copy)]
struct EditLayout {
    title_y: f32,
    input_rect: [f32; 4],
    random_rect: [f32; 4],
    info_rect: [f32; 4],
    save_rect: [f32; 4],
    cancel_rect: [f32; 4],
    hint_y: f32,
    cx: f32,
}

fn compute_edit_layout(size: [f32; 2]) -> EditLayout {
    let cx = (size[0] * 0.5).floor();
    let cy = (size[1] * 0.5).floor();
    let total_w = 224.0;
    let left = cx - total_w * 0.5;
    EditLayout {
        title_y: cy - 54.0,
        input_rect: [left, cy - 34.0, 200.0, 20.0],
        random_rect: [left + 204.0, cy - 34.0, 20.0, 20.0],
        info_rect: [left, cy - 6.0, total_w, 20.0],
        save_rect: [left, cy + 26.0, 108.0, 20.0],
        cancel_rect: [left + 116.0, cy + 26.0, 108.0, 20.0],
        hint_y: cy + 54.0,
        cx,
    }
}

// ---- Selection Screen Layout ----

struct SelectLayout {
    cx: f32,
    title_y: f32,
    subtitle_y: f32,
    search_rect: [f32; 4],
    list_x: f32,
    list_y: f32,
    list_w: f32,
    row_h: f32,
    row_gap: f32,
    prev_rect: [f32; 4],
    next_rect: [f32; 4],
    hint_y: f32,
}

fn compute_select_layout(size: [f32; 2], visible_rows: usize, has_subtitle: bool, has_pages: bool) -> SelectLayout {
    let cx = (size[0] * 0.5).floor();
    let cy = (size[1] * 0.5).floor();
    let list_w = 210.0;
    let list_x = cx - list_w * 0.5;
    let row_h = 20.0;
    let row_gap = 4.0;
    let rows_clamped = visible_rows.clamp(1, ITEMS_PER_PAGE) as f32;
    let list_h = rows_clamped * (row_h + row_gap) - row_gap;
    let header_h = if has_subtitle { 58.0 } else { 44.0 };
    let footer_h = if has_pages { 34.0 } else { 14.0 };
    let total_h = header_h + list_h + footer_h;
    let top = (cy - total_h * 0.5).floor().max(18.0);

    let title_y = top;
    let subtitle_y = top + 14.0;
    let search_y = if has_subtitle { top + 30.0 } else { top + 16.0 };
    let list_y = search_y + 28.0;
    let nav_y = list_y + list_h + 8.0;
    let hint_y = if has_pages { nav_y + 26.0 } else { nav_y + 4.0 };

    SelectLayout {
        cx,
        title_y,
        subtitle_y,
        search_rect: [list_x, search_y, list_w, 20.0],
        list_x,
        list_y,
        list_w,
        row_h,
        row_gap,
        prev_rect: [list_x, nav_y, 76.0, 20.0],
        next_rect: [list_x + list_w - 76.0, nav_y, 76.0, 20.0],
        hint_y,
    }
}

fn filtered_entries<'a>(entries: &'a [SelectEntry], query: &str) -> Vec<&'a SelectEntry> {
    let q = query.trim().to_ascii_lowercase();
    if q.is_empty() {
        entries.iter().collect()
    } else {
        entries
            .iter()
            .filter(|e| e.name.to_ascii_lowercase().contains(&q))
            .collect()
    }
}

/// Renders whichever native Java mod screen is active over Horizon's world.
pub fn render(host: &dyn ClientHost, draw: &mut dyn DrawContext, mouse: [f32; 2], jvm: &EmbeddedJvm) {
    let size = draw.size();
    let (kind, title, subtitle, text, cursor, tick, entries, page) = match STATE.lock() {
        Ok(mut st) => {
            st.last_size = size;
            (
                st.kind,
                st.title.clone(),
                st.subtitle.clone(),
                st.text.clone(),
                st.cursor,
                st.tick,
                st.entries.clone(),
                st.page,
            )
        }
        Err(_) => return,
    };

    if kind == ScreenKind::Virtual {
        render_virtual_screen(host, draw, size, mouse, jvm);
        return;
    }

    // 1. Vanilla MC 26.3 blurred dark overlay
    let _ = host.apply_screen_blur();
    draw.fill([0.0, 0.0, size[0], size[1]], 0x90101010);

    match kind {
        ScreenKind::Edit => {
            render_edit_screen(draw, size, mouse, &title, &subtitle, &text, cursor, tick);
        }
        ScreenKind::Select => {
            render_select_screen(draw, size, mouse, &title, &subtitle, &text, cursor, tick, &entries, page);
        }
        ScreenKind::Virtual => {}
    }
}

fn render_virtual_screen(
    host: &dyn ClientHost,
    draw: &mut dyn DrawContext,
    size: [f32; 2],
    mouse: [f32; 2],
    jvm: &EmbeddedJvm,
) {
    let json = jvm.dispatch_client_screen_render(
        size[0].round() as i32,
        size[1].round() as i32,
        mouse[0].round() as i32,
        mouse[1].round() as i32,
        0.5,
    );
    render_virtual_commands(host, draw, &json);
}

/// Renders a JSON array of `HorizonGuiGraphics` virtual draw commands directly onto Horizon's
/// Vulkan `DrawContext` (shared by both full modal Java Screens and vanilla-screen mod overlays).
pub fn render_virtual_commands(host: &dyn ClientHost, draw: &mut dyn DrawContext, json: &str) {
    if json.is_empty() || json == "[]" {
        return;
    }
    let cmds: Vec<VirtualDrawCmd> = serde_json::from_str(json).unwrap_or_default();
    let mut open_clips: u32 = 0;

    for cmd in cmds {
        match cmd {
            VirtualDrawCmd::Blur => {
                let _ = host.apply_screen_blur();
            }
            VirtualDrawCmd::Fill { x0, y0, x1, y1, c } => {
                draw.fill(
                    [x0 as f32, y0 as f32, (x1 - x0) as f32, (y1 - y0) as f32],
                    c as u32,
                );
            }
            VirtualDrawCmd::Grad { x0, y0, x1, y1, top, bot } => {
                draw.fill_gradient(
                    [x0 as f32, y0 as f32, (x1 - x0) as f32, (y1 - y0) as f32],
                    top as u32,
                    bot as u32,
                );
            }
            VirtualDrawCmd::Sprite { id, x, y, w, h, c, reg } => {
                let color = c as u32;
                if let Some(vanilla_path) = id.strip_prefix("minecraft:") {
                    let _ = draw.gui_paint(&[GuiDraw::Sprite {
                        sprite: Cow::Owned(vanilla_path.to_owned()),
                        x,
                        y,
                        w,
                        h,
                        region: reg,
                        color,
                        blend: Blend::Textured,
                    }]);
                } else if let Some((ns, path)) = id.split_once(':') {
                    // On Official Horizon 11cd4438 SDK, mod GUI sprites registered in TextureAtlas::Gui
                    // live in `atlas.sprites` under `<ns>:gui/sprites/<path>` and are drawn directly
                    // via `GuiDraw::Blit` (which performs exact key lookup without a vanilla-only prefix).
                    let atlas_key = format!("{ns}:gui/sprites/{path}");
                    let (uv, src, tex) = match reg {
                        Some([sw, sh, u, v]) if sw > 0 && sh > 0 => {
                            ([u as f32, v as f32], [w, h], [sw, sh])
                        }
                        _ => ([0.0, 0.0], [1, 1], [1, 1]),
                    };
                    let _ = draw.gui_paint(&[GuiDraw::Blit {
                        texture: Cow::Owned(atlas_key),
                        blend: Blend::Textured,
                        x,
                        y,
                        w,
                        h,
                        uv,
                        src,
                        tex,
                        color,
                    }]);
                } else {
                    let _ = draw.gui_paint(&[GuiDraw::Sprite {
                        sprite: Cow::Owned(id),
                        x,
                        y,
                        w,
                        h,
                        region: reg,
                        color,
                        blend: Blend::Textured,
                    }]);
                }
            }
            VirtualDrawCmd::Tex { id, x, y, w, h, u, v, sw, sh, tw, th, c } => {
                if tw > 0 && th > 0 {
                    let (ns, rest) = id.split_once(':').unwrap_or(("minecraft", id.as_str()));
                    let path = if rest.ends_with(".png") {
                        rest.to_owned()
                    } else if rest.starts_with("textures/") {
                        format!("{rest}.png")
                    } else {
                        format!("textures/{rest}.png")
                    };
                    if let Ok(tex_id) = Identifier::from_parts(ns, &path) {
                        let _ = draw.gui_paint(&[GuiDraw::Texture {
                            id: tex_id,
                            x,
                            y,
                            w,
                            h,
                            uv: [u, v],
                            src: [sw, sh],
                            tex: [tw, th],
                            color: c as u32,
                        }]);
                    }
                }
            }
            VirtualDrawCmd::Text { s, x, y, c, sh } => {
                draw.text(&s, [x as f32, y as f32], c as u32, sh);
            }
            VirtualDrawCmd::Item { id, x, y, cnt } => {
                if let Some(key) = frame::lookup_item_key_on(host, &id) {
                    draw.item(key, [x as f32, y as f32], 16.0);
                }
                if cnt > 1 {
                    let label = cnt.to_string();
                    let lw = draw.text_width(&label);
                    draw.text(
                        &label,
                        [(x as f32) + 17.0 - lw, (y as f32) + 9.0],
                        0xFFFFFFFF,
                        true,
                    );
                }
            }
            VirtualDrawCmd::Tooltip { lines, x, y } => {
                let text_lines: Vec<Text> = lines.into_iter().map(Text::literal).collect();
                let _ = draw.gui_tooltip(&text_lines, [x as f32, y as f32]);
            }
            VirtualDrawCmd::ClipPush { x, y, w, h } => {
                if draw.push_clip([x as f32, y as f32, w as f32, h as f32]).is_ok() {
                    open_clips += 1;
                }
            }
            VirtualDrawCmd::ClipPop => {
                if open_clips > 0 {
                    let _ = draw.pop_clip();
                    open_clips -= 1;
                }
            }
        }
    }

    while open_clips > 0 {
        let _ = draw.pop_clip();
        open_clips -= 1;
    }
}

#[allow(clippy::too_many_arguments)]
fn render_edit_screen(
    draw: &mut dyn DrawContext,
    size: [f32; 2],
    mouse: [f32; 2],
    title: &str,
    subtitle: &str,
    text: &str,
    cursor: usize,
    tick: u64,
) {
    let layout = compute_edit_layout(size);

    let title_w = draw.text_width(title);
    draw.text(
        title,
        [layout.cx - (title_w * 0.5).floor(), layout.title_y],
        0xFFFFFFFF,
        true,
    );

    let ir = layout.input_rect;
    draw.fill(ir, 0xFFFFFFFF);
    draw.fill([ir[0] + 1.0, ir[1] + 1.0, ir[2] - 2.0, ir[3] - 2.0], 0xFF000000);

    let text_x = ir[0] + 5.0;
    let text_y = ir[1] + 6.0;
    if text.is_empty() {
        draw.text("Untitled Waystone", [text_x, text_y], 0xFF707070, false);
    } else {
        draw.text(text, [text_x, text_y], 0xFFE0E0E0, true);
    }

    if (tick / 6) % 2 == 0 {
        let prefix: String = text.chars().take(cursor).collect();
        let cx = text_x + draw.text_width(&prefix);
        draw.fill([cx, ir[1] + 4.0, 1.0, 12.0], 0xFFD0D0D0);
    }

    let hover_random = contains(layout.random_rect, mouse);
    draw_button(draw, layout.random_rect, "?", hover_random);

    let info = layout.info_rect;
    let mut text_offset_x = info[0];
    if let Some(pearl_key) = frame::lookup_item_key("minecraft:ender_pearl") {
        draw.fill([info[0], info[1], 20.0, 20.0], 0xFF606060);
        draw.fill([info[0] + 1.0, info[1] + 1.0, 18.0, 18.0], 0xFF282828);
        draw.item(pearl_key, [info[0] + 2.0, info[1] + 2.0], 16.0);
        text_offset_x = info[0] + 26.0;
    }
    draw.text(subtitle, [text_offset_x, info[1] + 6.0], 0xFFE0E0E0, true);

    let hover_save = contains(layout.save_rect, mouse);
    let hover_cancel = contains(layout.cancel_rect, mouse);
    draw_button(draw, layout.save_rect, "Save", hover_save);
    draw_button(draw, layout.cancel_rect, "Cancel", hover_cancel);

    let hint = "Enter: Save  |  ?: Random Name  |  Esc: Cancel";
    let hint_w = draw.text_width(hint);
    draw.text(
        hint,
        [layout.cx - (hint_w * 0.5).floor(), layout.hint_y],
        0xFFA0A0A0,
        true,
    );
}

#[allow(clippy::too_many_arguments)]
fn render_select_screen(
    draw: &mut dyn DrawContext,
    size: [f32; 2],
    mouse: [f32; 2],
    title: &str,
    subtitle: &str,
    query: &str,
    cursor: usize,
    tick: u64,
    entries: &[SelectEntry],
    page: usize,
) {
    let filtered = filtered_entries(entries, query);
    let total_pages = filtered.len().div_ceil(ITEMS_PER_PAGE).max(1);
    let cur_page = page.min(total_pages - 1);
    let start = cur_page * ITEMS_PER_PAGE;
    let slice: &[&SelectEntry] = if start < filtered.len() {
        &filtered[start..(start + ITEMS_PER_PAGE).min(filtered.len())]
    } else {
        &[]
    };

    let has_subtitle = !subtitle.is_empty();
    let has_pages = total_pages > 1;
    let layout = compute_select_layout(size, slice.len().max(1), has_subtitle, has_pages);

    // 1. Centered Title ("Select your destination")
    let title_w = draw.text_width(title);
    draw.text(
        title,
        [layout.cx - (title_w * 0.5).floor(), layout.title_y],
        0xFFFFFFFF,
        true,
    );

    // 2. Centered Subtitle ("Current Location: ...")
    if has_subtitle {
        let sub_w = draw.text_width(subtitle);
        draw.text(
            subtitle,
            [layout.cx - (sub_w * 0.5).floor(), layout.subtitle_y],
            0xFFD8D8D8,
            true,
        );
    }

    // 3. Search box (like Official MC 26.3 Waystones selection screen)
    let sr = layout.search_rect;
    draw.fill(sr, 0xFFA0A0A0);
    draw.fill([sr[0] + 1.0, sr[1] + 1.0, sr[2] - 2.0, sr[3] - 2.0], 0xFF000000);
    let sx = sr[0] + 5.0;
    let sy = sr[1] + 6.0;
    if query.is_empty() {
        draw.text("Search...", [sx, sy], 0xFF707070, false);
    } else {
        draw.text(query, [sx, sy], 0xFFE0E0E0, true);
    }
    if (tick / 6) % 2 == 0 {
        let prefix: String = query.chars().take(cursor).collect();
        let cx = sx + draw.text_width(&prefix);
        draw.fill([cx, sr[1] + 4.0, 1.0, 12.0], 0xFFD0D0D0);
    }

    // 4. Destination buttons stack
    if slice.is_empty() {
        let empty_msg = "No matching waystones";
        let ew = draw.text_width(empty_msg);
        draw.text(
            empty_msg,
            [layout.cx - (ew * 0.5).floor(), layout.list_y + 6.0],
            0xFFA0A0A0,
            true,
        );
    } else {
        for (i, entry) in slice.iter().enumerate() {
            let y = layout.list_y + (i as f32) * (layout.row_h + layout.row_gap);
            let rect = [layout.list_x, y, layout.list_w, layout.row_h];
            let hovered = !entry.current && contains(rect, mouse);
            draw_destination_button(draw, rect, entry, hovered);
        }
    }

    // 5. Pagination controls when > 6 destinations
    if has_pages {
        let prev_disabled = cur_page == 0;
        let next_disabled = cur_page + 1 >= total_pages;
        if prev_disabled {
            draw_button_box(draw, layout.prev_rect, false, true);
            let tw = draw.text_width("< Prev");
            draw.text(
                "< Prev",
                [layout.prev_rect[0] + ((layout.prev_rect[2] - tw) * 0.5).floor(), layout.prev_rect[1] + 6.0],
                0xFF707070,
                true,
            );
        } else {
            draw_button(draw, layout.prev_rect, "< Prev", contains(layout.prev_rect, mouse));
        }

        let page_label = format!("{}/{}", cur_page + 1, total_pages);
        let pw = draw.text_width(&page_label);
        draw.text(
            &page_label,
            [layout.cx - (pw * 0.5).floor(), layout.prev_rect[1] + 6.0],
            0xFFE0E0E0,
            true,
        );

        if next_disabled {
            draw_button_box(draw, layout.next_rect, false, true);
            let tw = draw.text_width("Next >");
            draw.text(
                "Next >",
                [layout.next_rect[0] + ((layout.next_rect[2] - tw) * 0.5).floor(), layout.next_rect[1] + 6.0],
                0xFF707070,
                true,
            );
        } else {
            draw_button(draw, layout.next_rect, "Next >", contains(layout.next_rect, mouse));
        }
    }

    // 6. Subtle hint
    let hint = "Click destination to teleport  |  Type to search  |  Esc: Close";
    let hint_w = draw.text_width(hint);
    draw.text(
        hint,
        [layout.cx - (hint_w * 0.5).floor(), layout.hint_y],
        0xFFA0A0A0,
        true,
    );
}

fn submit_edit_and_close(st: &mut ModScreenState) {
    let final_name = st.text.trim().to_owned();
    if !final_name.is_empty() {
        if let Ok(mut q) = PENDING_SUBMITS.lock() {
            q.push((st.uuid, final_name));
        }
    }
    st.active = false;
    st.wants_close = true;
}

fn select_slot_and_close(st: &mut ModScreenState, slot: i32) {
    if let Ok(mut q) = PENDING_SELECT_CLICKS.lock() {
        q.push((st.uuid, slot));
    }
    st.active = false;
    st.wants_close = true;
}

/// Maps Horizon key names to MC 26.3 `(sdl_scancode, sdl_keycode)` for `KeyEvent(key, keycode, modifiers)`.
/// MC 26.3's `EditBox.keyPressed` switches on `shortcutKey()` (`keycode`: Backspace=8, Delete=127,
/// Home=0x4000004A, End=0x4000004D, Right=0x4000004F, Left=0x40000050, Enter=13, Escape=27).
fn horizon_key_to_sdl(key: &str) -> (i32, i32) {
    const SDLK_SCANCODE_MASK: i32 = 1 << 30;
    let k = key.to_ascii_lowercase();
    let tail = k.rsplit('.').next().unwrap_or(&k);
    match tail {
        "escape" | "esc" => (41, 27),
        "enter" | "return" | "numpadenter" => (40, 13),
        "tab" => (43, 9),
        "backspace" | "numpadbackspace" => (42, 8),
        "insert" => (73, 73 | SDLK_SCANCODE_MASK),
        "delete" => (76, 127),
        "right" | "arrowright" => (79, 79 | SDLK_SCANCODE_MASK),
        "left" | "arrowleft" => (80, 80 | SDLK_SCANCODE_MASK),
        "down" | "arrowdown" => (81, 81 | SDLK_SCANCODE_MASK),
        "up" | "arrowup" => (82, 82 | SDLK_SCANCODE_MASK),
        "pageup" | "page_up" => (75, 75 | SDLK_SCANCODE_MASK),
        "pagedown" | "page_down" => (78, 78 | SDLK_SCANCODE_MASK),
        "home" => (74, 74 | SDLK_SCANCODE_MASK),
        "end" => (77, 77 | SDLK_SCANCODE_MASK),
        "space" => (44, 32),
        "shiftleft" | "left_shift" | "lshift" => (225, 225 | SDLK_SCANCODE_MASK),
        "controlleft" | "left_control" | "lcontrol" => (224, 224 | SDLK_SCANCODE_MASK),
        "altleft" | "left_alt" | "lalt" => (226, 226 | SDLK_SCANCODE_MASK),
        "shiftright" | "right_shift" | "rshift" => (229, 229 | SDLK_SCANCODE_MASK),
        "controlright" | "right_control" | "rcontrol" => (228, 228 | SDLK_SCANCODE_MASK),
        "altright" | "right_alt" | "ralt" => (230, 230 | SDLK_SCANCODE_MASK),
        other => {
            let single = other
                .strip_prefix("key")
                .filter(|s| s.len() == 1)
                .or_else(|| other.strip_prefix("digit").filter(|s| s.len() == 1))
                .or_else(|| (other.len() == 1).then_some(other));
            if let Some(ch) = single.and_then(|s| s.chars().next()) {
                if ch.is_ascii_alphabetic() {
                    let lower = ch.to_ascii_lowercase();
                    return (4 + (lower as i32 - 'a' as i32), lower as i32);
                }
                if ch == '0' {
                    return (39, '0' as i32);
                }
                if ('1'..='9').contains(&ch) {
                    return (30 + (ch as i32 - '1' as i32), ch as i32);
                }
            }
            (0, 0)
        }
    }
}

/// Handles printable character input while our screen is open.
pub fn on_char_typed(c: char, jvm: &EmbeddedJvm) {
    if is_virtual_active() {
        if !c.is_control() {
            let _ = jvm.dispatch_client_screen_char(c as i32);
        }
        return;
    }
    if c.is_control() {
        return;
    }
    if let Ok(mut st) = STATE.lock() {
        if !st.active {
            return;
        }
        let mut chars: Vec<char> = st.text.chars().collect();
        if chars.len() >= MAX_TEXT_CHARS {
            return;
        }
        let idx = st.cursor.min(chars.len());
        chars.insert(idx, c);
        st.text = chars.into_iter().collect();
        st.cursor = idx + 1;
        if st.kind == ScreenKind::Select {
            st.page = 0;
        }
        st.tick = 0;
    }
}

/// Handles navigation, backspace, delete, Enter, and Escape.
pub fn on_key_pressed(key: &str, modifiers: u32, jvm: &EmbeddedJvm) {
    if is_virtual_active() {
        let (scancode, keycode) = horizon_key_to_sdl(key);
        let _ = jvm.dispatch_client_screen_key(scancode, keycode, modifiers as i32, true);
        return;
    }
    let k = key.to_ascii_lowercase();
    let ctrl = (modifiers & 2) != 0;
    if let Ok(mut st) = STATE.lock() {
        if !st.active {
            return;
        }
        let mut chars: Vec<char> = st.text.chars().collect();
        let idx = st.cursor.min(chars.len());

        if k.ends_with("enter") || k == "return" {
            match st.kind {
                ScreenKind::Edit => submit_edit_and_close(&mut st),
                ScreenKind::Select => {
                    let first_slot = filtered_entries(&st.entries, &st.text)
                        .into_iter()
                        .find(|e| !e.current)
                        .map(|e| e.slot);
                    if let Some(slot) = first_slot {
                        select_slot_and_close(&mut st, slot);
                    }
                }
                ScreenKind::Virtual => {}
            }
            return;
        }
        if k.ends_with("escape") || k == "esc" {
            st.active = false;
            st.wants_close = true;
            return;
        }
        if k.ends_with("backspace") {
            if ctrl {
                st.text.clear();
                st.cursor = 0;
            } else if idx > 0 {
                chars.remove(idx - 1);
                st.text = chars.into_iter().collect();
                st.cursor = idx - 1;
            }
            if st.kind == ScreenKind::Select {
                st.page = 0;
            }
            st.tick = 0;
            return;
        }
        if k.ends_with("delete") {
            if idx < chars.len() {
                chars.remove(idx);
                st.text = chars.into_iter().collect();
            }
            if st.kind == ScreenKind::Select {
                st.page = 0;
            }
            st.tick = 0;
            return;
        }
        if k.ends_with("left") {
            st.cursor = idx.saturating_sub(1);
            st.tick = 0;
            return;
        }
        if k.ends_with("right") {
            st.cursor = (idx + 1).min(chars.len());
            st.tick = 0;
            return;
        }
        if k.ends_with("home") {
            st.cursor = 0;
            st.tick = 0;
            return;
        }
        if k.ends_with("end") {
            st.cursor = chars.len();
            st.tick = 0;
            return;
        }
        if ctrl && k.ends_with(".a") {
            st.text.clear();
            st.cursor = 0;
            if st.kind == ScreenKind::Select {
                st.page = 0;
            }
            st.tick = 0;
        }
    }
}

pub fn on_key_released(key: &str, modifiers: u32, jvm: &EmbeddedJvm) {
    if is_virtual_active() {
        let (scancode, keycode) = horizon_key_to_sdl(key);
        let _ = jvm.dispatch_client_screen_key(scancode, keycode, modifiers as i32, false);
    }
}

pub fn on_mouse_release(mouse: [f32; 2], button: i32, jvm: &EmbeddedJvm) {
    if is_virtual_active() {
        let _ = jvm.dispatch_client_screen_mouse(mouse[0] as f64, mouse[1] as f64, button, false);
    }
}

pub fn on_mouse_scroll(mouse: [f32; 2], scroll: [f64; 2], jvm: &EmbeddedJvm) {
    if is_virtual_active() {
        let _ = jvm.dispatch_client_screen_scroll(mouse[0] as f64, mouse[1] as f64, scroll[0], scroll[1]);
    }
}

pub fn on_screen_closed(jvm: &EmbeddedJvm) {
    let was_virtual = if let Ok(mut st) = STATE.lock() {
        let v = st.kind == ScreenKind::Virtual && st.active;
        st.active = false;
        st.wants_open = false;
        st.wants_close = false;
        v
    } else {
        false
    };
    if was_virtual {
        jvm.dispatch_client_screen_closed();
    }
}

/// Handles left mouse clicks for Virtual Screen, Edit Screen, and Destination Selection Screen.
pub fn on_mouse_click(mouse: [f32; 2], button: i32, jvm: &EmbeddedJvm) {
    if is_virtual_active() {
        let _ = jvm.dispatch_client_screen_mouse(mouse[0] as f64, mouse[1] as f64, button, true);
        return;
    }
    if button != 0 {
        return;
    }
    if let Ok(mut st) = STATE.lock() {
        if !st.active {
            return;
        }
        match st.kind {
            ScreenKind::Virtual => {}
            ScreenKind::Edit => {
                let layout = compute_edit_layout(st.last_size);
                if contains(layout.save_rect, mouse) {
                    submit_edit_and_close(&mut st);
                } else if contains(layout.cancel_rect, mouse) {
                    st.active = false;
                    st.wants_close = true;
                } else if contains(layout.random_rect, mouse) {
                    if !st.candidates.is_empty() {
                        st.candidate_idx = (st.candidate_idx + 1) % st.candidates.len();
                        let next = st.candidates[st.candidate_idx].clone();
                        st.cursor = next.chars().count();
                        st.text = next;
                        st.tick = 0;
                    }
                } else if contains(layout.input_rect, mouse) {
                    st.cursor = st.text.chars().count();
                    st.tick = 0;
                }
            }
            ScreenKind::Select => {
                let filtered: Vec<SelectEntry> = filtered_entries(&st.entries, &st.text)
                    .into_iter()
                    .cloned()
                    .collect();
                let total_pages = filtered.len().div_ceil(ITEMS_PER_PAGE).max(1);
                let cur_page = st.page.min(total_pages - 1);
                let start = cur_page * ITEMS_PER_PAGE;
                let end = (start + ITEMS_PER_PAGE).min(filtered.len());
                let slice = if start < filtered.len() {
                    &filtered[start..end]
                } else {
                    &[]
                };
                let has_subtitle = !st.subtitle.is_empty();
                let has_pages = total_pages > 1;
                let layout =
                    compute_select_layout(st.last_size, slice.len().max(1), has_subtitle, has_pages);

                for (i, entry) in slice.iter().enumerate() {
                    let y = layout.list_y + (i as f32) * (layout.row_h + layout.row_gap);
                    let rect = [layout.list_x, y, layout.list_w, layout.row_h];
                    if !entry.current && contains(rect, mouse) {
                        select_slot_and_close(&mut st, entry.slot);
                        return;
                    }
                }

                if has_pages {
                    if cur_page > 0 && contains(layout.prev_rect, mouse) {
                        st.page = cur_page - 1;
                        return;
                    }
                    if cur_page + 1 < total_pages && contains(layout.next_rect, mouse) {
                        st.page = cur_page + 1;
                        return;
                    }
                }

                if contains(layout.search_rect, mouse) {
                    st.cursor = st.text.chars().count();
                    st.tick = 0;
                }
            }
        }
    }
}
