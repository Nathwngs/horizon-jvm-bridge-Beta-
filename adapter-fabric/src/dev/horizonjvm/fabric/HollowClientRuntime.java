package dev.horizonjvm.fabric;

import com.mojang.authlib.GameProfile;
import com.mojang.blaze3d.font.GlyphInfo;
import com.mojang.blaze3d.platform.Window;
import dev.horizonjvm.core.NativeBridge;
import dev.horizonjvm.hollow.HorizonHollowHooks;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.minecraft.client.GameNarrator;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.Options;
import net.minecraft.client.OptionInstance;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GlyphSource;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.gui.font.glyphs.EffectGlyph;
import net.minecraft.client.gui.screens.MenuScreens;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.core.RegistryAccess;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.level.GameType;

/**
 * Phase 3: Hollowed-Out Real Minecraft 26.3 Client Runtime.
 *
 * Boots real Fabric 26.3 ClientModInitializers (BalmClient, WaystonesClient, etc.),
 * maintains a hollowed Minecraft.getInstance() + Font + Gui + LocalPlayer + MenuScreens,
 * drives real mod Screen instances through HorizonGuiGraphics -> Horizon Vulkan DrawContext,
 * and forwards real mouse/scroll/keyboard/char events straight into Screen.
 */
public final class HollowClientRuntime {
    private final Mc263RuntimeDelegate mcDelegate;
    private Minecraft minecraft;
    private Gui gui;
    private Font font;
    private Window window;
    private LocalPlayer localPlayer;
    private ClientLevel clientLevel;
    private volatile Screen activeScreen;
    private volatile Screen overlayScreen;
    private volatile String overlayScreenId;
    private net.minecraft.client.gui.components.events.GuiEventListener overlayPressedWidget;
    private int lastGuiWidth = 427;
    private int lastGuiHeight = 240;
    private boolean initialized = false;

    public HollowClientRuntime(Mc263RuntimeDelegate mcDelegate) {
        this.mcDelegate = mcDelegate;
    }

