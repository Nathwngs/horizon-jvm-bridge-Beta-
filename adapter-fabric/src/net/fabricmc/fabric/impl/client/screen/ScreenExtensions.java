package net.fabricmc.fabric.impl.client.screen;

import java.util.List;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.fabricmc.fabric.api.event.Event;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.Screen;

/**
 * Mixin-free ScreenExtensions shim so any Fabric API v1 class calling
 * `ScreenExtensions.getExtensions(screen)` works seamlessly without a Screen Mixin.
 */
public interface ScreenExtensions {
    static ScreenExtensions getExtensions(Screen screen) {
        if (screen instanceof ScreenExtensions ext) {
            return ext;
        }
        return new ScreenExtensions() {
            @Override public List<AbstractWidget> fabric_getButtons() { return Screens.getWidgets(screen); }
            @Override public Event<ScreenEvents.Remove> fabric_getRemoveEvent() { return ScreenEvents.remove(screen); }
            @Override public Event<ScreenEvents.BeforeTick> fabric_getBeforeTickEvent() { return ScreenEvents.beforeTick(screen); }
            @Override public Event<ScreenEvents.AfterTick> fabric_getAfterTickEvent() { return ScreenEvents.afterTick(screen); }
            @Override public Event<ScreenEvents.BeforeExtract> fabric_getBeforeExtractEvent() { return ScreenEvents.beforeExtract(screen); }
            @Override public Event<ScreenEvents.AfterBackground> fabric_getAfterBackgroundEvent() { return ScreenEvents.afterBackground(screen); }
            @Override public Event<ScreenEvents.AfterForeground> fabric_getAfterForegroundEvent() { return ScreenEvents.afterForeground(screen); }
            @Override public Event<ScreenEvents.AfterExtract> fabric_getAfterExtractEvent() { return ScreenEvents.afterExtract(screen); }
            @Override public Event<ScreenKeyboardEvents.AllowKeyPress> fabric_getAllowKeyPressEvent() { return ScreenKeyboardEvents.allowKeyPress(screen); }
            @Override public Event<ScreenKeyboardEvents.BeforeKeyPress> fabric_getBeforeKeyPressEvent() { return ScreenKeyboardEvents.beforeKeyPress(screen); }
            @Override public Event<ScreenKeyboardEvents.AfterKeyPress> fabric_getAfterKeyPressEvent() { return ScreenKeyboardEvents.afterKeyPress(screen); }
            @Override public Event<ScreenKeyboardEvents.AllowKeyRelease> fabric_getAllowKeyReleaseEvent() { return ScreenKeyboardEvents.allowKeyRelease(screen); }
            @Override public Event<ScreenKeyboardEvents.BeforeKeyRelease> fabric_getBeforeKeyReleaseEvent() { return ScreenKeyboardEvents.beforeKeyRelease(screen); }
            @Override public Event<ScreenKeyboardEvents.AfterKeyRelease> fabric_getAfterKeyReleaseEvent() { return ScreenKeyboardEvents.afterKeyRelease(screen); }
            @Override public Event<ScreenKeyboardEvents.AllowCharType> fabric_getAllowCharTypeEvent() { return ScreenKeyboardEvents.allowCharType(screen); }
            @Override public Event<ScreenKeyboardEvents.BeforeCharType> fabric_getBeforeCharTypeEvent() { return ScreenKeyboardEvents.beforeCharType(screen); }
            @Override public Event<ScreenKeyboardEvents.AfterCharType> fabric_getAfterCharTypeEvent() { return ScreenKeyboardEvents.afterCharType(screen); }
            @Override public Event<ScreenMouseEvents.AllowMouseClick> fabric_getAllowMouseClickEvent() { return ScreenMouseEvents.allowMouseClick(screen); }
            @Override public Event<ScreenMouseEvents.BeforeMouseClick> fabric_getBeforeMouseClickEvent() { return ScreenMouseEvents.beforeMouseClick(screen); }
            @Override public Event<ScreenMouseEvents.AfterMouseClick> fabric_getAfterMouseClickEvent() { return ScreenMouseEvents.afterMouseClick(screen); }
            @Override public Event<ScreenMouseEvents.AllowMouseRelease> fabric_getAllowMouseReleaseEvent() { return ScreenMouseEvents.allowMouseRelease(screen); }
            @Override public Event<ScreenMouseEvents.BeforeMouseRelease> fabric_getBeforeMouseReleaseEvent() { return ScreenMouseEvents.beforeMouseRelease(screen); }
            @Override public Event<ScreenMouseEvents.AfterMouseRelease> fabric_getAfterMouseReleaseEvent() { return ScreenMouseEvents.afterMouseRelease(screen); }
            @Override public Event<ScreenMouseEvents.AllowMouseDrag> fabric_getAllowMouseDragEvent() { return ScreenMouseEvents.allowMouseDrag(screen); }
            @Override public Event<ScreenMouseEvents.BeforeMouseDrag> fabric_getBeforeMouseDragEvent() { return ScreenMouseEvents.beforeMouseDrag(screen); }
            @Override public Event<ScreenMouseEvents.AfterMouseDrag> fabric_getAfterMouseDragEvent() { return ScreenMouseEvents.afterMouseDrag(screen); }
            @Override public Event<ScreenMouseEvents.AllowMouseScroll> fabric_getAllowMouseScrollEvent() { return ScreenMouseEvents.allowMouseScroll(screen); }
            @Override public Event<ScreenMouseEvents.BeforeMouseScroll> fabric_getBeforeMouseScrollEvent() { return ScreenMouseEvents.beforeMouseScroll(screen); }
            @Override public Event<ScreenMouseEvents.AfterMouseScroll> fabric_getAfterMouseScrollEvent() { return ScreenMouseEvents.afterMouseScroll(screen); }
        };
    }

