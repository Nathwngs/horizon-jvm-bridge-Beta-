package net.fabricmc.fabric.api.client.screen.v1;

import java.lang.reflect.Field;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Renderable;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarratableEntry;
import net.minecraft.client.gui.screens.Screen;

/**
 * Universal Fabric Screens helper for Hollowed-Out MC 26.3.
 * Backed directly by Screen's renderables/children/narratables lists so mods calling
 * `Screens.getWidgets(screen).add(widget)` register widgets natively without Mixins.
 */
public final class Screens {
    private Screens() {}

    @SuppressWarnings("unchecked")
    public static List<AbstractWidget> getWidgets(Screen screen) {
        if (screen == null) return new ArrayList<>();
        List<Renderable> renderables = getListField(screen, "renderables");
        List<GuiEventListener> children = getListField(screen, "children");
        List<NarratableEntry> narratables = getListField(screen, "narratables");
        return new AbstractList<>() {
            private List<AbstractWidget> snapshot() {
                List<AbstractWidget> out = new ArrayList<>();
                if (renderables != null) {
                    for (Renderable r : renderables) {
                        if (r instanceof AbstractWidget w) out.add(w);
                    }
                }
                return out;
            }

            @Override
            public AbstractWidget get(int index) {
                return snapshot().get(index);
            }

            @Override
            public int size() {
                return snapshot().size();
            }

            @Override
            public void add(int index, AbstractWidget element) {
                if (element == null) return;
                if (renderables != null && !renderables.contains(element)) renderables.add(element);
                if (children != null && !children.contains(element)) children.add(element);
                if (narratables != null && !narratables.contains(element)) narratables.add(element);
            }

            @Override
            public AbstractWidget remove(int index) {
                AbstractWidget w = snapshot().get(index);
                if (renderables != null) renderables.remove(w);
                if (children != null) children.remove(w);
                if (narratables != null) narratables.remove(w);
                return w;
            }
        };
    }

    public static Font getFont(Screen screen) {
        if (screen != null) {
            try {
                Field f = Screen.class.getDeclaredField("font");
                f.setAccessible(true);
                Object v = f.get(screen);
                if (v instanceof Font font) return font;
            } catch (Throwable ignored) {}
        }
        Minecraft mc = Minecraft.getInstance();
        return mc != null ? mc.font : null;
    }

    public static Minecraft getMinecraft(Screen screen) {
        if (screen != null) {
            try {
                Field f = Screen.class.getDeclaredField("minecraft");
                f.setAccessible(true);
                Object v = f.get(screen);
                if (v instanceof Minecraft mc) return mc;
            } catch (Throwable ignored) {}
        }
        return Minecraft.getInstance();
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> getListField(Screen screen, String fieldName) {
        try {
            Field f = Screen.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            Object v = f.get(screen);
            if (v instanceof List<?> l) return (List<T>) l;
        } catch (Throwable ignored) {}
        return null;
    }
}