    public synchronized void initialize(Map<String, String> modTranslations) {
        if (initialized) return;
        initialized = true;

        // 1. Inject merged Language (vanilla MC 26.3 en_us.json + all loaded mod en_us.json keys!)
        installMergedLanguage(modTranslations);

        // 2. Construct a real MC 26.3 Font backed by authentic vanilla Minecraft ASCII glyph widths
        this.font = createAuthenticFont();

        // 3. Allocate hollowed Minecraft.getInstance() and core client singletons
        Minecraft mc = Mc263RuntimeDelegate.allocateProxy(Minecraft.class);
        this.minecraft = mc;
        HorizonHollowHooks.markHorizonLevel(mc);
        setFieldSafe(net.minecraft.util.thread.BlockableEventLoop.class, mc, "pendingRunnables", new java.util.concurrent.ConcurrentLinkedQueue<>());
        setFieldSafe(Minecraft.class, null, "instance", mc);
        setFieldSafe(Minecraft.class, mc, "font", this.font);
        setFieldSafe(Minecraft.class, mc, "fontFilterFishy", this.font);
        setFieldSafe(Minecraft.class, mc, "lastInputType", net.minecraft.client.InputType.MOUSE);
        com.mojang.blaze3d.platform.TextInputManager tim = Mc263RuntimeDelegate.allocateProxy(com.mojang.blaze3d.platform.TextInputManager.class);
        setFieldSafe(Minecraft.class, mc, "textInputManager", tim);
        // Safe Tutorial proxy so AbstractContainerScreen / LocalPlayer.updateTutorialInventoryAction never NPEs on slot clicks
        net.minecraft.client.tutorial.Tutorial tutorial = Mc263RuntimeDelegate.allocateProxy(net.minecraft.client.tutorial.Tutorial.class);
        setFieldSafe(net.minecraft.client.tutorial.Tutorial.class, tutorial, "minecraft", mc);
        setFieldSafe(Minecraft.class, mc, "tutorial", tutorial);

        this.window = Mc263RuntimeDelegate.allocateProxy(Window.class);
        updateWindowSize(lastGuiWidth, lastGuiHeight);
        setFieldSafe(com.mojang.blaze3d.platform.TextInputManager.class, tim, "window", this.window);
        setFieldSafe(Minecraft.class, mc, "window", this.window);

        try {
            net.minecraft.server.packs.resources.ReloadableResourceManager rm =
                new net.minecraft.server.packs.resources.ReloadableResourceManager(net.minecraft.server.packs.PackType.CLIENT_RESOURCES);
            setFieldSafe(Minecraft.class, mc, "resourceManager", rm);
        } catch (Throwable ignored) {}

        this.gui = Mc263RuntimeDelegate.allocateProxy(Gui.class);
        setFieldSafe(Gui.class, this.gui, "minecraft", mc);
        // NeoForge 26.4+ adds `Gui.screenLayers` (Stack<Screen>) checked on Esc/E screen close
        setFieldSafe(Gui.class, this.gui, "screenLayers", new java.util.Stack<>());
        net.minecraft.client.gui.Hud hud = Mc263RuntimeDelegate.allocateProxy(net.minecraft.client.gui.Hud.class);
        setFieldSafe(Gui.class, this.gui, "hud", hud);
        setFieldSafe(Minecraft.class, mc, "gui", this.gui);

        Options options = Mc263RuntimeDelegate.allocateProxy(Options.class);
        initOptionsDefaults(options);
        setFieldSafe(Minecraft.class, mc, "options", options);

        SoundManager soundManager = Mc263RuntimeDelegate.allocateProxy(SoundManager.class);
        setFieldSafe(Minecraft.class, mc, "soundManager", soundManager);

        GameNarrator narrator = Mc263RuntimeDelegate.allocateProxy(GameNarrator.class);
        setFieldSafe(GameNarrator.class, narrator, "narrator", com.mojang.text2speech.Narrator.EMPTY);
        setFieldSafe(GameNarrator.class, narrator, "minecraft", mc);
        setFieldSafe(Minecraft.class, mc, "narrator", narrator);

        MouseHandler mouseHandler = Mc263RuntimeDelegate.allocateProxy(MouseHandler.class);
        setFieldSafe(MouseHandler.class, mouseHandler, "minecraft", mc);
        setFieldSafe(Minecraft.class, mc, "mouseHandler", mouseHandler);

        KeyboardHandler keyboardHandler = Mc263RuntimeDelegate.allocateProxy(KeyboardHandler.class);
        setFieldSafe(KeyboardHandler.class, keyboardHandler, "minecraft", mc);
        setFieldSafe(Minecraft.class, mc, "keyboardHandler", keyboardHandler);

        // 4. ClientLevel + ClientPacketListener + LocalPlayer + MultiPlayerGameMode
        this.clientLevel = Mc263RuntimeDelegate.allocateProxy(ClientLevel.class);
        HorizonHollowHooks.markHorizonLevel(this.clientLevel);
        mcDelegate.registerClientLevelMeta(this.clientLevel, "minecraft:overworld");
        setFieldSafe(Minecraft.class, mc, "level", this.clientLevel);

        ClientPacketListener conn = Mc263RuntimeDelegate.allocateProxy(ClientPacketListener.class);
        RegistryAccess.Frozen regAccess = (RegistryAccess.Frozen) mcDelegate.serverRegistryAccess(mcDelegate.server());
        setFieldSafe(ClientPacketListener.class, conn, "registryAccess", regAccess);
        setFieldSafe(ClientPacketListener.class, conn, "enabledFeatures", net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS);
        net.minecraft.network.HashedPatchMap.HashGenerator hashGen = comp -> comp != null ? comp.hashCode() : 0;
        setFieldSafe(ClientPacketListener.class, conn, "decoratedHashOpsGenerator", hashGen);
        net.minecraft.world.item.crafting.RecipeManager rm = mcDelegate.recipeManager();
        if (rm != null) {
            net.minecraft.client.multiplayer.ClientRecipeContainer crc =
                new net.minecraft.client.multiplayer.ClientRecipeContainer(
                    rm.getSynchronizedItemProperties(),
                    rm.getSynchronizedStonecutterRecipes()
                );
            setFieldSafe(ClientPacketListener.class, conn, "recipes", crc);
        }
        setFieldSafe(ClientLevel.class, this.clientLevel, "connection", conn);
        setFieldSafe(ClientLevel.class, this.clientLevel, "tickRateManager", new net.minecraft.world.TickRateManager());

        MultiPlayerGameMode gameMode = Mc263RuntimeDelegate.allocateProxy(MultiPlayerGameMode.class);
        setFieldSafe(MultiPlayerGameMode.class, gameMode, "minecraft", mc);
        setFieldSafe(MultiPlayerGameMode.class, gameMode, "connection", conn);
        setFieldSafe(MultiPlayerGameMode.class, gameMode, "localPlayerMode", GameType.CREATIVE);
        setFieldSafe(Minecraft.class, mc, "gameMode", gameMode);

        this.localPlayer = Mc263RuntimeDelegate.allocateProxy(LocalPlayer.class);
        UUID defaultUuid = new UUID(0L, 1L);
        initLocalPlayer(this.localPlayer, this.clientLevel, conn, mc, defaultUuid, "Player");
        setFieldSafe(Minecraft.class, mc, "player", this.localPlayer);

        NativeBridge.logInfo("[HollowClient] Booted hollowed Minecraft 26.3 Client runtime (Font, Gui, LocalPlayer, MenuScreens)");
    }

    public void syncLocalPlayerIdentity(String dimension, int entityId, UUID uuid, String name) {
        if (localPlayer == null) return;
        mcDelegate.registerClientLevelMeta(clientLevel, dimension);
        mcDelegate.registerClientPlayerMeta(localPlayer, dimension, entityId, uuid, name);
        setFieldSafe(Player.class, localPlayer, "gameProfile", new GameProfile(uuid, name != null ? name : "Player"));
    }

