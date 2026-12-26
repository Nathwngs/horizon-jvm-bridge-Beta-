package net.fabricmc.fabric.api.client.screen.v1;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;

public final class ScreenMouseEvents {
    private static final Map<Screen, Event<AllowMouseClick>> ALLOW_CLICK = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<BeforeMouseClick>> BEFORE_CLICK = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterMouseClick>> AFTER_CLICK = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AllowMouseRelease>> ALLOW_RELEASE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<BeforeMouseRelease>> BEFORE_RELEASE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterMouseRelease>> AFTER_RELEASE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AllowMouseDrag>> ALLOW_DRAG = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<BeforeMouseDrag>> BEFORE_DRAG = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterMouseDrag>> AFTER_DRAG = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AllowMouseScroll>> ALLOW_SCROLL = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<BeforeMouseScroll>> BEFORE_SCROLL = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterMouseScroll>> AFTER_SCROLL = Collections.synchronizedMap(new WeakHashMap<>());

    private ScreenMouseEvents() {}

    public static Event<AllowMouseClick> allowMouseClick(Screen screen) {
        return ALLOW_CLICK.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AllowMouseClick.class, ls -> (scr, ev) -> {
            for (AllowMouseClick l : ls) if (!l.allowMouseClick(scr, ev)) return false;
            return true;
        }));
    }

    public static Event<BeforeMouseClick> beforeMouseClick(Screen screen) {
        return BEFORE_CLICK.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(BeforeMouseClick.class, ls -> (scr, ev) -> {
            for (BeforeMouseClick l : ls) l.beforeMouseClick(scr, ev);
        }));
    }

    public static Event<AfterMouseClick> afterMouseClick(Screen screen) {
        return AFTER_CLICK.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AfterMouseClick.class, ls -> (scr, ev, c) -> {
            boolean res = c;
            for (AfterMouseClick l : ls) res = l.afterMouseClick(scr, ev, res);
            return res;
        }));
    }

    public static Event<AllowMouseRelease> allowMouseRelease(Screen screen) {
        return ALLOW_RELEASE.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AllowMouseRelease.class, ls -> (scr, ev) -> {
            for (AllowMouseRelease l : ls) if (!l.allowMouseRelease(scr, ev)) return false;
            return true;
        }));
    }

    public static Event<BeforeMouseRelease> beforeMouseRelease(Screen screen) {
        return BEFORE_RELEASE.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(BeforeMouseRelease.class, ls -> (scr, ev) -> {
            for (BeforeMouseRelease l : ls) l.beforeMouseRelease(scr, ev);
        }));
    }

    public static Event<AfterMouseRelease> afterMouseRelease(Screen screen) {
        return AFTER_RELEASE.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AfterMouseRelease.class, ls -> (scr, ev, c) -> {
            boolean res = c;
            for (AfterMouseRelease l : ls) res = l.afterMouseRelease(scr, ev, res);
            return res;
        }));
    }

    public static Event<AllowMouseDrag> allowMouseDrag(Screen screen) {
        return ALLOW_DRAG.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AllowMouseDrag.class, ls -> (scr, ev, dx, dy) -> {
            for (AllowMouseDrag l : ls) if (!l.allowMouseDrag(scr, ev, dx, dy)) return false;
            return true;
        }));
    }

    public static Event<BeforeMouseDrag> beforeMouseDrag(Screen screen) {
        return BEFORE_DRAG.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(BeforeMouseDrag.class, ls -> (scr, ev, dx, dy) -> {
            for (BeforeMouseDrag l : ls) l.beforeMouseDrag(scr, ev, dx, dy);
        }));
    }

    public static Event<AfterMouseDrag> afterMouseDrag(Screen screen) {
        return AFTER_DRAG.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AfterMouseDrag.class, ls -> (scr, ev, dx, dy, c) -> {
            boolean res = c;
            for (AfterMouseDrag l : ls) res = l.afterMouseDrag(scr, ev, dx, dy, res);
            return res;
        }));
    }

    public static Event<AllowMouseScroll> allowMouseScroll(Screen screen) {
        return ALLOW_SCROLL.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AllowMouseScroll.class, ls -> (scr, mx, my, hx, vy) -> {
            for (AllowMouseScroll l : ls) if (!l.allowMouseScroll(scr, mx, my, hx, vy)) return false;
            return true;
        }));
    }

    public static Event<BeforeMouseScroll> beforeMouseScroll(Screen screen) {
        return BEFORE_SCROLL.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(BeforeMouseScroll.class, ls -> (scr, mx, my, hx, vy) -> {
            for (BeforeMouseScroll l : ls) l.beforeMouseScroll(scr, mx, my, hx, vy);
        }));
    }

    public static Event<AfterMouseScroll> afterMouseScroll(Screen screen) {
        return AFTER_SCROLL.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AfterMouseScroll.class, ls -> (scr, mx, my, hx, vy, c) -> {
            boolean res = c;
            for (AfterMouseScroll l : ls) res = l.afterMouseScroll(scr, mx, my, hx, vy, res);
            return res;
        }));
    }

    @FunctionalInterface public interface AllowMouseClick { boolean allowMouseClick(Screen screen, MouseButtonEvent event); }
    @FunctionalInterface public interface BeforeMouseClick { void beforeMouseClick(Screen screen, MouseButtonEvent event); }
    @FunctionalInterface public interface AfterMouseClick { boolean afterMouseClick(Screen screen, MouseButtonEvent event, boolean consumed); }
    @FunctionalInterface public interface AllowMouseRelease { boolean allowMouseRelease(Screen screen, MouseButtonEvent event); }
    @FunctionalInterface public interface BeforeMouseRelease { void beforeMouseRelease(Screen screen, MouseButtonEvent event); }
    @FunctionalInterface public interface AfterMouseRelease { boolean afterMouseRelease(Screen screen, MouseButtonEvent event, boolean consumed); }
    @FunctionalInterface public interface AllowMouseDrag { boolean allowMouseDrag(Screen screen, MouseButtonEvent event, double dx, double dy); }
    @FunctionalInterface public interface BeforeMouseDrag { void beforeMouseDrag(Screen screen, MouseButtonEvent event, double dx, double dy); }
    @FunctionalInterface public interface AfterMouseDrag { boolean afterMouseDrag(Screen screen, MouseButtonEvent event, double dx, double dy, boolean consumed); }
    @FunctionalInterface public interface AllowMouseScroll { boolean allowMouseScroll(Screen screen, double mouseX, double mouseY, double horizontalAmount, double verticalAmount); }
    @FunctionalInterface public interface BeforeMouseScroll { void beforeMouseScroll(Screen screen, double mouseX, double mouseY, double horizontalAmount, double verticalAmount); }
    @FunctionalInterface public interface AfterMouseScroll { boolean afterMouseScroll(Screen screen, double mouseX, double mouseY, double horizontalAmount, double verticalAmount, boolean consumed); }
}