    List<AbstractWidget> fabric_getButtons();
    Event<ScreenEvents.Remove> fabric_getRemoveEvent();
    Event<ScreenEvents.BeforeTick> fabric_getBeforeTickEvent();
    Event<ScreenEvents.AfterTick> fabric_getAfterTickEvent();
    Event<ScreenEvents.BeforeExtract> fabric_getBeforeExtractEvent();
    Event<ScreenEvents.AfterBackground> fabric_getAfterBackgroundEvent();
    Event<ScreenEvents.AfterForeground> fabric_getAfterForegroundEvent();
    Event<ScreenEvents.AfterExtract> fabric_getAfterExtractEvent();
    Event<ScreenKeyboardEvents.AllowKeyPress> fabric_getAllowKeyPressEvent();
    Event<ScreenKeyboardEvents.BeforeKeyPress> fabric_getBeforeKeyPressEvent();
    Event<ScreenKeyboardEvents.AfterKeyPress> fabric_getAfterKeyPressEvent();
    Event<ScreenKeyboardEvents.AllowKeyRelease> fabric_getAllowKeyReleaseEvent();
    Event<ScreenKeyboardEvents.BeforeKeyRelease> fabric_getBeforeKeyReleaseEvent();
    Event<ScreenKeyboardEvents.AfterKeyRelease> fabric_getAfterKeyReleaseEvent();
    Event<ScreenKeyboardEvents.AllowCharType> fabric_getAllowCharTypeEvent();
    Event<ScreenKeyboardEvents.BeforeCharType> fabric_getBeforeCharTypeEvent();
    Event<ScreenKeyboardEvents.AfterCharType> fabric_getAfterCharTypeEvent();
    Event<ScreenMouseEvents.AllowMouseClick> fabric_getAllowMouseClickEvent();
    Event<ScreenMouseEvents.BeforeMouseClick> fabric_getBeforeMouseClickEvent();
    Event<ScreenMouseEvents.AfterMouseClick> fabric_getAfterMouseClickEvent();
    Event<ScreenMouseEvents.AllowMouseRelease> fabric_getAllowMouseReleaseEvent();
    Event<ScreenMouseEvents.BeforeMouseRelease> fabric_getBeforeMouseReleaseEvent();
    Event<ScreenMouseEvents.AfterMouseRelease> fabric_getAfterMouseReleaseEvent();
    Event<ScreenMouseEvents.AllowMouseDrag> fabric_getAllowMouseDragEvent();
    Event<ScreenMouseEvents.BeforeMouseDrag> fabric_getBeforeMouseDragEvent();
    Event<ScreenMouseEvents.AfterMouseDrag> fabric_getAfterMouseDragEvent();
    Event<ScreenMouseEvents.AllowMouseScroll> fabric_getAllowMouseScrollEvent();
    Event<ScreenMouseEvents.BeforeMouseScroll> fabric_getBeforeMouseScrollEvent();
    Event<ScreenMouseEvents.AfterMouseScroll> fabric_getAfterMouseScrollEvent();
}