    public void syncLocalPlayerVitals(
        int xpLevel, float xpProgress, int xpTotal,
        int foodLevel, float saturation, float exhaustion,
        boolean creative, String dimension
    ) {
        if (localPlayer == null) return;
        if (dimension != null && !dimension.isBlank() && clientLevel != null) {
            mcDelegate.registerClientLevelMeta(clientLevel, dimension);
        }
        localPlayer.experienceLevel = Math.max(0, xpLevel);
        localPlayer.experienceProgress = Math.max(0.0f, Math.min(1.0f, xpProgress));
        localPlayer.totalExperience = Math.max(0, xpTotal);
        try {
            Abilities ab = localPlayer.getAbilities();
            if (ab != null) {
                ab.instabuild = creative;
                ab.mayBuild = true;
            }
        } catch (Throwable ignored) {}
        try {
            localPlayer.setPermissions(
                creative
                    ? net.minecraft.server.permissions.LevelBasedPermissionSet.OWNER
                    : net.minecraft.server.permissions.LevelBasedPermissionSet.ALL
            );
        } catch (Throwable ignored) {}
        if (minecraft != null && minecraft.gameMode != null) {
            setFieldSafe(
                MultiPlayerGameMode.class,
                minecraft.gameMode,
                "localPlayerMode",
                creative ? GameType.CREATIVE : GameType.SURVIVAL
            );
        }
        try {
            net.minecraft.world.food.FoodData fd = localPlayer.getFoodData();
            if (fd != null) {
                fd.setFoodLevel(foodLevel);
                fd.setSaturation(saturation);
                setFieldSafe(net.minecraft.world.food.FoodData.class, fd, "exhaustionLevel", exhaustion);
            }
        } catch (Throwable ignored) {}
    }

    public ClientLevel clientLevel() {
        return clientLevel;
    }

    public LocalPlayer localPlayer() {
        return localPlayer;
    }

    public void syncLocalPlayerPose(
        String dimension, double x, double y, double z, float yaw, float pitch,
        net.minecraft.world.InteractionHand hand, net.minecraft.world.item.ItemStack stack, int remainingTicks
    ) {
        if (localPlayer == null || clientLevel == null) return;
        mcDelegate.registerClientLevelMeta(clientLevel, dimension);
        mcDelegate.syncEntityPose(localPlayer, dimension, x, y, z, yaw, pitch);
        Mc263RuntimeDelegate.setLivingUsingState(localPlayer, hand, stack, remainingTicks);
    }

