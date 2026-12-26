package net.fabricmc.fabric.api.client.screen.v1;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;

public final class ScreenKeyboardEvents {
    private static final Map<Screen, Event<AllowKeyPress>> ALLOW_KEY_PRESS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<BeforeKeyPress>> BEFORE_KEY_PRESS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterKeyPress>> AFTER_KEY_PRESS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AllowKeyRelease>> ALLOW_KEY_RELEASE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<BeforeKeyRelease>> BEFORE_KEY_RELEASE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterKeyRelease>> AFTER_KEY_RELEASE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AllowCharType>> ALLOW_CHAR_TYPE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<BeforeCharType>> BEFORE_CHAR_TYPE = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterCharType>> AFTER_CHAR_TYPE = Collections.synchronizedMap(new WeakHashMap<>());

    private ScreenKeyboardEvents() {}

    public static Event<AllowKeyPress> allowKeyPress(Screen screen) {
        return ALLOW_KEY_PRESS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AllowKeyPress.class, ls -> (scr, ev) -> {
            for (AllowKeyPress l : ls) if (!l.allowKeyPress(scr, ev)) return false;
            return true;
        }));
    }

    public static Event<BeforeKeyPress> beforeKeyPress(Screen screen) {
        return BEFORE_KEY_PRESS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(BeforeKeyPress.class, ls -> (scr, ev) -> {
            for (BeforeKeyPress l : ls) l.beforeKeyPress(scr, ev);
        }));
    }

    public static Event<AfterKeyPress> afterKeyPress(Screen screen) {
        return AFTER_KEY_PRESS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AfterKeyPress.class, ls -> (scr, ev) -> {
            for (AfterKeyPress l : ls) l.afterKeyPress(scr, ev);
        }));
    }

    public static Event<AllowKeyRelease> allowKeyRelease(Screen screen) {
        return ALLOW_KEY_RELEASE.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AllowKeyRelease.class, ls -> (scr, ev) -> {
            for (AllowKeyRelease l : ls) if (!l.allowKeyRelease(scr, ev)) return false;
            return true;
        }));
    }

    public static Event<BeforeKeyRelease> beforeKeyRelease(Screen screen) {
        return BEFORE_KEY_RELEASE.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(BeforeKeyRelease.class, ls -> (scr, ev) -> {
            for (BeforeKeyRelease l : ls) l.beforeKeyRelease(scr, ev);
        }));
    }

    public static Event<AfterKeyRelease> afterKeyRelease(Screen screen) {
        return AFTER_KEY_RELEASE.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AfterKeyRelease.class, ls -> (scr, ev) -> {
            for (AfterKeyRelease l : ls) l.afterKeyRelease(scr, ev);
        }));
    }

    public static Event<AllowCharType> allowCharType(Screen screen) {
        return ALLOW_CHAR_TYPE.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AllowCharType.class, ls -> (scr, ev) -> {
            for (AllowCharType l : ls) if (!l.allowCharType(scr, ev)) return false;
            return true;
        }));
    }

    public static Event<BeforeCharType> beforeCharType(Screen screen) {
        return BEFORE_CHAR_TYPE.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(BeforeCharType.class, ls -> (scr, ev) -> {
            for (BeforeCharType l : ls) l.beforeCharType(scr, ev);
        }));
    }

    public static Event<AfterCharType> afterCharType(Screen screen) {
        return AFTER_CHAR_TYPE.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(AfterCharType.class, ls -> (scr, ev) -> {
            for (AfterCharType l : ls) l.afterCharType(scr, ev);
        }));
    }

    @FunctionalInterface public interface AllowKeyPress { boolean allowKeyPress(Screen screen, KeyEvent event); }
    @FunctionalInterface public interface BeforeKeyPress { void beforeKeyPress(Screen screen, KeyEvent event); }
    @FunctionalInterface public interface AfterKeyPress { void afterKeyPress(Screen screen, KeyEvent event); }
    @FunctionalInterface public interface AllowKeyRelease { boolean allowKeyRelease(Screen screen, KeyEvent event); }
    @FunctionalInterface public interface BeforeKeyRelease { void beforeKeyRelease(Screen screen, KeyEvent event); }
    @FunctionalInterface public interface AfterKeyRelease { void afterKeyRelease(Screen screen, KeyEvent event); }
    @FunctionalInterface public interface AllowCharType { boolean allowCharType(Screen screen, CharacterEvent event); }
    @FunctionalInterface public interface BeforeCharType { void beforeCharType(Screen screen, CharacterEvent event); }
    @FunctionalInterface public interface AfterCharType { void afterCharType(Screen screen, CharacterEvent event); }
}
