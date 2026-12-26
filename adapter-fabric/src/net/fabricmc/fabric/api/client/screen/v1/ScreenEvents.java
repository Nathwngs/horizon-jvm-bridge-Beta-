package net.fabricmc.fabric.api.client.screen.v1;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.EventFactory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;

/**
 * Universal Fabric Screen API v1 shim for Hollowed-Out MC 26.3.
 * Stores per-screen events in WeakHashMaps (no Screen Mixin required!) so any Fabric mod
 * injecting buttons or overlays onto vanilla or mod Screens works seamlessly.
 */
public final class ScreenEvents {
    public static final Event<BeforeInit> BEFORE_INIT = EventFactory.createArrayBacked(
        BeforeInit.class,
        listeners -> (client, screen, scaledWidth, scaledHeight) -> {
            for (BeforeInit l : listeners) {
                l.beforeInit(client, screen, scaledWidth, scaledHeight);
            }
        }
    );

    public static final Event<AfterInit> AFTER_INIT = EventFactory.createArrayBacked(
        AfterInit.class,
        listeners -> (client, screen, scaledWidth, scaledHeight) -> {
            for (AfterInit l : listeners) {
                l.afterInit(client, screen, scaledWidth, scaledHeight);
            }
        }
    );

    private static final Map<Screen, Event<Remove>> REMOVE_EVENTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<BeforeExtract>> BEFORE_EXTRACT_EVENTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterBackground>> AFTER_BG_EVENTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterForeground>> AFTER_FG_EVENTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterExtract>> AFTER_EXTRACT_EVENTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<BeforeTick>> BEFORE_TICK_EVENTS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Screen, Event<AfterTick>> AFTER_TICK_EVENTS = Collections.synchronizedMap(new WeakHashMap<>());

    private ScreenEvents() {}

    public static Event<Remove> remove(Screen screen) {
        return REMOVE_EVENTS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(
            Remove.class,
            listeners -> scr -> {
                for (Remove l : listeners) l.onRemove(scr);
            }
        ));
    }

    public static Event<BeforeExtract> beforeExtract(Screen screen) {
        return BEFORE_EXTRACT_EVENTS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(
            BeforeExtract.class,
            listeners -> (scr, g, mx, my, pt) -> {
                for (BeforeExtract l : listeners) l.beforeExtract(scr, g, mx, my, pt);
            }
        ));
    }

    public static Event<AfterBackground> afterBackground(Screen screen) {
        return AFTER_BG_EVENTS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(
            AfterBackground.class,
            listeners -> (scr, g, mx, my, pt) -> {
                for (AfterBackground l : listeners) l.afterBackground(scr, g, mx, my, pt);
            }
        ));
    }

    public static Event<AfterForeground> afterForeground(Screen screen) {
        return AFTER_FG_EVENTS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(
            AfterForeground.class,
            listeners -> (scr, g, mx, my, pt) -> {
                for (AfterForeground l : listeners) l.afterForeground(scr, g, mx, my, pt);
            }
        ));
    }

    public static Event<AfterExtract> afterExtract(Screen screen) {
        return AFTER_EXTRACT_EVENTS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(
            AfterExtract.class,
            listeners -> (scr, g, mx, my, pt) -> {
                for (AfterExtract l : listeners) l.afterExtract(scr, g, mx, my, pt);
            }
        ));
    }

    public static Event<BeforeTick> beforeTick(Screen screen) {
        return BEFORE_TICK_EVENTS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(
            BeforeTick.class,
            listeners -> scr -> {
                for (BeforeTick l : listeners) l.beforeTick(scr);
            }
        ));
    }

    public static Event<AfterTick> afterTick(Screen screen) {
        return AFTER_TICK_EVENTS.computeIfAbsent(screen, s -> EventFactory.createArrayBacked(
            AfterTick.class,
            listeners -> scr -> {
                for (AfterTick l : listeners) l.afterTick(scr);
            }
        ));
    }

    @FunctionalInterface
    public interface BeforeInit {
        void beforeInit(Minecraft client, Screen screen, int scaledWidth, int scaledHeight);
    }

    @FunctionalInterface
    public interface AfterInit {
        void afterInit(Minecraft client, Screen screen, int scaledWidth, int scaledHeight);
    }

    @FunctionalInterface
    public interface Remove {
        void onRemove(Screen screen);
    }

    @FunctionalInterface
    public interface BeforeExtract {
        void beforeExtract(Screen screen, GuiGraphicsExtractor drawContext, int mouseX, int mouseY, float tickDelta);
    }

    @FunctionalInterface
    public interface AfterBackground {
        void afterBackground(Screen screen, GuiGraphicsExtractor drawContext, int mouseX, int mouseY, float tickDelta);
    }

    @FunctionalInterface
    public interface AfterForeground {
        void afterForeground(Screen screen, GuiGraphicsExtractor drawContext, int mouseX, int mouseY, float tickDelta);
    }

    @FunctionalInterface
    public interface AfterExtract {
        void afterExtract(Screen screen, GuiGraphicsExtractor drawContext, int mouseX, int mouseY, float tickDelta);
    }

    @FunctionalInterface
    public interface BeforeTick {
        void beforeTick(Screen screen);
    }

    @FunctionalInterface
    public interface AfterTick {
        void afterTick(Screen screen);
    }
}