    public void runClientEntrypoint(ClassLoader loader, String modId, String className) {
        try {
            Class<?> cls = Class.forName(className, true, loader);
            Object instance = cls.getDeclaredConstructor().newInstance();
            if (instance instanceof ClientModInitializer cmi) {
                cmi.onInitializeClient();
                NativeBridge.logInfo("[HollowClient] Initialized ClientModInitializer `" + modId + "` (" + className + ")");
            }
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
            NativeBridge.logWarn("[HollowClient] Client entrypoint warning for `" + modId + "` (" + className + "): "
                + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
        }
    }

    public void fireClientStarted() {
        try {
            ClientLifecycleEvents.CLIENT_STARTED.invoker().onClientStarted(minecraft);
            NativeBridge.logInfo("[HollowClient] Fired ClientLifecycleEvents.CLIENT_STARTED");
        } catch (Throwable t) {
            NativeBridge.logWarn("[HollowClient] CLIENT_STARTED listener warning: " + t);
        }
    }

    /**
     * Attempts to instantiate and open the REAL mod client Screen registered in MC 26.3's MenuScreens.SCREENS
     * for the given AbstractContainerMenu. Returns true if a real client Screen was opened!
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public boolean tryOpenMenuScreen(AbstractContainerMenu menu, Component displayName) {
        if (!initialized || menu == null || minecraft == null || localPlayer == null) return false;
        try {
            MenuType<?> type = menu.getType();
            if (type == null) return false;

            Object ctor = null;
            try {
                // MC 26.4.1+: MenuScreens.getConstructor(MenuType) reads BuiltInClientRegistries.MENU_SCREEN directly!
                Method getCtor = MenuScreens.class.getMethod("getConstructor", MenuType.class);
                ctor = getCtor.invoke(null, type);
            } catch (NoSuchMethodException ignored) {
                Field screensField = MenuScreens.class.getDeclaredField("SCREENS");
                screensField.setAccessible(true);
                Map<MenuType<?>, Object> screensMap = (Map<MenuType<?>, Object>) screensField.get(null);
                ctor = screensMap != null ? screensMap.get(type) : null;
            }
            if (ctor == null) {
                return false;
            }

            // Share the live ServerPlayer.Inventory (synced from Horizon!) with the client Screen and LocalPlayer
            // so AbstractContainerScreen renders real player slots and updates immediately on click!
            // Also refresh live player coordinates so distance calculations (e.g. WaystoneSelectionScreen) are exact!
            mcDelegate.refreshActivePlayerPos();
            net.minecraft.server.level.ServerPlayer sp = mcDelegate.getLastActivePlayer();
            Inventory screenInv = (sp != null && sp.getInventory() != null) ? sp.getInventory() : localPlayer.getInventory();
            setFieldSafe(Player.class, localPlayer, "inventory", screenInv);

            Method createMethod = ctor.getClass().getMethod("create", AbstractContainerMenu.class, Inventory.class, Component.class);
            createMethod.setAccessible(true);
            Object screenObj = createMethod.invoke(ctor, menu, screenInv, displayName != null ? displayName : Component.empty());
            if (screenObj instanceof Screen screen) {
                localPlayer.containerMenu = menu;
                NativeBridge.logEvent("[HollowClient] Instantiated real mod Screen: " + screen.getClass().getName());
                setActiveScreen(screen);
                return true;
            }
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
            NativeBridge.logWarn("[HollowClient] Failed creating real MenuScreen for " + menu.getClass().getSimpleName()
                + ": " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
        }
        return false;
    }

    public boolean hasActiveScreen() {
        return activeScreen != null;
    }

    public synchronized void setActiveScreen(Screen next) {
        Screen prev = this.activeScreen;
        if (prev != null && prev != next) {
            try {
                prev.removed();
            } catch (Throwable ignored) {}
        }
        this.activeScreen = next;
        if (this.gui != null) {
            setFieldSafe(Gui.class, this.gui, "screen", next);
        }
        if (next != null) {
            try {
                next.init(lastGuiWidth, lastGuiHeight);
                next.added();
            } catch (Throwable t) {
                Throwable root = t;
                while (root.getCause() != null && root.getCause() != root) root = root.getCause();
                String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
                NativeBridge.logWarn("[HollowClient] Screen.init warning for " + next.getClass().getSimpleName()
                    + ": " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
            }
            NativeBridge.setClientScreenOpen(true);
        } else {
            NativeBridge.setClientScreenOpen(false);
        }
    }

    public Object handleClientPlaySound(Object soundInstance) {
        try {
            if (soundInstance instanceof SoundInstance si) {
                Identifier id = si.getIdentifier();
                if (id != null && localPlayer != null) {
                    String dim = "minecraft:overworld";
                    NativeBridge.playSound(
                        dim, id.toString(),
                        localPlayer.getX(), localPlayer.getY() + 1.0, localPlayer.getZ(),
                        0.75f, 1.0f
                    );
                }
            }
        } catch (Throwable ignored) {}
        try {
            return SoundEngine.PlayResult.STARTED;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public void handleBlurBackground(Object guiGraphics) {
        if (guiGraphics instanceof HorizonGuiGraphics hg) {
            hg.blurBeforeThisStratum();
        }
    }

    public synchronized String renderCurrentScreen(int guiWidth, int guiHeight, int mouseX, int mouseY, float partialTick) {
        Screen s = this.activeScreen;
        if (s == null) return "[]";

        int w = Math.max(100, guiWidth);
        int h = Math.max(100, guiHeight);
        if (w != lastGuiWidth || h != lastGuiHeight) {
            lastGuiWidth = w;
            lastGuiHeight = h;
            updateWindowSize(w, h);
            try {
                s.resize(w, h);
            } catch (Throwable t) {
                try {
                    s.init(w, h);
                } catch (Throwable ignored) {}
            }
        }

        HorizonGuiGraphics g = HorizonGuiGraphics.create(minecraft, font, w, h, mouseX, mouseY);
        updateMousePosition(mouseX, mouseY);
        try {
            s.extractRenderStateWithTooltipAndSubtitles(g);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            StringBuilder stTrace = new StringBuilder();
            StackTraceElement[] frames = root.getStackTrace();
            for (int i = 0; i < Math.min(frames.length, 6); i++) {
                stTrace.append(" <- ").append(frames[i]);
            }
            NativeBridge.logWarn("[HollowClient] Render warning on " + s.getClass().getSimpleName()
                + ": " + root.getClass().getSimpleName() + ": " + root.getMessage() + stTrace);
        }
        return g.toJson();
    }

    public synchronized void tickCurrentScreen() {
        Screen s = this.activeScreen;
        if (s == null) return;
        try {
            s.tick();
        } catch (Throwable ignored) {}
    }

    public synchronized boolean handleMouse(double mouseX, double mouseY, int button, boolean pressed) {
        Screen s = this.activeScreen;
        if (s == null) return false;
        updateMousePosition(mouseX, mouseY);
        // Convert Horizon/GLFW button indices (0=Left, 1=Right, 2=Middle) to MC 26.3 SDL3 InputConstants (1=Left, 2=Middle, 3=Right)
        int sdlButton = switch (button) {
            case 0 -> 1; // InputConstants.MOUSE_BUTTON_LEFT
            case 1 -> 3; // InputConstants.MOUSE_BUTTON_RIGHT
            case 2 -> 2; // InputConstants.MOUSE_BUTTON_MIDDLE
            default -> button + 1;
        };
        try {
            MouseButtonEvent ev = new MouseButtonEvent(mouseX, mouseY, new MouseButtonInfo(sdlButton, 0));
            if (s instanceof net.minecraft.client.gui.screens.inventory.AbstractContainerScreen<?>) {
                // Mods that override slotClicked() (e.g. SophisticatedCore) mutate the shared
                // AbstractContainerMenu directly before sending ServerboundContainerClickPacket.
                // Entering server side here ensures NeoForge SidedThreadGroups.SERVER persistence
                // handlers (SavedData / BackpackWrapper) run cleanly on the shared menu!
                try (var ignored = HorizonHollowHooks.enterServerSide()) {
                    return pressed ? s.mouseClicked(ev, false) : s.mouseReleased(ev);
                }
            }
            return pressed ? s.mouseClicked(ev, false) : s.mouseReleased(ev);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
            NativeBridge.logWarn("[HollowClient] Mouse error on " + s.getClass().getSimpleName()
                + ": " + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
            return false;
        }
    }

    public synchronized boolean handleScroll(double mouseX, double mouseY, double dx, double dy) {
        Screen s = this.activeScreen;
        if (s == null) return false;
        updateMousePosition(mouseX, mouseY);
        try {
            return s.mouseScrolled(mouseX, mouseY, dx, dy);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public synchronized boolean handleKey(int glfwKey, int scanCode, int modifiers, boolean pressed) {
        HorizonHollowHooks.setClientKeyDown(glfwKey, pressed);
        Screen s = this.activeScreen;
        if (s == null) return false;
        try {
            KeyEvent ev = new KeyEvent(glfwKey, scanCode, modifiers, false);
            if (pressed) {
                boolean handled = s.keyPressed(ev);
                if (!handled && (glfwKey == 41 || glfwKey == 256) && s.shouldCloseOnEsc()) {
                    s.onClose();
                    return true;
                }
                return handled;
            } else {
                return s.keyReleased(ev);
            }
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[HollowClient] Key error on " + s.getClass().getSimpleName()
                + ": " + root.getClass().getSimpleName() + ": " + root.getMessage());
            return false;
        }
    }

    public synchronized boolean handleChar(int codePoint) {
        Screen s = this.activeScreen;
        if (s == null) return false;
        try {
            return s.charTyped(new CharacterEvent(codePoint));
        } catch (Throwable ignored) {
            return false;
        }
    }

    public synchronized void handleExternalClose() {
        HorizonHollowHooks.clearClientKeys();
        Screen prev = this.activeScreen;
        this.activeScreen = null;
        if (this.gui != null) {
            setFieldSafe(Gui.class, this.gui, "screen", null);
        }
        if (prev != null) {
            try {
                prev.removed();
            } catch (Throwable ignored) {}
        }
        net.minecraft.server.level.ServerPlayer sp = mcDelegate.getLastActivePlayer();
        if (sp != null && sp.containerMenu != null && sp.containerMenu != sp.inventoryMenu) {
            mcDelegate.playerCloseContainer(sp);
        }
    }

    // ---- Step 4: Universal Vanilla Screen Widget Overlay (Fabric ScreenEvents) ----

    /**
     * Attaches a hollowed vanilla MC 26.3 Screen proxy (e.g. InventoryScreen or CreativeModeInventoryScreen)
     * whenever Horizon opens a matching vanilla screen, fires real Fabric ScreenEvents.BEFORE_INIT/AFTER_INIT,
     * and hosts any mod widgets added via Screens.getWidgets(screen) or addRenderableWidget!
     */
    public synchronized void onVanillaScreenInit(
        String screenId, boolean hasMenu, int guiWidth, int guiHeight,
        int leftPos, int topPos, int imageWidth, int imageHeight
    ) {
        if (!initialized || minecraft == null || localPlayer == null || screenId == null) return;
        // Clear any previous overlay first
        if (this.overlayScreen != null) {
            try {
                net.fabricmc.fabric.api.client.screen.v1.ScreenEvents.remove(this.overlayScreen).invoker().onRemove(this.overlayScreen);
            } catch (Throwable ignored) {}
            this.overlayScreen = null;
            this.overlayScreenId = null;
        }
        this.overlayPressedWidget = null;

        Screen proxy = null;
        if ("inventory".equals(screenId) && !hasMenu) {
            proxy = Mc263RuntimeDelegate.allocateProxy(net.minecraft.client.gui.screens.inventory.InventoryScreen.class);
        } else if ("creative".equals(screenId)) {
            proxy = Mc263RuntimeDelegate.allocateProxy(net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.class);
            try {
                net.minecraft.world.item.CreativeModeTab invTab =
                    net.minecraft.core.registries.BuiltInRegistries.CREATIVE_MODE_TAB.getValue(
                        Identifier.withDefaultNamespace("inventory")
                    );
                if (invTab != null) {
                    setFieldSafe(net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.class, null, "selectedTab", invTab);
                }
            } catch (Throwable ignored) {}
        }
        if (proxy == null) return;

        int w = Math.max(100, guiWidth);
        int h = Math.max(100, guiHeight);
        updateWindowSize(w, h);

        // Populate Screen + AbstractContainerScreen fields from Horizon's exact live screen rect
        setFieldSafe(Screen.class, proxy, "minecraft", minecraft);
        setFieldSafe(Screen.class, proxy, "font", font);
        setFieldSafe(Screen.class, proxy, "title", Component.literal(screenId));
        setFieldSafe(Screen.class, proxy, "width", w);
        setFieldSafe(Screen.class, proxy, "height", h);
        setFieldSafe(Screen.class, proxy, "initialized", true);
        setFieldSafe(Screen.class, proxy, "renderables", new java.util.ArrayList<>());
        setFieldSafe(Screen.class, proxy, "children", new java.util.ArrayList<>());
        setFieldSafe(Screen.class, proxy, "narratables", new java.util.ArrayList<>());
        setFieldSafe(net.minecraft.client.gui.screens.inventory.AbstractContainerScreen.class, proxy, "leftPos", leftPos);
        setFieldSafe(net.minecraft.client.gui.screens.inventory.AbstractContainerScreen.class, proxy, "topPos", topPos);
        setFieldSafe(net.minecraft.client.gui.screens.inventory.AbstractContainerScreen.class, proxy, "imageWidth", imageWidth > 0 ? imageWidth : 176);
        setFieldSafe(net.minecraft.client.gui.screens.inventory.AbstractContainerScreen.class, proxy, "imageHeight", imageHeight > 0 ? imageHeight : 166);
        if (this.gui != null && this.activeScreen == null) {
            setFieldSafe(Gui.class, this.gui, "screen", proxy);
        }
        try {
            net.minecraft.server.level.ServerPlayer sp = mcDelegate.getLastActivePlayer();
            if (sp != null) {
                mcDelegate.syncPlayerVitals(sp);
            }
        } catch (Throwable ignored) {}

        try {
            net.fabricmc.fabric.api.client.screen.v1.ScreenEvents.BEFORE_INIT.invoker().beforeInit(minecraft, proxy, w, h);
            net.fabricmc.fabric.api.client.screen.v1.ScreenEvents.AFTER_INIT.invoker().afterInit(minecraft, proxy, w, h);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            String where = root.getStackTrace().length > 0 ? " @ " + root.getStackTrace()[0] : "";
            NativeBridge.logWarn("[HollowClient] Vanilla overlay init warning on `" + screenId + "`: "
                + root.getClass().getSimpleName() + ": " + root.getMessage() + where);
        }

        int widgetCount = net.fabricmc.fabric.api.client.screen.v1.Screens.getWidgets(proxy).size();
        this.overlayScreen = proxy;
        this.overlayScreenId = screenId;
        if (widgetCount > 0) {
            NativeBridge.logEvent("[HollowClient] Attached " + widgetCount + " mod overlay widget(s) to vanilla `" + screenId + "` screen");
        }
    }

    @SuppressWarnings("unchecked")
    public synchronized String renderVanillaOverlay(
        String screenId, int guiWidth, int guiHeight,
        int leftPos, int topPos, int imageWidth, int imageHeight,
        int mouseX, int mouseY, float partialTick
    ) {
        Screen s = this.overlayScreen;
        if (s == null || screenId == null || !screenId.equals(this.overlayScreenId)) return "[]";

        int w = Math.max(100, guiWidth);
        int h = Math.max(100, guiHeight);
        setFieldSafe(Screen.class, s, "width", w);
        setFieldSafe(Screen.class, s, "height", h);
        setFieldSafe(net.minecraft.client.gui.screens.inventory.AbstractContainerScreen.class, s, "leftPos", leftPos);
        setFieldSafe(net.minecraft.client.gui.screens.inventory.AbstractContainerScreen.class, s, "topPos", topPos);
        if (imageWidth > 0) {
            setFieldSafe(net.minecraft.client.gui.screens.inventory.AbstractContainerScreen.class, s, "imageWidth", imageWidth);
        }
        if (imageHeight > 0) {
            setFieldSafe(net.minecraft.client.gui.screens.inventory.AbstractContainerScreen.class, s, "imageHeight", imageHeight);
        }

        HorizonGuiGraphics g = HorizonGuiGraphics.create(minecraft, font, w, h, mouseX, mouseY);
        updateMousePosition(mouseX, mouseY);
        try {
            net.fabricmc.fabric.api.client.screen.v1.ScreenEvents.beforeExtract(s).invoker().beforeExtract(s, g, mouseX, mouseY, partialTick);
            Field rf = Screen.class.getDeclaredField("renderables");
            rf.setAccessible(true);
            java.util.List<net.minecraft.client.gui.components.Renderable> renderables =
                (java.util.List<net.minecraft.client.gui.components.Renderable>) rf.get(s);
            if (renderables != null) {
                for (net.minecraft.client.gui.components.Renderable r : renderables) {
                    if (r != null) {
                        r.extractRenderState(g);
                    }
                }
            }
            net.fabricmc.fabric.api.client.screen.v1.ScreenEvents.afterExtract(s).invoker().afterExtract(s, g, mouseX, mouseY, partialTick);
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[HollowClient] Vanilla overlay render warning: " + root.getClass().getSimpleName() + ": " + root.getMessage());
        }
        return g.toJson();
    }

    @SuppressWarnings("unchecked")
    public synchronized boolean handleVanillaOverlayMouse(
        String screenId, double mouseX, double mouseY, int button, boolean pressed
    ) {
        Screen s = this.overlayScreen;
        if (s == null || screenId == null || !screenId.equals(this.overlayScreenId)) return false;
        int sdlButton = switch (button) {
            case 0 -> 1;
            case 1 -> 3;
            case 2 -> 2;
            default -> button + 1;
        };
        try {
            MouseButtonEvent ev = new MouseButtonEvent(mouseX, mouseY, new MouseButtonInfo(sdlButton, 0));
            if (pressed) {
                this.overlayPressedWidget = null;
                Field cf = Screen.class.getDeclaredField("children");
                cf.setAccessible(true);
                java.util.List<net.minecraft.client.gui.components.events.GuiEventListener> children =
                    (java.util.List<net.minecraft.client.gui.components.events.GuiEventListener>) cf.get(s);
                if (children != null) {
                    for (net.minecraft.client.gui.components.events.GuiEventListener child : new java.util.ArrayList<>(children)) {
                        if (child == null) continue;
                        if (child.mouseClicked(ev, false)) {
                            this.overlayPressedWidget = child;
                            return true;
                        }
                    }
                }
                return false;
            } else {
                // Only forward release to the widget that consumed the press!
                // Vanilla AbstractWidget.mouseReleased() returns true unconditionally regardless of coordinates,
                // which would otherwise cancel every click/drag in Horizon's Inventory & Creative screens!
                net.minecraft.client.gui.components.events.GuiEventListener pressedChild = this.overlayPressedWidget;
                this.overlayPressedWidget = null;
                if (pressedChild != null) {
                    pressedChild.mouseReleased(ev);
                    return true;
                }
                return false;
            }
        } catch (Throwable t) {
            Throwable root = t;
            while (root.getCause() != null && root.getCause() != root) root = root.getCause();
            NativeBridge.logWarn("[HollowClient] Vanilla overlay mouse warning: " + root.getClass().getSimpleName() + ": " + root.getMessage());
        }
        return false;
    }

    public synchronized void onVanillaScreenClosed(String screenId) {
        if (this.overlayScreen == null) return;
        if (screenId != null && !screenId.equals(this.overlayScreenId)) return;
        Screen prev = this.overlayScreen;
        this.overlayScreen = null;
        this.overlayScreenId = null;
        this.overlayPressedWidget = null;
        if (this.gui != null && this.activeScreen == null) {
            setFieldSafe(Gui.class, this.gui, "screen", null);
        }
        try {
            net.fabricmc.fabric.api.client.screen.v1.ScreenEvents.remove(prev).invoker().onRemove(prev);
        } catch (Throwable ignored) {}
    }

    // ---- Internal Helpers ----

    private void updateWindowSize(int w, int h) {
        if (window == null) return;
        setFieldSafe(Window.class, window, "width", w);
        setFieldSafe(Window.class, window, "height", h);
        setFieldSafe(Window.class, window, "windowedWidth", w);
        setFieldSafe(Window.class, window, "windowedHeight", h);
        setFieldSafe(Window.class, window, "framebufferWidth", w);
        setFieldSafe(Window.class, window, "framebufferHeight", h);
        setFieldSafe(Window.class, window, "guiScaledWidth", w);
        setFieldSafe(Window.class, window, "guiScaledHeight", h);
        setFieldSafe(Window.class, window, "guiScale", 1);
    }

    private void updateMousePosition(double mouseX, double mouseY) {
        if (minecraft == null || minecraft.mouseHandler == null) return;
        setFieldSafe(MouseHandler.class, minecraft.mouseHandler, "xpos", mouseX);
        setFieldSafe(MouseHandler.class, minecraft.mouseHandler, "ypos", mouseY);
    }

    private void initLocalPlayer(
        LocalPlayer lp, ClientLevel cl, ClientPacketListener conn, Minecraft mc, UUID uuid, String name
    ) {
        Mc263RuntimeDelegate.initLivingProxyFieldsPublic(lp, cl, uuid);
        setFieldSafe(Player.class, lp, "gameProfile", new GameProfile(uuid, name));
        Abilities abilities = new Abilities();
        abilities.instabuild = true;
        abilities.mayBuild = true;
        setFieldSafe(Player.class, lp, "abilities", abilities);
        try {
            EntityEquipment eq = new EntityEquipment();
            setFieldSafe(LivingEntity.class, lp, "equipment", eq);
            setFieldSafe(Player.class, lp, "inventory", new Inventory(lp, eq));
            setFieldSafe(Player.class, lp, "cooldowns", new net.minecraft.world.item.ItemCooldowns());
            setFieldSafe(Player.class, lp, "foodData", new net.minecraft.world.food.FoodData());
        } catch (Throwable ignored) {}
        setFieldSafe(LocalPlayer.class, lp, "minecraft", mc);
        setFieldSafe(LocalPlayer.class, lp, "connection", conn);
        setFieldSafe(LocalPlayer.class, lp, "permissions", net.minecraft.server.permissions.LevelBasedPermissionSet.OWNER);
        try {
            setFieldSafe(LocalPlayer.class, lp, "itemActivation", new net.minecraft.client.player.ItemActivation());
        } catch (Throwable ignored) {}
        HorizonHollowHooks.markHorizonEntity(lp);
        mcDelegate.registerClientPlayerMeta(lp, "minecraft:overworld", 1, uuid, name);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void initOptionsDefaults(Options options) {
        try {
            java.util.List<KeyMapping> keys = new java.util.ArrayList<>();
            for (Field f : Options.class.getDeclaredFields()) {
                f.setAccessible(true);
                if (f.getType() == KeyMapping.class && f.get(options) == null) {
                    int defKey = "keyInventory".equals(f.getName()) ? 69 : -1;
                    KeyMapping km = new KeyMapping("key." + f.getName(), defKey, KeyMapping.Category.INVENTORY);
                    f.set(options, km);
                    keys.add(km);
                } else if (f.getType() == OptionInstance.class && f.get(options) == null) {
                    String n = f.getName();
                    if (n.equals("touchscreen") || n.equals("forceUnicodeFont") || n.equals("hideSplashTexts")) {
                        f.set(options, OptionInstance.createBoolean(n, false));
                    } else if (n.equals("textBackgroundOpacity") || n.equals("chatOpacity")) {
                        f.set(options, new OptionInstance<>(n, OptionInstance.noTooltip(), (c, v) -> c, OptionInstance.UnitDouble.INSTANCE, 0.5, v -> {}));
                    }
                }
            }
            KeyMapping[] hotbar = new KeyMapping[9];
            for (int i = 0; i < 9; i++) {
                hotbar[i] = new KeyMapping("key.hotbar." + (i + 1), 30 + i, KeyMapping.Category.INVENTORY);
                keys.add(hotbar[i]);
            }
            setFieldSafe(Options.class, options, "keyHotbarSlots", hotbar);
            setFieldSafe(Options.class, options, "keyMappings", keys.toArray(new KeyMapping[0]));
        } catch (Throwable ignored) {}
    }

    private static void installMergedLanguage(Map<String, String> modTranslations) {
        try {
            Language base = Language.getInstance();
            Language merged = new Language() {
                @Override
                public String getOrDefault(String key, String defaultValue) {
                    if (key != null) {
                        String modVal = modTranslations.get(key);
                        if (modVal != null) return modVal;
                    }
                    return base.getOrDefault(key, defaultValue);
                }

                @Override
                public boolean has(String key) {
                    return (key != null && modTranslations.containsKey(key)) || base.has(key);
                }

                @Override
                public boolean isDefaultRightToLeft() {
                    return base.isDefaultRightToLeft();
                }

                @Override
                public FormattedCharSequence getVisualOrder(FormattedText text) {
                    return base.getVisualOrder(text);
                }
            };
            Language.inject(merged);
            NativeBridge.logInfo("[HollowClient] Injected merged MC 26.3 Language (" + modTranslations.size() + " mod keys + vanilla en_us)");
        } catch (Throwable t) {
            NativeBridge.logWarn("[HollowClient] Language.inject warning: " + t);
        }
    }

    private static Font createAuthenticFont() {
        GlyphSource source = new GlyphSource() {
            @Override
            public BakedGlyph getGlyph(int cp) {
                float adv = asciiGlyphWidth(cp);
                GlyphInfo info = GlyphInfo.simple(adv);
                return new BakedGlyph() {
                    @Override public GlyphInfo info() { return info; }
                    @Override public TextRenderable.Styled createGlyph(float x, float y, int col, int shCol, Style st, float bold, float shadow) { return null; }
                };
            }

            @Override
            public BakedGlyph getRandomGlyph(RandomSource rnd, int width) {
                return getGlyph('M');
            }
        };
        Font.Provider provider = new Font.Provider() {
            @Override public GlyphSource glyphs(FontDescription desc) { return source; }
            @Override public EffectGlyph effect() { return null; }
        };
        return new Font(provider);
    }

    private static float asciiGlyphWidth(int cp) {
        return switch (cp) {
            case 'i', '!', ':', ';', '.', ',', '|', '\'' -> 2f;
            case 'l', '`' -> 3f;
            case ' ', 'I', 't', '[', ']', '"' -> 4f;
            case 'f', 'k', '<', '>', '(', ')', '{', '}' -> 5f;
            case '@', '~' -> 7f;
            default -> (cp >= 32 && cp < 127) ? 6f : 7f;
        };
    }

    private static void setFieldSafe(Class<?> owner, Object target, String fieldName, Object value) {
        try {
            Field f = owner.getDeclaredField(fieldName);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Throwable ignored) {}
    }
}
