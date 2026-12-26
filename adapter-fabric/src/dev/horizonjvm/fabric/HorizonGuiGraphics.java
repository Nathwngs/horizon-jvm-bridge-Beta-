package dev.horizonjvm.fabric;

import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.platform.cursor.CursorType;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.horizonjvm.core.MiniJson;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ActiveTextCollector;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.GuiPipeline;
import net.minecraft.client.gui.TextAlignment;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Renderable;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipComponent;
import net.minecraft.client.gui.screens.inventory.tooltip.ClientTooltipPositioner;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.inventory.tooltip.TooltipComponent;
import net.minecraft.world.item.ItemStack;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fStack;

/**
 * Zero-OpenGL Virtual GuiGraphicsExtractor for Minecraft 26.3.
 *
 * Real Fabric 26.3 Client Screens (Waystones, Balm, Create, JEI, Backpacks, etc.) render directly
 * into an instance of this class; every 2D draw call (fill, gradient, sprite, texture blit, text,
 * ActiveTextCollector, item icon, scissor clip, blur, tooltip) is captured into a compact JSON
 * DrawCommand buffer replayed natively by Horizon's Vulkan DrawContext.
 */
public final class HorizonGuiGraphics extends GuiGraphicsExtractor {
    private int virtualWidth;
    private int virtualHeight;
    private int virtualMouseX;
    private int virtualMouseY;
    private Matrix3x2fStack virtualPose;
    private Font fallbackFont;
    private List<Map<String, Object>> commands;
    private List<Map<String, Object>> deferredTooltips;
    private Deque<int[]> scissorRects;

    // Never invoked directly; use create() to avoid OpenGL/AtlasManager work in super().
    private HorizonGuiGraphics() {
        super(null, null, 0, 0);
    }

    public static HorizonGuiGraphics create(
        Minecraft mc, Font font, int width, int height, int mouseX, int mouseY
    ) {
        HorizonGuiGraphics g = Mc263RuntimeDelegate.allocateProxy(HorizonGuiGraphics.class);
        g.virtualWidth = Math.max(1, width);
        g.virtualHeight = Math.max(1, height);
        g.virtualMouseX = mouseX;
        g.virtualMouseY = mouseY;
        g.virtualPose = new Matrix3x2fStack(16);
        g.fallbackFont = font;
        g.commands = new ArrayList<>(64);
        g.deferredTooltips = new ArrayList<>(4);
        g.scissorRects = new ArrayDeque<>();
        setSuperField(g, "minecraft", mc);
        setSuperField(g, "pose", g.virtualPose);
        setSuperField(g, "mouseX", mouseX);
        setSuperField(g, "mouseY", mouseY);
        return g;
    }

    @Override
    public int mouseX() {
        return virtualMouseX;
    }

    @Override
    public int mouseY() {
        return virtualMouseY;
    }

    @Override
    public float partialTicks() {
        return 1.0f;
    }

    private static void setSuperField(Object target, String name, Object val) {
        try {
            Field f = GuiGraphicsExtractor.class.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, val);
        } catch (Throwable ignored) {}
    }

    public String toJson() {
        if (deferredTooltips != null && !deferredTooltips.isEmpty()) {
            commands.addAll(deferredTooltips);
            deferredTooltips.clear();
        }
        return MiniJson.stringify(commands);
    }

    private int tx(int x) {
        return Math.round(x * virtualPose.m00() + virtualPose.m20());
    }

    private int ty(int y) {
        return Math.round(y * virtualPose.m11() + virtualPose.m21());
    }

    private int tw(int w) {
        return Math.round(w * virtualPose.m00());
    }

    private int th(int h) {
        return Math.round(h * virtualPose.m11());
    }

    private static int ensureAlpha(int argb) {
        if ((argb & 0xFF000000) == 0 && (argb & 0x00FFFFFF) != 0) {
            return argb | 0xFF000000;
        }
        return argb;
    }

    @Override public void requestCursor(CursorType cursor) {}
    @Override public void applyCursor(Window window) {}
    @Override public int guiWidth() { return virtualWidth; }
    @Override public int guiHeight() { return virtualHeight; }
    @Override public Matrix3x2fStack pose() { return virtualPose; }
    @Override public void nextStratum() {}
    @Override public void setPreeditOverlay(Renderable overlay) {}

    @Override
    public void blurBeforeThisStratum() {
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("op", "blur");
        commands.add(cmd);
    }

    @Override
    public void enableScissor(int x0, int y0, int x1, int y1) {
        int rx0 = tx(Math.min(x0, x1));
        int ry0 = ty(Math.min(y0, y1));
        int rx1 = tx(Math.max(x0, x1));
        int ry1 = ty(Math.max(y0, y1));
        if (!scissorRects.isEmpty()) {
            int[] prev = scissorRects.peek();
            rx0 = Math.max(rx0, prev[0]);
            ry0 = Math.max(ry0, prev[1]);
            rx1 = Math.min(rx1, prev[2]);
            ry1 = Math.min(ry1, prev[3]);
        }
        scissorRects.push(new int[] { rx0, ry0, rx1, ry1 });
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("op", "clip_push");
        cmd.put("x", rx0);
        cmd.put("y", ry0);
        cmd.put("w", Math.max(0, rx1 - rx0));
        cmd.put("h", Math.max(0, ry1 - ry0));
        commands.add(cmd);
    }

    @Override
    public void disableScissor() {
        if (!scissorRects.isEmpty()) {
            scissorRects.pop();
            Map<String, Object> cmd = new LinkedHashMap<>();
            cmd.put("op", "clip_pop");
            commands.add(cmd);
        }
    }

    @Override
    public boolean containsPointInScissor(int x, int y) {
        if (scissorRects.isEmpty()) return true;
        int[] r = scissorRects.peek();
        return x >= r[0] && x < r[2] && y >= r[1] && y < r[3];
    }

    @Override
    public void horizontalLine(int x0, int x1, int y, int color) {
        int a = Math.min(x0, x1);
        int b = Math.max(x0, x1);
        fill(a, y, b + 1, y + 1, color);
    }

    @Override
    public void verticalLine(int x, int y0, int y1, int color) {
        int a = Math.min(y0, y1);
        int b = Math.max(y0, y1);
        fill(x, a + 1, x + 1, b, color);
    }

    @Override
    public void fill(int x0, int y0, int x1, int y1, int color) {
        int a0 = tx(Math.min(x0, x1));
        int b0 = ty(Math.min(y0, y1));
        int a1 = tx(Math.max(x0, x1));
        int b1 = ty(Math.max(y0, y1));
        if (a1 <= a0 || b1 <= b0) return;
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("op", "fill");
        cmd.put("x0", a0);
        cmd.put("y0", b0);
        cmd.put("x1", a1);
        cmd.put("y1", b1);
        cmd.put("c", Integer.toUnsignedLong(color));
        commands.add(cmd);
    }

    @Override
    public void fill(GuiPipeline pipeline, int x0, int y0, int x1, int y1, int color) {
        fill(x0, y0, x1, y1, color);
    }

    @Override
    public void fill(GuiPipeline pipeline, TextureSetup tex, int x0, int y0, int x1, int y1) {
        fill(x0, y0, x1, y1, 0x80000000);
    }

    @Override
    public void fillGradient(int x0, int y0, int x1, int y1, int topColor, int bottomColor) {
        int a0 = tx(Math.min(x0, x1));
        int b0 = ty(Math.min(y0, y1));
        int a1 = tx(Math.max(x0, x1));
        int b1 = ty(Math.max(y0, y1));
        if (a1 <= a0 || b1 <= b0) return;
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("op", "grad");
        cmd.put("x0", a0);
        cmd.put("y0", b0);
        cmd.put("x1", a1);
        cmd.put("y1", b1);
        cmd.put("top", Integer.toUnsignedLong(topColor));
        cmd.put("bot", Integer.toUnsignedLong(bottomColor));
        commands.add(cmd);
    }

    @Override
    public void outline(int x, int y, int width, int height, int color) {
        fill(x, y, x + width, y + 1, color);
        fill(x, y + height - 1, x + width, y + height, color);
        fill(x, y + 1, x + 1, y + height - 1, color);
        fill(x + width - 1, y + 1, x + width, y + height - 1, color);
    }

    @Override
    public void textHighlight(int x0, int y0, int x1, int y1, boolean invert) {
        fill(x0, y0, x1, y1, 0x803060FF);
    }

    // ---- Text drawing ----

    private void emitText(String str, int x, int y, int color, boolean shadow) {
        if (str == null || str.isEmpty()) return;
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("op", "text");
        cmd.put("s", str);
        cmd.put("x", tx(x));
        cmd.put("y", ty(y));
        cmd.put("c", Integer.toUnsignedLong(ensureAlpha(color)));
        cmd.put("sh", shadow);
        commands.add(cmd);
    }

    private static final class StyledTextExtract {
        final String text;
        final Integer overrideColor;
        StyledTextExtract(String text, Integer overrideColor) {
            this.text = text;
            this.overrideColor = overrideColor;
        }
    }

    private static StyledTextExtract extractSequence(FormattedCharSequence seq) {
        if (seq == null) return new StyledTextExtract("", null);
        StringBuilder sb = new StringBuilder();
        final Integer[] firstColor = { null };
        seq.accept((idx, style, cp) -> {
            if (firstColor[0] == null && style != null && style.getColor() != null) {
                firstColor[0] = style.getColor().getValue();
            }
            sb.appendCodePoint(cp);
            return true;
        });
        return new StyledTextExtract(sb.toString(), firstColor[0]);
    }

    private static int applyComponentColor(Component comp, int fallbackArgb) {
        if (comp == null) return fallbackArgb;
        TextColor tc = comp.getStyle().getColor();
        if (tc != null) {
            int alpha = (fallbackArgb & 0xFF000000);
            if (alpha == 0) alpha = 0xFF000000;
            return alpha | (tc.getValue() & 0x00FFFFFF);
        }
        return fallbackArgb;
    }

    @Override
    public void text(Font font, String text, int x, int y, int color) {
        emitText(text, x, y, color, true);
    }

    @Override
    public void text(Font font, String text, int x, int y, int color, boolean shadow) {
        emitText(text, x, y, color, shadow);
    }

    @Override
    public void text(Font font, FormattedCharSequence text, int x, int y, int color) {
        text(font, text, x, y, color, true);
    }

    @Override
    public void text(Font font, FormattedCharSequence text, int x, int y, int color, boolean shadow) {
        StyledTextExtract ex = extractSequence(text);
        int finalColor = color;
        if (ex.overrideColor != null) {
            int alpha = (color & 0xFF000000) == 0 ? 0xFF000000 : (color & 0xFF000000);
            finalColor = alpha | (ex.overrideColor & 0x00FFFFFF);
        }
        emitText(ex.text, x, y, finalColor, shadow);
    }

    @Override
    public void text(Font font, Component text, int x, int y, int color) {
        text(font, text, x, y, color, true);
    }

    @Override
    public void text(Font font, Component text, int x, int y, int color, boolean shadow) {
        if (text == null) return;
        int c = applyComponentColor(text, color);
        emitText(text.getString(), x, y, c, shadow);
    }

    @Override
    public void centeredText(Font font, String text, int centerX, int y, int color) {
        Font f = font != null ? font : fallbackFont;
        int w = f != null ? f.width(text) : (text.length() * 6);
        emitText(text, centerX - w / 2, y, color, true);
    }

    @Override
    public void centeredText(Font font, Component text, int centerX, int y, int color) {
        if (text == null) return;
        Font f = font != null ? font : fallbackFont;
        int w = f != null ? f.width(text) : (text.getString().length() * 6);
        emitText(text.getString(), centerX - w / 2, y, applyComponentColor(text, color), true);
    }

    @Override
    public void centeredText(Font font, FormattedCharSequence text, int centerX, int y, int color) {
        Font f = font != null ? font : fallbackFont;
        int w = f != null ? f.width(text) : 0;
        text(f, text, centerX - w / 2, y, color, true);
    }

    @Override
    public int textWithWordWrap(Font font, FormattedText text, int x, int y, int maxWidth, int color) {
        return textWithWordWrap(font, text, x, y, maxWidth, color, true);
    }

    @Override
    public int textWithWordWrap(Font font, FormattedText text, int x, int y, int maxWidth, int color, boolean shadow) {
        Font f = font != null ? font : fallbackFont;
        if (text == null) return 0;
        int cy = y;
        if (f != null) {
            for (FormattedCharSequence line : f.split(text, Math.max(8, maxWidth))) {
                text(f, line, x, cy, color, shadow);
                cy += f.lineHeight;
            }
        } else {
            emitText(text.getString(Integer.MAX_VALUE), x, cy, color, shadow);
            cy += 9;
        }
        return cy - y;
    }

    @Override
    public void textWithBackdrop(Font font, Component text, int x, int y, int width, int color) {
        fill(x - 2, y - 2, x + width + 2, y + 11, 0x90000000);
        text(font, text, x, y, color, true);
    }

    // ---- ActiveTextCollector (used heavily by MC 26.3 Button, AbstractWidget, StringWidget!) ----

    @Override
    public ActiveTextCollector textRenderer() {
        return createTextCollector(null);
    }

    @Override
    public ActiveTextCollector textRenderer(HoveredTextEffects effects) {
        return createTextCollector(null);
    }

    @Override
    public ActiveTextCollector textRenderer(HoveredTextEffects effects, Consumer<Style> styleConsumer) {
        return createTextCollector(null);
    }

    @Override
    public ActiveTextCollector textRendererForWidget(AbstractWidget widget, HoveredTextEffects effects) {
        return createTextCollector(widget);
    }

    private ActiveTextCollector createTextCollector(AbstractWidget widget) {
        final HorizonGuiGraphics self = this;
        final Font f = fallbackFont;
        return new ActiveTextCollector() {
            private Parameters params = new Parameters(new Matrix3x2f(self.virtualPose), 1.0f, null);

            @Override
            public Parameters defaultParameters() {
                return params;
            }

            @Override
            public void defaultParameters(Parameters p) {
                if (p != null) params = p;
            }

            private int computeColor(Parameters p, Integer overrideRgb) {
                float op = p != null ? p.opacity() : 1.0f;
                int a = Math.clamp(Math.round(op * 255.0f), 0, 255);
                if (a == 0) a = 255;
                int baseRgb = 0xFFFFFF;
                if (overrideRgb != null) {
                    baseRgb = overrideRgb & 0x00FFFFFF;
                } else if (widget != null && !widget.active) {
                    baseRgb = 0xA0A0A0;
                }
                return (a << 24) | baseRgb;
            }

            @Override
            public void accept(TextAlignment align, int x, int y, Parameters p, FormattedCharSequence seq) {
                StyledTextExtract ex = extractSequence(seq);
                if (ex.text.isEmpty()) return;
                int w = f != null ? f.width(ex.text) : (ex.text.length() * 6);
                int drawX = switch (align) {
                    case LEFT -> x;
                    case CENTER -> x - w / 2;
                    case RIGHT -> x - w;
                };
                int col = computeColor(p, ex.overrideColor);
                self.emitText(ex.text, drawX, y, col, true);
            }

            @Override
            public void acceptScrolling(Component comp, int centerX, int left, int right, int top, int bottom, Parameters p) {
                if (comp == null) return;
                String s = comp.getString();
                if (s == null || s.isEmpty()) return;
                int w = f != null ? f.width(s) : (s.length() * 6);
                int avail = Math.max(1, right - left);
                int drawX = (w <= avail) ? (centerX - w / 2) : left;
                int drawY = top + Math.max(0, (bottom - top - 9) / 2);
                TextColor tc = comp.getStyle().getColor();
                int col = computeColor(p, tc != null ? tc.getValue() : null);
                self.emitText(s, drawX, drawY, col, true);
            }
        };
    }

    // ---- Sprite & Texture Blits ----

    private void emitSprite(Identifier sprite, int x, int y, int w, int h, int color, int[] region) {
        if (sprite == null || w <= 0 || h <= 0) return;
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("op", "sprite");
        cmd.put("id", sprite.toString());
        cmd.put("x", tx(x));
        cmd.put("y", ty(y));
        cmd.put("w", tw(w));
        cmd.put("h", th(h));
        cmd.put("c", Integer.toUnsignedLong(color));
        if (region != null) {
            cmd.put("reg", List.of(region[0], region[1], region[2], region[3]));
        }
        commands.add(cmd);
    }

    private void emitTexture(
        Identifier tex, int x, int y, float u, float v, int w, int h, int srcW, int srcH, int texW, int texH, int color
    ) {
        if (tex == null || w <= 0 || h <= 0 || texW <= 0 || texH <= 0) return;
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("op", "tex");
        cmd.put("id", tex.toString());
        cmd.put("x", tx(x));
        cmd.put("y", ty(y));
        cmd.put("w", tw(w));
        cmd.put("h", th(h));
        cmd.put("u", u);
        cmd.put("v", v);
        cmd.put("sw", srcW);
        cmd.put("sh", srcH);
        cmd.put("tw", texW);
        cmd.put("th", texH);
        cmd.put("c", Integer.toUnsignedLong(color));
        commands.add(cmd);
    }

    @Override
    public void blitSprite(GuiPipeline pipeline, Identifier sprite, int x, int y, int w, int h) {
        emitSprite(sprite, x, y, w, h, 0xFFFFFFFF, null);
    }

    @Override
    public void blitSprite(GuiPipeline pipeline, Identifier sprite, int x, int y, int w, int h, float alpha) {
        int a = Math.clamp(Math.round(alpha * 255.0f), 0, 255);
        emitSprite(sprite, x, y, w, h, (a << 24) | 0x00FFFFFF, null);
    }

    @Override
    public void blitSprite(GuiPipeline pipeline, Identifier sprite, int x, int y, int w, int h, int color) {
        emitSprite(sprite, x, y, w, h, color, null);
    }

    @Override
    public void blitSprite(GuiPipeline pipeline, Identifier sprite, int spriteW, int spriteH, int u, int v, int x, int y, int w, int h) {
        emitSprite(sprite, x, y, w, h, 0xFFFFFFFF, new int[] { spriteW, spriteH, u, v });
    }

    @Override
    public void blitSprite(GuiPipeline pipeline, Identifier sprite, int spriteW, int spriteH, int u, int v, int x, int y, int w, int h, int color) {
        emitSprite(sprite, x, y, w, h, color, new int[] { spriteW, spriteH, u, v });
    }

    @Override
    public void blitSprite(GuiPipeline pipeline, TextureAtlasSprite sprite, int x, int y, int w, int h) {
        if (sprite != null && sprite.contents() != null) {
            emitSprite(sprite.contents().name(), x, y, w, h, 0xFFFFFFFF, null);
        }
    }

    @Override
    public void blitSprite(GuiPipeline pipeline, TextureAtlasSprite sprite, int x, int y, int w, int h, int color) {
        if (sprite != null && sprite.contents() != null) {
            emitSprite(sprite.contents().name(), x, y, w, h, color, null);
        }
    }

    @Override
    public void blit(GuiPipeline pipeline, Identifier tex, int x, int y, float u, float v, int w, int h, int texW, int texH) {
        emitTexture(tex, x, y, u, v, w, h, w, h, texW, texH, 0xFFFFFFFF);
    }

    @Override
    public void blit(GuiPipeline pipeline, Identifier tex, int x, int y, float u, float v, int w, int h, int texW, int texH, int color) {
        emitTexture(tex, x, y, u, v, w, h, w, h, texW, texH, color);
    }

    @Override
    public void blit(GuiPipeline pipeline, Identifier tex, int x, int y, float u, float v, int w, int h, int srcW, int srcH, int texW, int texH) {
        emitTexture(tex, x, y, u, v, w, h, srcW, srcH, texW, texH, 0xFFFFFFFF);
    }

    @Override
    public void blit(GuiPipeline pipeline, Identifier tex, int x, int y, float u, float v, int w, int h, int srcW, int srcH, int texW, int texH, int color) {
        emitTexture(tex, x, y, u, v, w, h, srcW, srcH, texW, texH, color);
    }

    @Override
    public void blit(Identifier tex, int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1) {
        int w = Math.abs(x1 - x0);
        int h = Math.abs(y1 - y0);
        emitTexture(tex, Math.min(x0, x1), Math.min(y0, y1), u0 * 256f, v0 * 256f, w, h, Math.max(1, Math.round((u1 - u0) * 256f)), Math.max(1, Math.round((v1 - v0) * 256f)), 256, 256, 0xFFFFFFFF);
    }

    @Override
    public void blit(GpuTextureView view, GpuSampler sampler, int x0, int y0, int x1, int y1, float u0, float u1, float v0, float v1) {}

    // ---- Item Icons ----

    private void emitItem(ItemStack stack, int x, int y) {
        if (stack == null || stack.isEmpty()) return;
        Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        if (id == null) return;
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("op", "item");
        cmd.put("id", id.toString());
        cmd.put("x", tx(x));
        cmd.put("y", ty(y));
        cmd.put("cnt", 0);
        commands.add(cmd);
    }

    @Override public void item(ItemStack stack, int x, int y) { emitItem(stack, x, y); }
    @Override public void item(ItemStack stack, int x, int y, int seed) { emitItem(stack, x, y); }
    @Override public void item(LivingEntity entity, ItemStack stack, int x, int y, int seed) { emitItem(stack, x, y); }
    @Override public void fakeItem(ItemStack stack, int x, int y) { emitItem(stack, x, y); }
    @Override public void fakeItem(ItemStack stack, int x, int y, int seed) { emitItem(stack, x, y); }

    @Override
    public void itemDecorations(Font font, ItemStack stack, int x, int y) {
        itemDecorations(font, stack, x, y, null);
    }

    @Override
    public void itemDecorations(Font font, ItemStack stack, int x, int y, String customText) {
        if (stack == null || stack.isEmpty()) return;
        String label = customText != null ? customText : (stack.getCount() > 1 ? String.valueOf(stack.getCount()) : null);
        if (label != null) {
            emitText(label, x + 17 - label.length() * 6, y + 9, 0xFFFFFFFF, true);
        }
    }

    // ---- Tooltips (deferred to end of frame so they always render on top!) ----

    private void queueTooltipLines(List<String> lines, int x, int y) {
        if (lines == null || lines.isEmpty()) return;
        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("op", "tooltip");
        cmd.put("lines", lines);
        cmd.put("x", x);
        cmd.put("y", y);
        deferredTooltips.add(cmd);
    }

    @Override
    public void setTooltipForNextFrame(Component text, int x, int y) {
        if (text != null) queueTooltipLines(List.of(text.getString()), x, y);
    }

    @Override
    public void setTooltipForNextFrame(List<FormattedCharSequence> lines, int x, int y) {
        if (lines == null || lines.isEmpty()) return;
        List<String> out = new ArrayList<>(lines.size());
        for (FormattedCharSequence s : lines) out.add(extractSequence(s).text);
        queueTooltipLines(out, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, ItemStack stack, int x, int y) {
        if (stack == null || stack.isEmpty()) return;
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            net.minecraft.core.RegistryAccess regAccess = (mc != null && mc.level != null) ? mc.level.registryAccess() : null;
            net.minecraft.world.item.Item.TooltipContext ctx = regAccess != null
                ? net.minecraft.world.item.Item.TooltipContext.of(regAccess)
                : net.minecraft.world.item.Item.TooltipContext.EMPTY;
            List<Component> comps = stack.getTooltipLines(ctx, mc != null ? mc.player : null, net.minecraft.world.item.TooltipFlag.NORMAL);
            if (comps != null && !comps.isEmpty()) {
                List<String> out = new ArrayList<>(comps.size());
                for (Component c : comps) {
                    if (c != null && !c.getString().isEmpty()) {
                        out.add(c.getString());
                    }
                }
                if (!out.isEmpty()) {
                    queueTooltipLines(out, x, y);
                    return;
                }
            }
        } catch (Throwable ignored) {}
        queueTooltipLines(List.of(stack.getHoverName().getString()), x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<Component> lines, Optional<TooltipComponent> img, int x, int y) {
        setComponentTooltipForNextFrame(font, lines, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<Component> lines, Optional<TooltipComponent> img, int x, int y, Identifier style) {
        setComponentTooltipForNextFrame(font, lines, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, Component text, int x, int y) {
        setTooltipForNextFrame(text, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, Component text, int x, int y, Identifier style) {
        setTooltipForNextFrame(text, x, y);
    }

    @Override
    public void setComponentTooltipForNextFrame(Font font, List<Component> lines, int x, int y) {
        if (lines == null || lines.isEmpty()) return;
        List<String> out = new ArrayList<>(lines.size());
        for (Component c : lines) if (c != null) out.add(c.getString());
        queueTooltipLines(out, x, y);
    }

    @Override
    public void setComponentTooltipForNextFrame(Font font, List<Component> lines, int x, int y, Identifier style) {
        setComponentTooltipForNextFrame(font, lines, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<? extends FormattedCharSequence> lines, int x, int y) {
        if (lines == null || lines.isEmpty()) return;
        List<String> out = new ArrayList<>(lines.size());
        for (FormattedCharSequence s : lines) out.add(extractSequence(s).text);
        queueTooltipLines(out, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<? extends FormattedCharSequence> lines, int x, int y, Identifier style) {
        setTooltipForNextFrame(font, lines, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<FormattedCharSequence> lines, ClientTooltipPositioner pos, int x, int y, boolean focused) {
        setTooltipForNextFrame(lines, x, y);
    }

    @Override
    public void setTooltipForNextFrame(Font font, List<FormattedCharSequence> lines, Optional<TooltipComponent> img, ClientTooltipPositioner pos, int x, int y, boolean focused, Identifier style) {
        setTooltipForNextFrame(lines, x, y);
    }

    @Override
    public void tooltip(Font font, List<ClientTooltipComponent> components, int x, int y, ClientTooltipPositioner pos, Identifier style, int zOffset) {}

    @Override
    public void extractDeferredElements() {}
}
