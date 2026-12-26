package dev.horizonjvm.fabric;

import dev.horizonjvm.core.MiniJson;
import dev.horizonjvm.core.NativeBridge;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.ToIntFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectCategory;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.DoorBlock;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.LanternBlock;
import net.minecraft.world.level.block.PressurePlateBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.TorchBlock;
import net.minecraft.world.level.block.TrapDoorBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * The Universal Auto-Content Brain ("สมองสร้าง Content/โมเดลอัตโนมัติ").
 *
 * Instead of hand-writing models, textures, or JSON declarations per mod, this harvester:
 * 1. Snapshots vanilla MC 26.3 BuiltInRegistries right after Bootstrap.
 * 2. Diffs every Block, Item, BlockEntityType, MenuType, MobEffect, and DataComponentType
 *    registered by ANY Java mod during initialization.
 * 3. Introspects live Java objects (class hierarchy -> Horizon template, real BlockBehaviour.Properties,
 *    StateDefinition extra properties & defaults, VoxelShape collision/outline boxes, Item stack/rarity).
 * 4. Stages each mod's original `.jar` into Horizon's jar store (by SHA-512) and generates a complete,
 *    schema-valid Horizon 0.2 package directory (`horizon-mod.toml` + `[[jar]]` + `data/<id>/horizon/...`)
 *    so Horizon's native `mod_content.rs` & `wgpu` renderer load ALL assets, models, textures,
 *    recipes, loot tables, and tags automatically at native Rust speed!
 */
public final class AutoContentHarvester {
    public record VanillaSnapshot(
        Set<Identifier> blocks,
        Set<Identifier> items,
        Set<Identifier> blockEntities,
        Set<Identifier> menus,
        Set<Identifier> effects,
        Set<Identifier> dataComponents
    ) {}

    public record ModJarInfo(
        String modId,
        String name,
        String version,
        String description,
        Path jarPath,
        Set<String> assetNamespaces
    ) {}

    public record HarvestResult(
        List<String> stagedPackageDirs,
        List<String> harvestedBlocks,
        List<String> harvestedItems,
        List<String> harvestedBlockEntities,
        List<String> harvestedMenus,
        List<String> harvestedEffects,
        List<String> harvestedComponents
    ) {}

    public static VanillaSnapshot captureVanillaSnapshot() {
        return new VanillaSnapshot(
            keysOf(BuiltInRegistries.BLOCK),
            keysOf(BuiltInRegistries.ITEM),
            keysOf(BuiltInRegistries.BLOCK_ENTITY_TYPE),
            keysOf(BuiltInRegistries.MENU),
            keysOf(BuiltInRegistries.MOB_EFFECT),
            keysOf(BuiltInRegistries.DATA_COMPONENT_TYPE)
        );
    }

    private static Set<Identifier> keysOf(Registry<?> reg) {
        return new LinkedHashSet<>(reg.keySet());
    }

    public static HarvestResult harvestAll(
        VanillaSnapshot baseline,
        Map<String, ModJarInfo> discoveredMods,
        Path stagingRoot,
        Path jarsStoreDir
    ) throws IOException {
        Files.createDirectories(stagingRoot);
        Files.createDirectories(jarsStoreDir);

        Map<String, List<Identifier>> blocksByNs = groupNewByNamespace(BuiltInRegistries.BLOCK, baseline.blocks());
        Map<String, List<Identifier>> itemsByNs = groupNewByNamespace(BuiltInRegistries.ITEM, baseline.items());
        Map<String, List<Identifier>> beByNs = groupNewByNamespace(BuiltInRegistries.BLOCK_ENTITY_TYPE, baseline.blockEntities());
        Map<String, List<Identifier>> menusByNs = groupNewByNamespace(BuiltInRegistries.MENU, baseline.menus());
        Map<String, List<Identifier>> effectsByNs = groupNewByNamespace(BuiltInRegistries.MOB_EFFECT, baseline.effects());
        Map<String, List<Identifier>> compsByNs = groupNewByNamespace(BuiltInRegistries.DATA_COMPONENT_TYPE, baseline.dataComponents());

        List<String> stagedDirs = new ArrayList<>();
        List<String> allBlocks = new ArrayList<>();
        List<String> allItems = new ArrayList<>();
        List<String> allBes = new ArrayList<>();
        List<String> allMenus = new ArrayList<>();
        List<String> allEffects = new ArrayList<>();
        List<String> allComps = new ArrayList<>();

        Set<String> loadedModIds = new LinkedHashSet<>();
        loadedModIds.add("minecraft");
        for (ModJarInfo m : discoveredMods.values()) {
            if (m.modId() != null && !m.modId().isBlank()) {
                loadedModIds.add(m.modId().toLowerCase(Locale.ROOT));
            }
        }

        for (ModJarInfo mod : discoveredMods.values()) {
            String safeId = sanitizeHorizonModId(mod.modId());
            Set<String> namespaces = new LinkedHashSet<>();
            namespaces.add(mod.modId());
            namespaces.addAll(mod.assetNamespaces());
            namespaces.remove("minecraft");
            namespaces.remove("c");
            namespaces.remove("horizon");

            List<Identifier> modBlocks = collectForNamespaces(blocksByNs, namespaces);
            List<Identifier> modItems = collectForNamespaces(itemsByNs, namespaces);
            List<Identifier> modBes = collectForNamespaces(beByNs, namespaces);
            List<Identifier> modMenus = collectForNamespaces(menusByNs, namespaces);
            List<Identifier> modEffects = collectForNamespaces(effectsByNs, namespaces);
            List<Identifier> modComps = collectForNamespaces(compsByNs, namespaces);

            Set<Identifier> itemSet = new LinkedHashSet<>(modItems);
            Set<Identifier> blockSet = new LinkedHashSet<>(modBlocks);

            // Stage original jar into Horizon's jar store by lowercase SHA-512
            String sha512 = sha512Hex(mod.jarPath());
            Path storedJar = jarsStoreDir.resolve(sha512 + ".jar");
            if (!Files.exists(storedJar)) {
                Files.copy(mod.jarPath(), storedJar, StandardCopyOption.REPLACE_EXISTING);
            }

            Path pkgDir = stagingRoot.resolve(safeId);
            deleteRecursive(pkgDir);
            Files.createDirectories(pkgDir);

            // Write horizon-mod.toml (API 0.2) with [[jar]] pointing to original mod jar
            List<String> extraNs = new ArrayList<>();
            for (String ns : namespaces) {
                if (!ns.equals(safeId) && isValidNamespace(ns)) {
                    extraNs.add(ns);
                }
            }
            writeManifest(pkgDir.resolve("horizon-mod.toml"), safeId, mod, extraNs, sha512);

            // 1. Emit Block JSON declarations
            for (Identifier id : modBlocks) {
                Block block = BuiltInRegistries.BLOCK.getValue(id);
                if (block == null) continue;
                boolean hasMatchingBlockItem = itemSet.contains(id)
                    && (BuiltInRegistries.ITEM.getValue(id) instanceof BlockItem bi && bi.getBlock() == block);

                Map<String, Object> json = buildBlockJson(block, hasMatchingBlockItem);
                Path file = pkgDir.resolve("data").resolve(id.getNamespace())
                    .resolve("horizon").resolve("block").resolve(id.getPath() + ".json");
                Files.createDirectories(file.getParent());
                Files.writeString(file, MiniJson.stringify(json) + "\n", StandardCharsets.UTF_8);
                allBlocks.add(id.toString());
            }

            // 2. Emit standalone Item JSON declarations & collect all items for Creative Inventory Tab
            List<String> tabItems = new ArrayList<>();
            for (Identifier id : modBlocks) {
                Block block = BuiltInRegistries.BLOCK.getValue(id);
                if (block != null && itemSet.contains(id)
                    && (BuiltInRegistries.ITEM.getValue(id) instanceof BlockItem bi && bi.getBlock() == block)) {
                    tabItems.add(id.toString());
                }
            }
            for (Identifier id : modItems) {
                Item item = BuiltInRegistries.ITEM.getValue(id);
                if (item == null) continue;
                if (blockSet.contains(id) && item instanceof BlockItem bi && bi.getBlock() == BuiltInRegistries.BLOCK.getValue(id)) {
                    allItems.add(id.toString() + " (block-item)");
                    continue; // Already emitted via `"item": true` on the block
                }
                Map<String, Object> json = buildItemJson(item);
                Path file = pkgDir.resolve("data").resolve(id.getNamespace())
                    .resolve("horizon").resolve("item").resolve(id.getPath() + ".json");
                Files.createDirectories(file.getParent());
                Files.writeString(file, MiniJson.stringify(json) + "\n", StandardCharsets.UTF_8);
                allItems.add(id.toString());
                tabItems.add(id.toString());
            }

            // 2b. Emit Creative Inventory Tab using the mod's real CreativeModeTab order, icon & component variants (matching vanilla MC!)
            if (!tabItems.isEmpty()) {
                String tabTitle = mod.name().isEmpty() ? safeId : mod.name();
                String tabIcon = tabItems.getFirst();
                List<Object> orderedTabItems = new ArrayList<>();
                Set<String> seenTabIds = new LinkedHashSet<>();
                Set<String> seenVariantKeys = new LinkedHashSet<>();
                Set<String> validSet = new LinkedHashSet<>(tabItems);

                // Query real registered CreativeModeTab(s) for this mod's namespaces
                try {
                    var regAccess = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
                    var displayParams = new CreativeModeTab.ItemDisplayParameters(FeatureFlags.VANILLA_SET, true, regAccess);
                    for (CreativeModeTab ctab : BuiltInRegistries.CREATIVE_MODE_TAB) {
                        Identifier ctabId = BuiltInRegistries.CREATIVE_MODE_TAB.getKey(ctab);
                        if (ctabId == null || !namespaces.contains(ctabId.getNamespace())) continue;
                        try {
                            ctab.buildContents(displayParams);
                        } catch (Throwable ignored) {}
                        try {
                            ItemStack iconStack = ctab.getIconItem();
                            if (iconStack != null && !iconStack.isEmpty()) {
                                Identifier iconId = BuiltInRegistries.ITEM.getKey(iconStack.getItem());
                                if (iconId != null && !"minecraft:air".equals(iconId.toString())) {
                                    tabIcon = iconId.toString();
                                }
                            }
                            String dispName = ctab.getDisplayName().getString();
                            if (dispName != null && !dispName.isBlank() && !dispName.startsWith("itemGroup.")) {
                                tabTitle = dispName;
                            }
                            for (ItemStack ds : ctab.getDisplayItems()) {
                                if (ds == null || ds.isEmpty()) continue;
                                Identifier iid = BuiltInRegistries.ITEM.getKey(ds.getItem());
                                String idStr = iid != null ? iid.toString() : null;
                                if (idStr == null || !validSet.contains(idStr)) continue;

                                Integer dyedRgb = extractDisplayDyeColor(ds);
                                String vKey = dyedRgb != null ? (idStr + "#dye:" + dyedRgb) : idStr;
                                if (!seenVariantKeys.add(vKey)) continue;
                                seenTabIds.add(idStr);

                                if (dyedRgb != null) {
                                    Map<String, Object> stackObj = new LinkedHashMap<>();
                                    stackObj.put("id", idStr);
                                    Map<String, Object> comps = new LinkedHashMap<>();
                                    comps.put("minecraft:dyed_color", dyedRgb & 0xFFFFFF);
                                    stackObj.put("components", comps);
                                    orderedTabItems.add(stackObj);
                                } else {
                                    orderedTabItems.add(idStr);
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}

                // Only fall back to appending all registered mod items when the mod declared NO CreativeModeTab entries
                // (respects mods that intentionally hide internal/preview items like `sleeping_bag_preview` from Creative Tab!)
                if (orderedTabItems.isEmpty()) {
                    for (String idStr : tabItems) {
                        if (!seenTabIds.contains(idStr)) {
                            orderedTabItems.add(idStr);
                            seenTabIds.add(idStr);
                        }
                    }
                }

                Map<String, Object> tabJson = new LinkedHashMap<>();
                tabJson.put("title", tabTitle);
                tabJson.put("icon", tabIcon);
                tabJson.put("items", orderedTabItems);
                Path tabFile = pkgDir.resolve("data").resolve(safeId)
                    .resolve("horizon").resolve("creative_tab").resolve(safeId + ".json");
                Files.createDirectories(tabFile.getParent());
                Files.writeString(tabFile, MiniJson.stringify(tabJson) + "\n", StandardCharsets.UTF_8);
            }

            // 3. Emit MobEffect JSON declarations
            for (Identifier id : modEffects) {
                MobEffect effect = BuiltInRegistries.MOB_EFFECT.getValue(id);
                if (effect == null) continue;
                Map<String, Object> json = new LinkedHashMap<>();
                json.put("category", switch (effect.getCategory()) {
                    case BENEFICIAL -> "beneficial";
                    case HARMFUL -> "harmful";
                    case NEUTRAL -> "neutral";
                });
                json.put("color", effect.getColor() & 0xFFFFFF);
                Path file = pkgDir.resolve("data").resolve(id.getNamespace())
                    .resolve("horizon").resolve("mob_effect").resolve(id.getPath() + ".json");
                Files.createDirectories(file.getParent());
                Files.writeString(file, MiniJson.stringify(json) + "\n", StandardCharsets.UTF_8);
                allEffects.add(id.toString());
            }

            // 4. Emit MenuType JSON declarations
            for (Identifier id : modMenus) {
                Map<String, Object> json = new LinkedHashMap<>();
                json.put("slots", 27);
                json.put("data_slots", 0);
                Path file = pkgDir.resolve("data").resolve(id.getNamespace())
                    .resolve("horizon").resolve("menu").resolve(id.getPath() + ".json");
                Files.createDirectories(file.getParent());
                Files.writeString(file, MiniJson.stringify(json) + "\n", StandardCharsets.UTF_8);
                allMenus.add(id.toString());
            }

            // 5. Record BlockEntityType & DataComponentType for Rust Registrar
            for (Identifier id : modBes) {
                allBes.add(id.toString());
            }
            for (Identifier id : modComps) {
                allComps.add(id.toString());
            }

            // 6. Universal Worldgen Structure NBT & Jigsaw Template Pool translation for Horizon native worldgen
            int worldgenAdded = emitWorldgenStructuresAndPools(mod, pkgDir);
            if (worldgenAdded > 0) {
                NativeBridge.logInfo(
                    "[AutoContentHarvester] Translated " + worldgenAdded + " worldgen structure/pool addition(s) for " + safeId
                );
            }

            // 7. Universal Asset Normalization for custom NeoForge/Fabric model loaders, blockstate dispatchers,
            //    and non-vanilla item model definitions (e.g. custom `loader`, custom `items/*.json` `type`/`tints`)
            int normalizedAssets = emitNormalizedModAssets(mod, pkgDir);
            if (normalizedAssets > 0) {
                NativeBridge.logInfo(
                    "[AutoContentHarvester] Normalized " + normalizedAssets + " custom model/item/blockstate asset(s) for " + safeId
                );
            }

            // 7b. Universal Recipe & Recipe-Advancement Normalization (both NeoForge & Fabric):
            //     translates custom shaped/shapeless/smithing/smelting recipe types, strips satisfied custom
            //     load conditions, and resolves `#c:*` / non-vanilla item tags via BuiltInRegistries.ITEM
            //     so crafting tables and Horizon's Recipe Book work out of the box!
            int normalizedRecipes = emitNormalizedModRecipes(mod, pkgDir, loadedModIds);
            if (normalizedRecipes > 0) {
                NativeBridge.logInfo(
                    "[AutoContentHarvester] Normalized " + normalizedRecipes + " mod recipe/advancement file(s) for " + safeId
                );
            }

            stagedDirs.add(pkgDir.toAbsolutePath().toString());
            NativeBridge.logInfo(
                "[AutoContentHarvester] Staged " + safeId + " -> " + pkgDir
                    + " (blocks=" + modBlocks.size()
                    + ", items=" + modItems.size()
                    + ", blockEntities=" + modBes.size()
                    + ", menus=" + modMenus.size()
                    + ", components=" + modComps.size() + ")"
            );
        }

        return new HarvestResult(stagedDirs, allBlocks, allItems, allBes, allMenus, allEffects, allComps);
    }

    private static Map<String, Object> buildBlockJson(Block block, boolean hasBlockItem) {
        String templateId = chooseVanillaBlockTemplate(block);
        Block templateBlock = BuiltInRegistries.BLOCK.getValue(Identifier.parse(templateId));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("template", templateId);

        // Extract real BlockBehaviour.Properties
        Map<String, Object> props = new LinkedHashMap<>();
        BlockState defaultState = block.defaultBlockState();
        try {
            BlockBehaviour.Properties p = readProperties(block);
            if (p != null) {
                Float destroyTime = readFloatField(p, "destroyTime");
                if (destroyTime != null && Float.isFinite(destroyTime)) {
                    props.put("hardness", destroyTime);
                }
                Float resistance = readFloatField(p, "explosionResistance");
                if (resistance != null && Float.isFinite(resistance)) {
                    props.put("explosion_resistance", resistance);
                }
                Boolean reqTool = readBoolField(p, "requiresCorrectToolForDrops");
                if (reqTool != null) {
                    props.put("requires_tool", reqTool);
                }
                Boolean canOcclude = readBoolField(p, "canOcclude");
                if (canOcclude != null && !canOcclude) {
                    props.put("occludes", false);
                }
                Float friction = readFloatField(p, "friction");
                if (friction != null && Float.isFinite(friction) && Math.abs(friction - 0.6f) > 0.001f) {
                    props.put("friction", friction);
                }
                Object lightFn = readField(p, "lightEmission");
                if (lightFn instanceof ToIntFunction<?> fn) {
                    @SuppressWarnings("unchecked")
                    int light = Math.clamp(((ToIntFunction<BlockState>) fn).applyAsInt(defaultState), 0, 15);
                    if (light > 0) props.put("light", light);
                }
                Object mapColorFn = readField(p, "mapColor");
                if (mapColorFn instanceof Function<?, ?> fn) {
                    @SuppressWarnings("unchecked")
                    Object mc = ((Function<BlockState, ?>) fn).apply(defaultState);
                    if (mc instanceof MapColor color && color.id >= 0 && color.id <= 61) {
                        props.put("map_color", color.id);
                    }
                }
            }
        } catch (Throwable ignored) {
            // Keep template defaults if a custom block overrides internal property storage
        }
        if (!props.isEmpty()) {
            out.put("properties", props);
        }

        // Diff StateDefinition against template block
        if (templateBlock != null) {
            Set<String> templatePropNames = new LinkedHashSet<>();
            for (Property<?> tp : templateBlock.getStateDefinition().getProperties()) {
                templatePropNames.add(tp.getName());
            }
            Map<String, Object> extraProps = new LinkedHashMap<>();
            Map<String, Object> defaultStateMap = new LinkedHashMap<>();
            BlockState templateDefault = templateBlock.defaultBlockState();

            for (Property<?> prop : block.getStateDefinition().getProperties()) {
                String name = prop.getName();
                if (!isValidStateName(name)) continue;
                String defVal = valueName(prop, defaultState.getValue(prop));
                if (!templatePropNames.contains(name)) {
                    Map<String, Object> sp = new LinkedHashMap<>();
                    if (prop instanceof BooleanProperty) {
                        sp.put("type", "boolean");
                    } else {
                        sp.put("type", "enum");
                        List<String> vals = new ArrayList<>();
                        for (Comparable<?> v : prop.getPossibleValues()) {
                            vals.add(valueName(prop, v));
                        }
                        sp.put("values", vals);
                    }
                    extraProps.put(name, sp);
                    defaultStateMap.put(name, defVal);
                } else {
                    Property<?> tProp = templateBlock.getStateDefinition().getProperty(name);
                    if (tProp != null) {
                        String tDef = valueName(tProp, templateDefault.getValue(tProp));
                        if (!defVal.equals(tDef)) {
                            defaultStateMap.put(name, defVal);
                        }
                    }
                }
            }
            if (!extraProps.isEmpty()) out.put("state_properties", extraProps);
            if (!defaultStateMap.isEmpty()) out.put("default_state", defaultStateMap);
        }

        // Extract non-full-cube VoxelShape & CollisionShape automatically for generic stone-template blocks
        if ("minecraft:stone".equals(templateId)) {
            try {
                VoxelShape shape = defaultState.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                VoxelShape colShape = defaultState.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
                if (shape != null) {
                    List<AABB> aabbs = shape.toAabbs();
                    boolean fullCube = aabbs.size() == 1
                        && aabbs.getFirst().minX == 0.0 && aabbs.getFirst().minY == 0.0 && aabbs.getFirst().minZ == 0.0
                        && aabbs.getFirst().maxX == 1.0 && aabbs.getFirst().maxY == 1.0 && aabbs.getFirst().maxZ == 1.0;
                    if (!fullCube) {
                        List<List<Double>> boxes = new ArrayList<>();
                        for (AABB box : aabbs) {
                            boxes.add(List.of(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ));
                        }
                        Map<String, Object> shapes = new LinkedHashMap<>();
                        shapes.put("default", boxes);
                        out.put("shapes", shapes);
                    }
                }
                if (colShape != null) {
                    List<AABB> colAabbs = colShape.toAabbs();
                    boolean fullCol = colAabbs.size() == 1
                        && colAabbs.getFirst().minX == 0.0 && colAabbs.getFirst().minY == 0.0 && colAabbs.getFirst().minZ == 0.0
                        && colAabbs.getFirst().maxX == 1.0 && colAabbs.getFirst().maxY == 1.0 && colAabbs.getFirst().maxZ == 1.0;
                    if (!fullCol) {
                        List<List<Double>> boxes = new ArrayList<>();
                        for (AABB box : colAabbs) {
                            boxes.add(List.of(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ));
                        }
                        Map<String, Object> cshapes = new LinkedHashMap<>();
                        cshapes.put("default", boxes);
                        out.put("collision_shapes", cshapes);
                    }
                }
            } catch (Throwable ignored) {
                // Dynamic shape relying on live BlockGetter -> keep template shape
            }
        }

        out.put("item", hasBlockItem);
        return out;
    }

    private static Map<String, Object> buildItemJson(Item item) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("template", "minecraft:stick");
        Map<String, Object> components = new LinkedHashMap<>();
        try {
            int maxStack = item.getDefaultMaxStackSize();
            if (maxStack > 0 && maxStack <= 99 && maxStack != 64) {
                out.put("max_stack_size", maxStack);
            }
            Rarity rarity = item.components().get(net.minecraft.core.component.DataComponents.RARITY);
            if (rarity != null && rarity != Rarity.COMMON) {
                out.put("rarity", rarity.name().toLowerCase(Locale.ROOT));
            }
            Integer maxDamage = item.components().get(net.minecraft.core.component.DataComponents.MAX_DAMAGE);
            if (maxDamage != null && maxDamage > 0 && maxStack == 1) {
                components.put("minecraft:max_damage", maxDamage);
            }
            ItemStack defStack = item.getDefaultInstance();
            if (defStack != null && !defStack.isEmpty() && item.isFoil(defStack)) {
                components.put("minecraft:enchantment_glint_override", true);
            }
        } catch (Throwable ignored) {
            // Components not bound for a synthetic item -> keep template defaults
        }
        if (!components.isEmpty()) {
            out.put("components", components);
        }
        if (item instanceof BlockItem bi) {
            Identifier blockId = BuiltInRegistries.BLOCK.getKey(bi.getBlock());
            if (blockId != null) {
                out.put("block", blockId.toString());
            }
        }
        return out;
    }

    private static String chooseVanillaBlockTemplate(Block block) {
        if (block instanceof DoorBlock) return "minecraft:oak_door";
        if (block instanceof TrapDoorBlock) return "minecraft:oak_trapdoor";
        if (block instanceof SlabBlock) return "minecraft:stone_slab";
        if (block instanceof StairBlock) return "minecraft:stone_stairs";
        if (block instanceof FenceBlock) return "minecraft:oak_fence";
        if (block instanceof FenceGateBlock) return "minecraft:oak_fence_gate";
        if (block instanceof WallBlock) return "minecraft:cobblestone_wall";
        if (block instanceof ButtonBlock) return "minecraft:stone_button";
        if (block instanceof PressurePlateBlock) return "minecraft:stone_pressure_plate";
        if (block instanceof RotatedPillarBlock) return "minecraft:oak_log";
        if (block instanceof HorizontalDirectionalBlock) return "minecraft:furnace";
        if (block instanceof CarpetBlock) return "minecraft:white_carpet";
        if (block instanceof LanternBlock) return "minecraft:lantern";
        if (block instanceof TorchBlock) return "minecraft:torch";
        if (block instanceof FallingBlock) return "minecraft:sand";
        return "minecraft:stone";
    }

    private static void writeManifest(
        Path path,
        String safeId,
        ModJarInfo mod,
        List<String> extraNamespaces,
        String sha512
    ) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("id = ").append(tomlString(safeId)).append('\n');
        sb.append("name = ").append(tomlString(mod.name().isEmpty() ? safeId : mod.name())).append('\n');
        String semver = sanitizeSemver(mod.version());
        sb.append("version = ").append(tomlString(semver)).append('\n');
        if (!mod.description().isEmpty()) {
            sb.append("description = ").append(tomlString(mod.description())).append('\n');
        }
        sb.append("api = \"0.2\"\n");
        sb.append("side = \"both\"\n");
        sb.append("capabilities = [\"registries\"]\n");
        if (!extraNamespaces.isEmpty()) {
            sb.append("namespaces = [");
            for (int i = 0; i < extraNamespaces.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(tomlString(extraNamespaces.get(i)));
            }
            sb.append("]\n");
        }
        sb.append('\n');
        sb.append("[[jar]]\n");
        sb.append("id = ").append(tomlString(mod.modId())).append('\n');
        sb.append("version = ").append(tomlString(semver)).append('\n');
        sb.append("sha512 = ").append(tomlString(sha512)).append('\n');
        Files.writeString(path, sb.toString(), StandardCharsets.UTF_8);
    }

    private static String sanitizeSemver(String raw) {
        if (raw == null || raw.isBlank()) return "1.0.0";
        String s = raw.trim();
        // Extract leading dot-separated numeric segments (e.g. "26.3.0.4" -> "26.3.0+4")
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("^(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(.*)$")
            .matcher(s);
        if (!m.matches()) return "1.0.0";
        String maj = m.group(1);
        String min = m.group(2) != null ? m.group(2) : "0";
        String pat = m.group(3) != null ? m.group(3) : "0";
        String rest = m.group(4) != null ? m.group(4) : "";
        if (rest.isEmpty()) {
            return maj + "." + min + "." + pat;
        }
        // Sanitize any remaining suffix into valid SemVer build metadata (+...)
        String cleanRest = rest.replaceAll("[^0-9A-Za-z.-]", "-").replaceAll("^[.+\\-]+", "");
        if (cleanRest.isEmpty()) {
            return maj + "." + min + "." + pat;
        }
        return maj + "." + min + "." + pat + "+" + cleanRest;
    }

    private static String tomlString(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static <T> Map<String, List<Identifier>> groupNewByNamespace(Registry<T> reg, Set<Identifier> baseline) {
        Map<String, List<Identifier>> out = new LinkedHashMap<>();
        // Iterate the registry in registration order (byId 0..N) instead of unordered HashSet keySet()!
        for (T val : reg) {
            Identifier id = reg.getKey(val);
            if (id == null || baseline.contains(id)) continue;
            if ("minecraft".equals(id.getNamespace())) continue;
            out.computeIfAbsent(id.getNamespace(), k -> new ArrayList<>()).add(id);
        }
        return out;
    }

    private static List<Identifier> collectForNamespaces(Map<String, List<Identifier>> byNs, Set<String> namespaces) {
        List<Identifier> out = new ArrayList<>();
        for (String ns : namespaces) {
            List<Identifier> list = byNs.get(ns);
            if (list != null) out.addAll(list);
        }
        return out;
    }

    private static BlockBehaviour.Properties readProperties(Block block) {
        Class<?> c = block.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField("properties");
                f.setAccessible(true);
                Object v = f.get(block);
                if (v instanceof BlockBehaviour.Properties p) return p;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static Object readField(Object obj, String name) {
        try {
            Field f = obj.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(obj);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Float readFloatField(Object obj, String name) {
        Object v = readField(obj, name);
        return v instanceof Float f ? f : null;
    }

    private static Boolean readBoolField(Object obj, String name) {
        Object v = readField(obj, name);
        return v instanceof Boolean b ? b : null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String valueName(Property prop, Comparable val) {
        return prop.getName(val);
    }

    private static String sanitizeHorizonModId(String id) {
        StringBuilder sb = new StringBuilder();
        String lower = id.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length() && sb.length() < 64; i++) {
            char c = lower.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_') {
                sb.append(c);
            } else if (c == '-' || c == '.') {
                sb.append('_');
            }
        }
        return sb.isEmpty() ? "java_mod" : sb.toString();
    }

    private static boolean isValidNamespace(String ns) {
        if (ns == null || ns.isEmpty()) return false;
        for (int i = 0; i < ns.length(); i++) {
            char c = ns.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidStateName(String s) {
        if (s == null || s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) return false;
        }
        return true;
    }

    private static String sha512Hex(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-512");
            byte[] data = Files.readAllBytes(file);
            byte[] digest = md.digest(data);
            StringBuilder sb = new StringBuilder(128);
            for (byte b : digest) {
                sb.append(String.format("%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IOException("Failed hashing " + file, e);
        }
    }

    private static void deleteRecursive(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var stream = Files.walk(dir)) {
            List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
            for (Path p : paths) Files.deleteIfExists(p);
        }
    }

    private static final Set<String> VANILLA_DISPLAY_SLOTS = Set.of(
        "thirdperson_righthand", "thirdperson_lefthand",
        "firstperson_righthand", "firstperson_lefthand",
        "gui", "head", "ground", "fixed"
    );

    /**
     * Universally normalizes custom mod assets in `assets/<ns>/{items,blockstates,models}/**.json`
     * so Horizon's vanilla-compatible asset loader renders items and blocks that use NeoForge/Fabric
     * custom model loaders (`"loader"`), custom blockstate dispatchers (`"type"`), or custom client
     * item definitions (`items/*.json` non-vanilla `"type"` / `"tints"`).
     *
     * Only writes `.hmod` override files when a non-vanilla extension is actually detected.
     */
    @SuppressWarnings("unchecked")
    private static int emitNormalizedModAssets(ModJarInfo mod, Path pkgDir) {
        if (mod == null || mod.jarPath() == null || !Files.isRegularFile(mod.jarPath())) return 0;
        int written = 0;
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(mod.jarPath().toFile())) {
            Set<String> allEntries = new LinkedHashSet<>();
            List<java.util.jar.JarEntry> itemEntries = new ArrayList<>();
            List<java.util.jar.JarEntry> modelEntries = new ArrayList<>();
            List<java.util.jar.JarEntry> blockstateEntries = new ArrayList<>();
            var en = jar.entries();
            while (en.hasMoreElements()) {
                java.util.jar.JarEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                allEntries.add(name);
                if (name.startsWith("assets/") && name.endsWith(".json")) {
                    if (name.contains("/items/")) itemEntries.add(e);
                    else if (name.contains("/models/")) modelEntries.add(e);
                    else if (name.contains("/blockstates/")) blockstateEntries.add(e);
                }
            }

            // Pass 1: Client item definitions (also collect default custom tint colors for referenced block models)
            Map<String, Map<Integer, Integer>> blockModelDefaultTints = new LinkedHashMap<>();
            for (java.util.jar.JarEntry e : itemEntries) {
                String name = e.getName();
                Map<String, Object> doc = readJarJsonObject(jar, name);
                if (doc == null) continue;
                collectDefaultBlockTints(doc, blockModelDefaultTints);
                if (normalizeClientItemDefinition(name, doc, jar, pkgDir)) {
                    Path out = pkgDir.resolve(name);
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, MiniJson.stringify(doc) + "\n", StandardCharsets.UTF_8);
                    written++;
                }
            }

            // Pass 2: Models (normalize custom loaders + emit tinted block-only variants for tinted block models)
            Map<String, Map<String, Object>> blockModelDocs = new LinkedHashMap<>();
            Map<String, String> blockModelPaths = new LinkedHashMap<>();
            for (java.util.jar.JarEntry e : modelEntries) {
                String name = e.getName();
                Map<String, Object> doc = readJarJsonObject(jar, name);
                if (doc == null) continue;
                if (normalizeModelDefinition(name, doc, allEntries, jar)) {
                    Path out = pkgDir.resolve(name);
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, MiniJson.stringify(doc) + "\n", StandardCharsets.UTF_8);
                    written++;
                }
                int mIdx = name.indexOf("/models/block/");
                if (mIdx > "assets/".length()) {
                    String ns = name.substring("assets/".length(), mIdx);
                    String rel = name.substring(mIdx + "/models/".length(), name.length() - 5);
                    String modelId = ns + ":" + rel;
                    blockModelDocs.put(modelId, doc);
                    blockModelPaths.put(modelId, name);
                }
            }

            Set<String> tintedBlockModels = new LinkedHashSet<>();
            if (!blockModelDefaultTints.isEmpty()) {
                written += emitBakedTintedBlockModels(
                    blockModelDocs, blockModelPaths, blockModelDefaultTints, jar, pkgDir, tintedBlockModels
                );
            }

            // Pass 3: Blockstates (strip custom variant types + point tinted blocks to their `_block_tinted` model)
            for (java.util.jar.JarEntry e : blockstateEntries) {
                String name = e.getName();
                Map<String, Object> doc = readJarJsonObject(jar, name);
                if (doc == null) continue;
                if (normalizeBlockstateDefinition(doc, tintedBlockModels)) {
                    Path out = pkgDir.resolve(name);
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, MiniJson.stringify(doc) + "\n", StandardCharsets.UTF_8);
                    written++;
                }
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[AutoContentHarvester] Asset normalization warning for " + mod.modId() + ": " + t);
        }
        return written;
    }

    @SuppressWarnings("unchecked")
    private static void collectDefaultBlockTints(Map<String, Object> itemDoc, Map<String, Map<Integer, Integer>> out) {
        if (!(itemDoc.get("model") instanceof Map<?, ?> mRaw)) return;
        collectDefaultBlockTintsFromNode((Map<String, Object>) mRaw, out);
    }

    @SuppressWarnings("unchecked")
    private static void collectDefaultBlockTintsFromNode(Map<String, Object> node, Map<String, Map<Integer, Integer>> out) {
        Object ref = node.get("base");
        if (!(ref instanceof String)) ref = node.get("model");
        if (ref instanceof String modelId && modelId.contains(":block/") && node.get("tints") instanceof List<?> tints) {
            Map<Integer, Integer> colorMap = new LinkedHashMap<>();
            for (int i = 0; i < tints.size(); i++) {
                if (tints.get(i) instanceof Map<?, ?> tm) {
                    Object def = tm.get("default");
                    if (def == null) def = tm.get("value");
                    if (def instanceof Number n) {
                        int rgb = n.intValue() & 0xFFFFFF;
                        if (rgb != 0xFFFFFF) {
                            colorMap.put(i, rgb);
                        }
                    }
                }
            }
            if (!colorMap.isEmpty()) {
                out.putIfAbsent(modelId, colorMap);
            }
        }
        for (String childKey : new String[] { "fallback", "on_true", "on_false" }) {
            if (node.get(childKey) instanceof Map<?, ?> cm) {
                collectDefaultBlockTintsFromNode((Map<String, Object>) cm, out);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static int emitBakedTintedBlockModels(
        Map<String, Map<String, Object>> blockModelDocs,
        Map<String, String> blockModelPaths,
        Map<String, Map<Integer, Integer>> blockModelDefaultTints,
        java.util.jar.JarFile jar,
        Path pkgDir,
        Set<String> outTintedBlockModels
    ) {
        int count = 0;
        Map<String, String> bakedTextureCache = new LinkedHashMap<>();

        // Pass 2a: Base block models that carry `elements` with `tintindex`
        for (var entry : blockModelDocs.entrySet()) {
            String modelId = entry.getKey();
            Map<String, Object> origDoc = entry.getValue();
            Map<Integer, Integer> tints = blockModelDefaultTints.get(modelId);
            if (tints == null || tints.isEmpty()) continue;
            if (!(origDoc.get("elements") instanceof List<?>) || !(origDoc.get("textures") instanceof Map<?, ?>)) continue;

            Map<String, Object> copy = MiniJson.parseObject(MiniJson.stringify(origDoc));
            Map<String, Object> textures = (Map<String, Object>) copy.get("textures");
            List<Object> elements = (List<Object>) copy.get("elements");

            // Map texture variable (e.g. "cloth") -> tint color from faces referencing "#cloth" with `tintindex`
            Map<String, Integer> texKeyToRgb = new LinkedHashMap<>();
            boolean anyFaceBaked = false;
            for (Object elObj : elements) {
                if (!(elObj instanceof Map<?, ?> el) || !(el.get("faces") instanceof Map<?, ?> faces)) continue;
                for (Object fObj : faces.values()) {
                    if (!(fObj instanceof Map<?, ?> fRaw)) continue;
                    Map<String, Object> face = (Map<String, Object>) fRaw;
                    if (!(face.get("tintindex") instanceof Number tiNum)) continue;
                    Integer rgb = tints.get(tiNum.intValue());
                    if (rgb == null) continue;
                    if (face.get("texture") instanceof String texRef && texRef.startsWith("#")) {
                        texKeyToRgb.putIfAbsent(texRef.substring(1), rgb);
                    }
                    face.remove("tintindex");
                    anyFaceBaked = true;
                }
            }
            if (!anyFaceBaked || texKeyToRgb.isEmpty()) continue;

            Map<String, String> origTexToTinted = new LinkedHashMap<>();
            boolean anyTexBaked = false;
            for (var te : texKeyToRgb.entrySet()) {
                String texKey = te.getKey();
                int rgb = te.getValue();
                if (!(textures.get(texKey) instanceof String origTexId) || origTexId.startsWith("#")) continue;
                String tintedTexId = bakeTintedTexturePng(origTexId, rgb, jar, pkgDir, bakedTextureCache);
                if (tintedTexId != null) {
                    textures.put(texKey, tintedTexId);
                    origTexToTinted.put(origTexId, tintedTexId);
                    anyTexBaked = true;
                }
            }
            if (!anyTexBaked) continue;
            if (textures.get("particle") instanceof String pTex && origTexToTinted.containsKey(pTex)) {
                textures.put("particle", origTexToTinted.get(pTex));
            }

            try {
                String entryPath = blockModelPaths.get(modelId);
                String tintedPath = entryPath.substring(0, entryPath.length() - 5) + "_block_tinted.json";
                Path out = pkgDir.resolve(tintedPath);
                Files.createDirectories(out.getParent());
                Files.writeString(out, MiniJson.stringify(copy) + "\n", StandardCharsets.UTF_8);
                outTintedBlockModels.add(modelId);
                count++;
            } catch (Throwable ignored) {}
        }

        // Pass 2b: Child block models inheriting from a tinted parent (e.g. tier variants with different clips/overlays)
        boolean progress = true;
        while (progress) {
            progress = false;
            for (var entry : blockModelDocs.entrySet()) {
                String modelId = entry.getKey();
                if (outTintedBlockModels.contains(modelId)) continue;
                Map<String, Object> origDoc = entry.getValue();
                if (!(origDoc.get("parent") instanceof String parentId) || !outTintedBlockModels.contains(parentId)) {
                    continue;
                }
                try {
                    Map<String, Object> copy = MiniJson.parseObject(MiniJson.stringify(origDoc));
                    copy.put("parent", parentId + "_block_tinted");
                    String entryPath = blockModelPaths.get(modelId);
                    String tintedPath = entryPath.substring(0, entryPath.length() - 5) + "_block_tinted.json";
                    Path out = pkgDir.resolve(tintedPath);
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, MiniJson.stringify(copy) + "\n", StandardCharsets.UTF_8);
                    outTintedBlockModels.add(modelId);
                    count++;
                    progress = true;
                } catch (Throwable ignored) {}
            }
        }
        return count;
    }

    /**
     * Universally normalizes NeoForge & Fabric recipes (`data/<ns>/recipe/*.json`) and recipe unlock
     * advancements (`data/<ns>/advancement/recipes/*.json`) into standard MC 26.4 vanilla JSON so
     * Horizon's crafting table and Recipe Book load and craft them natively.
     */
    @SuppressWarnings("unchecked")
    private static int emitNormalizedModRecipes(ModJarInfo mod, Path pkgDir, Set<String> loadedModIds) {
        if (mod == null || mod.jarPath() == null || !Files.isRegularFile(mod.jarPath())) return 0;
        int written = 0;
        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(mod.jarPath().toFile())) {
            var en = jar.entries();
            while (en.hasMoreElements()) {
                java.util.jar.JarEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (!name.startsWith("data/") || !name.endsWith(".json")) continue;
                boolean isRecipe = name.contains("/recipe/");
                boolean isRecipeAdv = name.contains("/advancement/recipes/");
                if (!isRecipe && !isRecipeAdv) continue;

                Map<String, Object> doc = readJarJsonObject(jar, name);
                if (doc == null) continue;

                boolean changed = false;
                boolean hasConditions = doc.containsKey("neoforge:conditions") || doc.containsKey("fabric:load_conditions");
                if (hasConditions) {
                    if (!evaluateLoadConditions(doc.get("neoforge:conditions"), loadedModIds)
                        || !evaluateLoadConditions(doc.get("fabric:load_conditions"), loadedModIds)) {
                        continue; // Unsatisfied mod_loaded / disabled condition -> leave to Horizon to skip
                    }
                    doc.remove("neoforge:conditions");
                    doc.remove("fabric:load_conditions");
                    changed = true;
                }

                if (isRecipe) {
                    Boolean recipeOk = normalizeRecipeDoc(doc);
                    if (recipeOk == null) {
                        continue; // Missing tag / unknown item / custom non-standard recipe (e.g. dynamic dye)
                    }
                    if (recipeOk) changed = true;
                } else if (isRecipeAdv) {
                    if (normalizeRecipeAdvancementDoc(doc)) {
                        changed = true;
                    }
                }

                if (changed) {
                    Path out = pkgDir.resolve(name);
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, MiniJson.stringify(doc) + "\n", StandardCharsets.UTF_8);
                    written++;
                }
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[AutoContentHarvester] Recipe normalization warning for " + mod.modId() + ": " + t);
        }
        return written;
    }

    @SuppressWarnings("unchecked")
    private static boolean evaluateLoadConditions(Object condObj, Set<String> loadedModIds) {
        if (condObj == null) return true;
        if (condObj instanceof List<?> list) {
            for (Object item : list) {
                if (!evaluateSingleCondition(item, loadedModIds)) return false;
            }
            return true;
        }
        return evaluateSingleCondition(condObj, loadedModIds);
    }

    @SuppressWarnings("unchecked")
    private static boolean evaluateSingleCondition(Object obj, Set<String> loadedModIds) {
        if (!(obj instanceof Map<?, ?> raw)) return true;
        Map<String, Object> m = (Map<String, Object>) raw;
        String type = m.get("type") instanceof String ts ? ts
            : (m.get("condition") instanceof String cs ? cs : "");
        if (type.isEmpty()) return true;
        String lower = type.toLowerCase(Locale.ROOT);
        if (lower.endsWith(":false")) return false;
        if (lower.endsWith(":true")) return true;
        if (lower.endsWith(":mod_loaded")) {
            Object modid = m.get("modid");
            return modid instanceof String s && loadedModIds.contains(s.toLowerCase(Locale.ROOT));
        }
        if (lower.endsWith(":all_mods_loaded")) {
            if (m.get("values") instanceof List<?> vals) {
                for (Object v : vals) {
                    if (!(v instanceof String s) || !loadedModIds.contains(s.toLowerCase(Locale.ROOT))) return false;
                }
            }
            return true;
        }
        if (lower.endsWith(":any_mod_loaded")) {
            if (m.get("values") instanceof List<?> vals) {
                for (Object v : vals) {
                    if (v instanceof String s && loadedModIds.contains(s.toLowerCase(Locale.ROOT))) return true;
                }
                return false;
            }
            return true;
        }
        if (lower.endsWith(":not")) {
            return !evaluateSingleCondition(m.get("value"), loadedModIds);
        }
        if (lower.endsWith(":and")) {
            return evaluateLoadConditions(m.get("values"), loadedModIds);
        }
        if (lower.endsWith(":or")) {
            if (m.get("values") instanceof List<?> vals) {
                for (Object v : vals) {
                    if (evaluateSingleCondition(v, loadedModIds)) return true;
                }
                return false;
            }
            return true;
        }
        if (m.get("itemRegistryName") instanceof String itemReg) {
            Identifier id = Identifier.tryParse(itemReg);
            return id != null && BuiltInRegistries.ITEM.containsKey(id);
        }
        return true;
    }

    /**
     * Resolves non-vanilla `#c:*` / `#mod:*` item tags inside recipe advancement criteria
     * (`criteria.*.conditions.items[*].items`) so picking up modded/tagged items in Survival
     * unlocks the recipe in Horizon's Recipe Book cleanly.
     */
    @SuppressWarnings("unchecked")
    private static boolean normalizeRecipeAdvancementDoc(Map<String, Object> doc) {
        if (!(doc.get("criteria") instanceof Map<?, ?> criteria)) return false;
        boolean changed = false;
        for (Object critObj : criteria.values()) {
            if (!(critObj instanceof Map<?, ?> crit)) continue;
            if (!(crit.get("conditions") instanceof Map<?, ?> cond)) continue;
            if (!(cond.get("items") instanceof List<?> predicates)) continue;
            for (Object predObj : predicates) {
                if (!(predObj instanceof Map<?, ?> rawPred)) continue;
                Map<String, Object> pred = (Map<String, Object>) rawPred;
                Object itemsVal = pred.get("items");
                if (itemsVal == null) continue;
                Object resolved = resolveIngredientForHorizon(itemsVal);
                if (resolved != null && resolved != itemsVal) {
                    pred.put("items", resolved);
                    changed = true;
                }
            }
        }
        return changed;
    }

    /**
     * Normalizes one recipe JSON document.
     * Returns Boolean.TRUE if modified, Boolean.FALSE if valid unchanged, or null if unusable/skip.
     */
    @SuppressWarnings("unchecked")
    private static Boolean normalizeRecipeDoc(Map<String, Object> doc) {
        if (!(doc.get("type") instanceof String type) || type.isBlank()) return null;
        boolean changed = false;

        if (isNonVanillaId(type)) {
            if (doc.get("pattern") instanceof List<?> && doc.get("key") instanceof Map<?, ?> && doc.containsKey("result")) {
                doc.put("type", "minecraft:crafting_shaped");
                changed = true;
            } else if (doc.get("ingredients") instanceof List<?> && doc.containsKey("result")) {
                doc.put("type", "minecraft:crafting_shapeless");
                changed = true;
            } else if (doc.containsKey("base") && doc.containsKey("addition") && doc.containsKey("result")) {
                doc.put("type", "minecraft:smithing_transform");
                changed = true;
            } else if (doc.containsKey("ingredient") && doc.containsKey("result")
                && (doc.containsKey("cookingtime") || doc.containsKey("experience"))) {
                doc.put("type", "minecraft:smelting");
                changed = true;
            } else {
                // Dynamic special serializer (e.g. dye/clone/repair with no static pattern/result)
                return null;
            }
        }

        String finalType = String.valueOf(doc.get("type"));
        if (("minecraft:crafting_shaped".equals(finalType) || "minecraft:crafting_shapeless".equals(finalType))
            && !doc.containsKey("category")) {
            doc.put("category", "misc");
            changed = true;
        }

        // Validate result item exists in BuiltInRegistries.ITEM
        Object resObj = doc.get("result");
        if (resObj instanceof Map<?, ?> rm && rm.get("id") instanceof String resId) {
            Identifier rid = Identifier.tryParse(resId);
            if (rid == null || !BuiltInRegistries.ITEM.containsKey(rid)) return null;
        } else if (resObj instanceof String resId) {
            Identifier rid = Identifier.tryParse(resId);
            if (rid == null || !BuiltInRegistries.ITEM.containsKey(rid)) return null;
        }

        // Resolve non-vanilla `#c:*` / `#mod:*` tags and validate all ingredients
        if (doc.get("key") instanceof Map<?, ?> rawKey) {
            Map<String, Object> keyMap = (Map<String, Object>) rawKey;
            for (var ke : new ArrayList<>(keyMap.entrySet())) {
                Object resolved = resolveIngredientForHorizon(ke.getValue());
                if (resolved == null) return null;
                if (resolved != ke.getValue()) {
                    keyMap.put(ke.getKey(), resolved);
                    changed = true;
                }
            }
        }
        if (doc.get("ingredients") instanceof List<?> rawIngs) {
            List<Object> ings = (List<Object>) rawIngs;
            for (int i = 0; i < ings.size(); i++) {
                Object orig = ings.get(i);
                Object resolved = resolveIngredientForHorizon(orig);
                if (resolved == null) return null;
                if (resolved != orig) {
                    ings.set(i, resolved);
                    changed = true;
                }
            }
        }
        for (String field : new String[] { "ingredient", "template", "base", "addition" }) {
            if (doc.containsKey(field)) {
                Object orig = doc.get(field);
                Object resolved = resolveIngredientForHorizon(orig);
                if (resolved == null) return null;
                if (resolved != orig) {
                    doc.put(field, resolved);
                    changed = true;
                }
            }
        }

        return changed;
    }

    /**
     * Resolves non-vanilla `#<ns>:<path>` item tags (such as NeoForge/Fabric `#c:ingots/iron`,
     * `#c:chests/wooden`, `#c:nuggets/gold`) into explicit item ID(s) from BuiltInRegistries.ITEM
     * so Horizon can craft and display them without requiring NeoForge/Fabric tag packs.
     * Returns the same reference if unchanged, a new value if resolved, or null if invalid/empty.
     */
    private static Object resolveIngredientForHorizon(Object ing) {
        if (ing instanceof String s) {
            if (s.startsWith("#")) {
                String tagName = s.substring(1);
                if (tagName.startsWith("minecraft:") || !tagName.contains(":")) {
                    return s; // Vanilla tag natively supported by Horizon
                }
                List<String> members = resolveItemTagMembers(tagName);
                if (members.isEmpty()) return null;
                return members.size() == 1 ? members.getFirst() : members;
            }
            Identifier id = Identifier.tryParse(s);
            return (id != null && BuiltInRegistries.ITEM.containsKey(id)) ? s : null;
        }
        if (ing instanceof List<?> list) {
            if (list.isEmpty()) return null;
            List<Object> out = new ArrayList<>();
            boolean anyChanged = false;
            for (Object el : list) {
                Object r = resolveIngredientForHorizon(el);
                if (r == null) continue;
                if (r != el) anyChanged = true;
                if (r instanceof List<?> sub) out.addAll(sub);
                else out.add(r);
            }
            if (out.isEmpty()) return null;
            return anyChanged ? (out.size() == 1 ? out.getFirst() : out) : ing;
        }
        if (ing instanceof Map<?, ?> m) {
            // Legacy/compound ingredient wrapper (e.g. {"item": "..."} or {"tag": "..."})
            if (m.get("item") instanceof String itemStr) {
                return resolveIngredientForHorizon(itemStr);
            }
            if (m.get("tag") instanceof String tagStr) {
                return resolveIngredientForHorizon("#" + tagStr);
            }
            return ing;
        }
        return ing;
    }

    private static List<String> resolveItemTagMembers(String tagName) {
        List<String> out = new ArrayList<>();
        try {
            Identifier tid = Identifier.tryParse(tagName);
            if (tid == null) return out;
            net.minecraft.tags.TagKey<Item> tk = net.minecraft.tags.TagKey.create(net.minecraft.core.registries.Registries.ITEM, tid);
            var namedOpt = BuiltInRegistries.ITEM.get(tk);
            if (namedOpt.isEmpty()) return out;
            Set<String> seen = new LinkedHashSet<>();
            for (var holder : namedOpt.get()) {
                Identifier itemId = holder.unwrapKey().map(k -> k.identifier()).orElse(null);
                if (itemId == null) {
                    itemId = BuiltInRegistries.ITEM.getKey(holder.value());
                }
                if (itemId != null && !"minecraft:air".equals(itemId.toString())) {
                    seen.add(itemId.toString());
                }
            }
            out.addAll(seen);
        } catch (Throwable ignored) {}
        return out;
    }

    private static String bakeTintedTexturePng(
        String texId,
        int rgb,
        java.util.jar.JarFile jar,
        Path pkgDir,
        Map<String, String> cache
    ) {
        String hex = String.format("%06x", rgb & 0xFFFFFF);
        String cacheKey = texId + "#" + hex;
        if (cache.containsKey(cacheKey)) return cache.get(cacheKey);
        int colon = texId.indexOf(':');
        if (colon <= 0) return null;
        String ns = texId.substring(0, colon);
        String rel = texId.substring(colon + 1);
        String jarPath = "assets/" + ns + "/textures/" + rel + ".png";
        java.util.jar.JarEntry e = jar.getJarEntry(jarPath);
        if (e == null) return null;
        try (var in = jar.getInputStream(e)) {
            java.awt.image.BufferedImage src = javax.imageio.ImageIO.read(in);
            if (src == null) return null;
            int w = src.getWidth();
            int h = src.getHeight();
            java.awt.image.BufferedImage dst = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            int tr = (rgb >> 16) & 0xFF;
            int tg = (rgb >> 8) & 0xFF;
            int tb = rgb & 0xFF;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int px = src.getRGB(x, y);
                    int a = (px >>> 24) & 0xFF;
                    int r = (((px >> 16) & 0xFF) * tr) / 255;
                    int g = (((px >> 8) & 0xFF) * tg) / 255;
                    int b = ((px & 0xFF) * tb) / 255;
                    dst.setRGB(x, y, (a << 24) | (r << 16) | (g << 8) | b);
                }
            }
            String tintedRel = rel + "_btint_" + hex;
            Path out = pkgDir.resolve("assets/" + ns + "/textures/" + tintedRel + ".png");
            Files.createDirectories(out.getParent());
            javax.imageio.ImageIO.write(dst, "PNG", out.toFile());
            String tintedId = ns + ":" + tintedRel;
            cache.put(cacheKey, tintedId);
            return tintedId;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean normalizeClientItemDefinition(
        String entryPath,
        Map<String, Object> doc,
        java.util.jar.JarFile jar,
        Path pkgDir
    ) {
        Object modelObj = doc.get("model");
        if (modelObj instanceof Map<?, ?> m) {
            return normalizeItemModelNode(entryPath, (Map<String, Object>) m, jar, pkgDir);
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static boolean normalizeItemModelNode(
        String entryPath,
        Map<String, Object> node,
        java.util.jar.JarFile jar,
        Path pkgDir
    ) {
        boolean changed = false;
        Object typeObj = node.get("type");
        if (typeObj instanceof String type && isNonVanillaId(type)) {
            Object baseRef = node.get("base");
            if (!(baseRef instanceof String)) baseRef = node.get("model");
            // Universally composite `neoforge:fluid_container` (e.g. xp_bucket, modded fluid buckets)
            // using the fluid's real texture masked by NeoForge's bucket_fluid mask over minecraft:item/bucket!
            if (!(baseRef instanceof String) && "neoforge:fluid_container".equals(type)) {
                String generatedModel = tryGenerateFluidBucketModel(entryPath, node, jar, pkgDir);
                if (generatedModel != null) {
                    baseRef = generatedModel;
                } else if (node.get("textures") instanceof Map<?, ?> texMap
                    && texMap.get("base") instanceof String texBase && !texBase.isBlank()) {
                    baseRef = texBase;
                }
            }
            if (baseRef instanceof String modelId && !modelId.isBlank()) {
                Object tints = node.get("tints");
                node.clear();
                node.put("type", "minecraft:model");
                node.put("model", modelId);
                if (tints != null) node.put("tints", tints);
                changed = true;
            }
        }

        // Normalize non-vanilla tint sources -> minecraft:dye (index 0 with default color so Creative Tab dye variants
        // tint cleanly!) or minecraft:constant using their declared `default` color
        Object tintsObj = node.get("tints");
        if (tintsObj instanceof List<?> rawList) {
            List<Object> list = (List<Object>) rawList;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i) instanceof Map<?, ?> tm) {
                    Map<String, Object> tint = (Map<String, Object>) tm;
                    Object tType = tint.get("type");
                    if (tType instanceof String ts && isNonVanillaId(ts)) {
                        Object def = tint.get("default");
                        long val = (def instanceof Number n) ? n.longValue() : -1L;
                        Map<String, Object> replacement = new LinkedHashMap<>();
                        if (i == 0 && def instanceof Number) {
                            replacement.put("type", "minecraft:dye");
                            replacement.put("default", val);
                        } else {
                            replacement.put("type", "minecraft:constant");
                            replacement.put("value", val);
                        }
                        list.set(i, replacement);
                        changed = true;
                    }
                }
            }
        }

        // Recurse into composite / conditional / select / range_dispatch child item models
        for (String childKey : new String[] { "fallback", "on_true", "on_false" }) {
            if (node.get(childKey) instanceof Map<?, ?> cm) {
                if (normalizeItemModelNode(entryPath, (Map<String, Object>) cm, jar, pkgDir)) changed = true;
            }
        }
        for (String listKey : new String[] { "models", "cases", "entries" }) {
            if (node.get(listKey) instanceof List<?> arr) {
                for (Object item : arr) {
                    if (item instanceof Map<?, ?> im) {
                        Map<String, Object> m = (Map<String, Object>) im;
                        if (m.get("model") instanceof Map<?, ?> sub) {
                            if (normalizeItemModelNode(entryPath, (Map<String, Object>) sub, jar, pkgDir)) changed = true;
                        } else if (m.containsKey("type")) {
                            if (normalizeItemModelNode(entryPath, m, jar, pkgDir)) changed = true;
                        }
                    }
                }
            }
        }
        return changed;
    }

    /**
     * Universally synthesizes a vanilla 2-layer `item/generated` fluid bucket model + masked fluid
     * overlay PNG from the fluid's own still texture and NeoForge's `bucket_fluid.png` alpha mask.
     */
    private static String tryGenerateFluidBucketModel(
        String entryPath,
        Map<String, Object> node,
        java.util.jar.JarFile jar,
        Path pkgDir
    ) {
        try {
            // entryPath: assets/<ns>/items/<stem>.json
            int itemsIdx = entryPath.indexOf("/items/");
            if (itemsIdx <= "assets/".length()) return null;
            String ns = entryPath.substring("assets/".length(), itemsIdx);
            String file = entryPath.substring(itemsIdx + "/items/".length());
            String stem = file.endsWith(".json") ? file.substring(0, file.length() - 5) : file;

            String fluidId = node.get("fluid") instanceof String s ? s : null;
            if (fluidId == null || fluidId.isBlank()) return null;
            String fluidNs = fluidId.contains(":") ? fluidId.substring(0, fluidId.indexOf(':')) : ns;
            String fluidPath = fluidId.contains(":") ? fluidId.substring(fluidId.indexOf(':') + 1) : fluidId;

            // Load fluid still texture from mod jar (tries block/<fluid>.png, block/<fluid>_still.png, block/fluid/<fluid>.png)
            java.awt.image.BufferedImage fluidImg = null;
            String[] fluidCands = new String[] {
                "assets/" + fluidNs + "/textures/block/" + fluidPath + ".png",
                "assets/" + fluidNs + "/textures/block/" + fluidPath + "_still.png",
                "assets/" + fluidNs + "/textures/fluid/" + fluidPath + ".png",
                "assets/" + fluidNs + "/textures/block/fluid/" + fluidPath + ".png"
            };
            for (String cand : fluidCands) {
                java.util.jar.JarEntry fe = jar.getJarEntry(cand);
                if (fe != null) {
                    try (var in = jar.getInputStream(fe)) {
                        fluidImg = javax.imageio.ImageIO.read(in);
                        if (fluidImg != null) break;
                    }
                }
            }
            if (fluidImg == null) return null;

            // Load NeoForge bucket fluid mask from HollowClassLoader resources (`neoforge-universal.jar`)
            java.awt.image.BufferedImage maskImg = null;
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            if (cl == null) cl = AutoContentHarvester.class.getClassLoader();
            try (var min = cl.getResourceAsStream("assets/neoforge/textures/item/mask/bucket_fluid.png")) {
                if (min != null) maskImg = javax.imageio.ImageIO.read(min);
            }
            if (maskImg == null) return null;

            // Composite first 16x16 frame of fluid texture through the bucket_fluid mask
            int w = maskImg.getWidth();
            int h = maskImg.getHeight();
            int fw = Math.max(1, fluidImg.getWidth());
            int fh = Math.max(1, Math.min(fluidImg.getHeight(), fw)); // first animation frame
            java.awt.image.BufferedImage overlay = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int mArgb = maskImg.getRGB(x, y);
                    int mAlpha = (mArgb >>> 24) & 0xFF;
                    if (mAlpha == 0) continue;
                    int fx = (x * fw) / w;
                    int fy = (y * fh) / h;
                    int fArgb = fluidImg.getRGB(fx, fy);
                    int fAlpha = ((fArgb >>> 24) & 0xFF) * mAlpha / 255;
                    overlay.setRGB(x, y, (fAlpha << 24) | (fArgb & 0x00FFFFFF));
                }
            }

            String overlayTexPath = "item/" + stem + "_fluid_overlay";
            Path texOut = pkgDir.resolve("assets").resolve(ns).resolve("textures").resolve(overlayTexPath + ".png");
            Files.createDirectories(texOut.getParent());
            javax.imageio.ImageIO.write(overlay, "png", texOut.toFile());

            String baseTex = "minecraft:item/bucket";
            if (node.get("textures") instanceof Map<?, ?> tm && tm.get("base") instanceof String tb && !tb.isBlank()) {
                baseTex = tb;
            }
            Map<String, Object> modelDoc = new LinkedHashMap<>();
            modelDoc.put("parent", "minecraft:item/generated");
            Map<String, Object> textures = new LinkedHashMap<>();
            textures.put("layer0", baseTex);
            textures.put("layer1", ns + ":" + overlayTexPath);
            modelDoc.put("textures", textures);

            String modelSubPath = "item/" + stem + "_fluid_bucket";
            Path modelOut = pkgDir.resolve("assets").resolve(ns).resolve("models").resolve(modelSubPath + ".json");
            Files.createDirectories(modelOut.getParent());
            Files.writeString(modelOut, MiniJson.stringify(modelDoc) + "\n", StandardCharsets.UTF_8);
            return ns + ":" + modelSubPath;
        } catch (Throwable ignored) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean normalizeBlockstateDefinition(Map<String, Object> doc, Set<String> tintedBlockModels) {
        boolean changed = false;
        if (doc.get("variants") instanceof Map<?, ?> variants) {
            for (Object val : variants.values()) {
                if (stripCustomVariantType(val, tintedBlockModels)) changed = true;
            }
        }
        if (doc.get("multipart") instanceof List<?> parts) {
            for (Object part : parts) {
                if (part instanceof Map<?, ?> pm && stripCustomVariantType(pm.get("apply"), tintedBlockModels)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    @SuppressWarnings("unchecked")
    private static boolean stripCustomVariantType(Object variantObj, Set<String> tintedBlockModels) {
        boolean changed = false;
        if (variantObj instanceof Map<?, ?> vm) {
            Map<String, Object> m = (Map<String, Object>) vm;
            if (m.get("type") instanceof String ts && isNonVanillaId(ts) && m.containsKey("model")) {
                m.remove("type");
                changed = true;
            }
            if (tintedBlockModels != null && !tintedBlockModels.isEmpty()
                && m.get("model") instanceof String mid && tintedBlockModels.contains(mid)) {
                m.put("model", mid + "_block_tinted");
                changed = true;
            }
        } else if (variantObj instanceof List<?> list) {
            for (Object item : list) {
                if (stripCustomVariantType(item, tintedBlockModels)) changed = true;
            }
        }
        return changed;
    }

    @SuppressWarnings("unchecked")
    private static boolean normalizeModelDefinition(
        String entryPath,
        Map<String, Object> doc,
        Set<String> allEntries,
        java.util.jar.JarFile jar
    ) {
        boolean changed = false;

        // Strip custom NeoForge display slots (e.g. `modid:worn`) that vanilla DisplayTransforms rejects
        if (doc.get("display") instanceof Map<?, ?> dispRaw) {
            Map<String, Object> disp = (Map<String, Object>) dispRaw;
            List<String> invalidKeys = new ArrayList<>();
            for (String k : disp.keySet()) {
                if (!VANILLA_DISPLAY_SLOTS.contains(k)) invalidKeys.add(k);
            }
            if (!invalidKeys.isEmpty()) {
                for (String k : invalidKeys) disp.remove(k);
                changed = true;
            }
        }

        Object loaderObj = doc.get("loader");
        if (loaderObj instanceof String loaderId && isNonVanillaId(loaderId)) {
            doc.remove("loader");
            changed = true;

            // Handle `neoforge:separate_transforms` by promoting `base`
            if (!doc.containsKey("parent") && !doc.containsKey("elements") && doc.get("base") instanceof Map<?, ?> baseRaw) {
                Map<String, Object> base = (Map<String, Object>) baseRaw;
                for (var bEntry : base.entrySet()) {
                    if (!"loader".equals(bEntry.getKey()) && !doc.containsKey(bEntry.getKey())) {
                        doc.put(bEntry.getKey(), bEntry.getValue());
                    }
                }
                doc.remove("base");
                doc.remove("perspectives");
            }

            // Handle `neoforge:composite` by promoting first child that has parent/elements
            if (!doc.containsKey("parent") && !doc.containsKey("elements") && doc.get("children") instanceof Map<?, ?> children) {
                for (Object cv : children.values()) {
                    if (cv instanceof Map<?, ?> cmRaw) {
                        Map<String, Object> cm = (Map<String, Object>) cmRaw;
                        if (cm.containsKey("parent") || cm.containsKey("elements")) {
                            for (var cEntry : cm.entrySet()) {
                                if (!"loader".equals(cEntry.getKey()) && !doc.containsKey(cEntry.getKey())) {
                                    doc.put(cEntry.getKey(), cEntry.getValue());
                                }
                            }
                            break;
                        }
                    }
                }
                doc.remove("children");
            }

            // Fallback for custom mod loaders with no `parent`/`elements`:
            // merge sibling `<loader>_base.json` + default static sibling parts (pouches, straps, etc.)
            // while skipping optional state-gated attachments (tank, fluid, battery, sleeping, display, charge)
            if (!doc.containsKey("parent") && !doc.containsKey("elements")) {
                if (!mergeSiblingBaseAndStaticParts(entryPath, loaderId, doc, allEntries, jar)) {
                    String fallbackParent = resolveSiblingBaseModel(entryPath, loaderId, allEntries);
                    if (fallbackParent != null) {
                        doc.put("parent", fallbackParent);
                    }
                }
            }
        }

        return changed;
    }

    @SuppressWarnings("unchecked")
    private static boolean mergeSiblingBaseAndStaticParts(
        String entryPath,
        String loaderId,
        Map<String, Object> doc,
        Set<String> allEntries,
        java.util.jar.JarFile jar
    ) {
        int modelsIdx = entryPath.indexOf("/models/");
        if (modelsIdx <= "assets/".length()) return false;
        String ns = entryPath.substring("assets/".length(), modelsIdx);
        String relModel = entryPath.substring(modelsIdx + "/models/".length());
        int lastSlash = relModel.lastIndexOf('/');
        String dir = lastSlash >= 0 ? relModel.substring(0, lastSlash + 1) : "";
        String loaderName = loaderId.contains(":") ? loaderId.substring(loaderId.indexOf(':') + 1) : loaderId;
        if (loaderName.contains("/")) loaderName = loaderName.substring(loaderName.lastIndexOf('/') + 1);

        String basePath = "assets/" + ns + "/models/" + dir + loaderName + "_base.json";
        if (!allEntries.contains(basePath)) return false;

        Map<String, Object> baseDoc = readJarJsonObject(jar, basePath);
        if (baseDoc == null || !(baseDoc.get("elements") instanceof List<?> baseElemsRaw)) return false;

        List<Object> mergedElements = new ArrayList<>(baseElemsRaw);
        Map<String, Object> mergedTextures = new LinkedHashMap<>();
        if (baseDoc.get("textures") instanceof Map<?, ?> baseTex) {
            for (var e : baseTex.entrySet()) mergedTextures.put(String.valueOf(e.getKey()), e.getValue());
        }
        Set<String> baseTexKeys = new LinkedHashSet<>(mergedTextures.keySet());

        // Find sibling static part models (`assets/<ns>/models/<dir><loaderName>_*.json`)
        // that share the base model's texture palette and are not optional dynamic attachments
        String prefix = "assets/" + ns + "/models/" + dir + loaderName + "_";
        for (String cand : allEntries) {
            if (!cand.startsWith(prefix) || !cand.endsWith(".json") || cand.equals(basePath) || cand.equals(entryPath)) {
                continue;
            }
            String suffix = cand.substring(prefix.length(), cand.length() - 5).toLowerCase(Locale.ROOT);
            if (suffix.contains("tank") || suffix.contains("fluid") || suffix.contains("battery")
                || suffix.contains("sleeping") || suffix.contains("display") || suffix.contains("charge")
                || suffix.contains("open") || suffix.contains("overlay") || suffix.contains("broken")) {
                continue;
            }
            Map<String, Object> partDoc = readJarJsonObject(jar, cand);
            if (partDoc == null || !(partDoc.get("elements") instanceof List<?> partElems)) continue;
            if (partDoc.get("textures") instanceof Map<?, ?> pTex) {
                boolean sharesTexture = false;
                for (Object k : pTex.keySet()) {
                    if (baseTexKeys.contains(String.valueOf(k))) { sharesTexture = true; break; }
                }
                if (!sharesTexture && !baseTexKeys.isEmpty()) continue;
                for (var e : pTex.entrySet()) {
                    mergedTextures.putIfAbsent(String.valueOf(e.getKey()), e.getValue());
                }
            }
            mergedElements.addAll(partElems);
        }

        // Preserve child model's own texture overrides (e.g. leather_clips / iron_clips / diamond_clips)
        if (doc.get("textures") instanceof Map<?, ?> ownTex) {
            for (var e : ownTex.entrySet()) {
                mergedTextures.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        if (baseDoc.containsKey("texture_size") && !doc.containsKey("texture_size")) {
            doc.put("texture_size", baseDoc.get("texture_size"));
        }
        doc.put("textures", mergedTextures);
        doc.put("elements", mergedElements);
        return true;
    }

    private static Map<String, Object> readJarJsonObject(java.util.jar.JarFile jar, String entryPath) {
        try {
            java.util.jar.JarEntry e = jar.getJarEntry(entryPath);
            if (e == null) return null;
            try (var in = jar.getInputStream(e)) {
                return MiniJson.parseObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Universally inspects an ItemStack's DataComponentPatch for a primary dye/tint color integer
     * (either vanilla `minecraft:dyed_color` or a mod's primary `*main_color*` / `*color*` component)
     * so Creative Tab color variants render in their authentic colors in Horizon.
     */
    private static Integer extractDisplayDyeColor(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        try {
            var comps = stack.getComponents();
            if (comps == null || comps.isEmpty()) return null;
            Integer fallbackColor = null;
            for (var tc : comps) {
                Identifier key = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(tc.type());
                if (key == null) continue;
                String path = key.getPath().toLowerCase(Locale.ROOT);
                Object val = tc.value();
                if ("dyed_color".equals(path) && val instanceof net.minecraft.world.item.component.DyedItemColor dic) {
                    return dic.rgb() & 0xFFFFFF;
                }
                if (val instanceof Integer rgb) {
                    if (path.contains("main_color") || path.equals("color")) {
                        return rgb & 0xFFFFFF;
                    }
                    if (fallbackColor == null && path.contains("color") && !path.contains("accent") && !path.contains("border")) {
                        fallbackColor = rgb & 0xFFFFFF;
                    }
                }
            }
            return fallbackColor;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String resolveSiblingBaseModel(String entryPath, String loaderId, Set<String> allEntries) {
        // entryPath: assets/<ns>/models/<subDir>/<stem>.json
        int modelsIdx = entryPath.indexOf("/models/");
        if (modelsIdx <= "assets/".length()) return null;
        String ns = entryPath.substring("assets/".length(), modelsIdx);
        String relModel = entryPath.substring(modelsIdx + "/models/".length()); // e.g. block/backpack.json
        int lastSlash = relModel.lastIndexOf('/');
        String dir = lastSlash >= 0 ? relModel.substring(0, lastSlash + 1) : "";
        String file = lastSlash >= 0 ? relModel.substring(lastSlash + 1) : relModel;
        String stem = file.endsWith(".json") ? file.substring(0, file.length() - 5) : file;
        String loaderName = loaderId.contains(":") ? loaderId.substring(loaderId.indexOf(':') + 1) : loaderId;
        if (loaderName.contains("/")) loaderName = loaderName.substring(loaderName.lastIndexOf('/') + 1);

        List<String> candidates = new ArrayList<>();
        candidates.add(dir + loaderName + "_base");
        candidates.add(dir + stem + "_base");
        if (!loaderName.equals(stem)) candidates.add(dir + loaderName);

        for (String cand : candidates) {
            String full = "assets/" + ns + "/models/" + cand + ".json";
            if (!full.equals(entryPath) && allEntries.contains(full)) {
                return ns + ":" + cand;
            }
        }
        return null;
    }

    private static boolean isNonVanillaId(String id) {
        if (id == null || id.isBlank()) return false;
        int colon = id.indexOf(':');
        if (colon < 0) return false;
        return !"minecraft".equals(id.substring(0, colon));
    }

    /**
     * Universally extracts mod `.nbt` structures (`data/<ns>/structure/**`) and translates
     * standard Jigsaw template pool additions (Lithostitched `add_template_pool_elements` and
     * village `worldgen/template_pool` entries) into Horizon 0.2 `"horizon:add_to"` JSON files
     * so Horizon's native Rust Jigsaw village generator spawns mod structures automatically!
     */
    @SuppressWarnings("unchecked")
    private static int emitWorldgenStructuresAndPools(ModJarInfo mod, Path pkgDir) {
        if (mod == null || mod.jarPath() == null || !Files.isRegularFile(mod.jarPath())) return 0;
        int count = 0;
        Set<String> targetedPools = new LinkedHashSet<>();
        List<java.util.jar.JarEntry> poolEntries = new ArrayList<>();

        try (java.util.jar.JarFile jar = new java.util.jar.JarFile(mod.jarPath().toFile())) {
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                java.util.jar.JarEntry e = entries.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (!name.startsWith("data/")) continue;

                // Extract structure NBT templates so Horizon's native Jigsaw engine finds them directly.
                // Universally upgrade legacy MC 1.14-1.15 Jigsaw fields (`attachement_type` -> `name`,
                // `target_pool` -> `pool`, `jigsaw.facing` -> `orientation`) that Horizon's Jigsaw loader
                // requires without Mojang's legacy structure DataFixer.
                if (name.contains("/structure/") && name.endsWith(".nbt")) {
                    Path out = pkgDir.resolve(name);
                    Files.createDirectories(out.getParent());
                    try (var in = jar.getInputStream(e)) {
                        Files.write(out, upgradeLegacyStructureNbt(in.readAllBytes()));
                    }
                    count++;
                    continue;
                }

                // Translate Lithostitched add_template_pool_elements modifiers -> Horizon `horizon:add_to`
                if (name.contains("/lithostitched/worldgen_modifier/") && name.endsWith(".json")) {
                    try (var in = jar.getInputStream(e)) {
                        String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        Map<String, Object> obj = MiniJson.parseObject(text);
                        String type = MiniJson.str(obj, "type", "");
                        if (!"lithostitched:add_template_pool_elements".equals(type)) continue;
                        Object targetPools = obj.get("template_pools");
                        List<Object> rawElems = MiniJson.arr(obj, "elements");
                        if (targetPools == null || rawElems == null || rawElems.isEmpty()) continue;

                        List<Map<String, Object>> normalized = normalizePoolElements(rawElems);
                        if (normalized.isEmpty()) continue;

                        String ns = name.split("/", 3)[1];
                        String baseName = Path.of(name).getFileName().toString();
                        Map<String, Object> horizonAdd = new LinkedHashMap<>();
                        horizonAdd.put("horizon:add_to", targetPools);
                        horizonAdd.put("elements", normalized);

                        Path out = pkgDir.resolve("data").resolve(ns)
                            .resolve("worldgen").resolve("template_pool")
                            .resolve("horizon_added").resolve(baseName);
                        Files.createDirectories(out.getParent());
                        Files.writeString(out, MiniJson.stringify(horizonAdd) + "\n", StandardCharsets.UTF_8);
                        recordTargetedPools(targetPools, targetedPools);
                        count++;
                    } catch (Throwable ignored) {}
                    continue;
                }

                if (name.contains("/worldgen/template_pool/") && name.endsWith(".json")) {
                    poolEntries.add(e);
                }
            }

            // Fallback: translate standalone village template_pool JSONs whose fallback targets a vanilla pool
            for (var e : poolEntries) {
                try (var in = jar.getInputStream(e)) {
                    String name = e.getName();
                    String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    Map<String, Object> obj = MiniJson.parseObject(text);
                    String fallback = MiniJson.str(obj, "fallback", "");
                    if (!fallback.startsWith("minecraft:village/") || targetedPools.contains(fallback)) continue;
                    List<Object> rawElems = MiniJson.arr(obj, "elements");
                    if (rawElems == null || rawElems.isEmpty()) continue;
                    List<Map<String, Object>> normalized = normalizePoolElements(rawElems);
                    if (normalized.isEmpty()) continue;

                    String ns = name.split("/", 3)[1];
                    String flatName = name.substring(name.indexOf("/worldgen/template_pool/") + "/worldgen/template_pool/".length())
                        .replace('/', '_');
                    Map<String, Object> horizonAdd = new LinkedHashMap<>();
                    horizonAdd.put("horizon:add_to", fallback);
                    horizonAdd.put("elements", normalized);
                    Path out = pkgDir.resolve("data").resolve(ns)
                        .resolve("worldgen").resolve("template_pool")
                        .resolve("horizon_added").resolve(flatName);
                    Files.createDirectories(out.getParent());
                    Files.writeString(out, MiniJson.stringify(horizonAdd) + "\n", StandardCharsets.UTF_8);
                    targetedPools.add(fallback);
                    count++;
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            NativeBridge.logWarn("[AutoContentHarvester] Worldgen pool translation warning for " + mod.modId() + ": " + t.getMessage());
        }
        return count;
    }

    private static void recordTargetedPools(Object targetPools, Set<String> out) {
        if (targetPools instanceof String s && !s.isBlank()) {
            out.add(s);
        } else if (targetPools instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s && !s.isBlank()) out.add(s);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> normalizePoolElements(List<Object> rawElems) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object raw : rawElems) {
            if (!(raw instanceof Map<?, ?> entry)) continue;
            int weight = entry.get("weight") instanceof Number n ? Math.max(1, n.intValue()) : 1;
            Object elemObj = entry.get("element");
            if (!(elemObj instanceof Map<?, ?> elemMap)) continue;

            // Unwrap wrapper elements like `lithostitched:delegating` -> `delegate`
            // Horizon's `horizon:add_to` does not support Lithostitched `forced_count`, so preserve
            // the guaranteed-spawn intent by boosting weight proportionally when `forced_count >= 1`.
            int forcedCount = 0;
            Map<?, ?> inner = elemMap;
            while ("lithostitched:delegating".equals(inner.get("element_type"))
                && inner.get("delegate") instanceof Map<?, ?> del) {
                if (inner.get("forced_count") instanceof Number fc && fc.intValue() > forcedCount) {
                    forcedCount = fc.intValue();
                }
                inner = del;
            }
            if (forcedCount > 0 && weight < forcedCount * 3) {
                weight = Math.min(20, forcedCount * 3);
            }
            Object locObj = inner.get("location");
            if (!(locObj instanceof String loc) || loc.isBlank()) continue;

            String proj = inner.get("projection") instanceof String s && !s.isBlank() ? s : "rigid";
            String procs = inner.get("processors") instanceof String s && !s.isBlank() ? s : "minecraft:empty";

            Map<String, Object> normElem = new LinkedHashMap<>();
            normElem.put("element_type", "minecraft:single_pool_element");
            normElem.put("location", loc);
            normElem.put("projection", proj);
            normElem.put("processors", procs);

            Map<String, Object> pair = new LinkedHashMap<>();
            pair.put("weight", weight);
            pair.put("element", normElem);
            out.add(pair);
        }
        return out;
    }

    /**
     * Universally upgrades legacy MC 1.14-1.15 Jigsaw structure `.nbt` templates to MC 1.16+/26.3 format:
     * - Palette `minecraft:jigsaw` `Properties.facing` -> `Properties.orientation` (`north_up`, etc.)
     * - BlockEntity `minecraft:jigsaw` `attachement_type` / `attachment_type` -> `name`
     * - BlockEntity `minecraft:jigsaw` `target_pool` -> `pool`, plus default `target` and `joint`
     */
    private static byte[] upgradeLegacyStructureNbt(byte[] rawBytes) {
        try (var bais = new java.io.ByteArrayInputStream(rawBytes)) {
            net.minecraft.nbt.CompoundTag root = net.minecraft.nbt.NbtIo.readCompressed(
                bais,
                net.minecraft.nbt.NbtAccounter.unlimitedHeap()
            );
            boolean modified = false;

            // 1. Upgrade palette:
            //    (a) Resolve MC 26.3 BuiltInRegistries.BLOCK aliases (e.g. legacy block IDs in mod .nbt templates
            //        such as `waystones:sandy_waystone` -> `waystones:sandstone_waystone`) so Horizon's Rust
            //        BlockRegistry finds every modded block instead of falling back to minecraft:air!
            //    (b) Upgrade minecraft:jigsaw `facing` -> `orientation`
            var palOpt = root.getList("palette");
            if (palOpt.isPresent()) {
                net.minecraft.nbt.ListTag palette = palOpt.get();
                for (int i = 0; i < palette.size(); i++) {
                    var entryOpt = palette.getCompound(i);
                    if (entryOpt.isEmpty()) continue;
                    net.minecraft.nbt.CompoundTag entry = entryOpt.get();
                    String blockName = entry.getStringOr("Name", "");
                    if (!blockName.isEmpty() && !blockName.startsWith("minecraft:")) {
                        Identifier rawId = Identifier.tryParse(blockName);
                        if (rawId != null) {
                            Block resolved = BuiltInRegistries.BLOCK.getValue(rawId);
                            Identifier canonical = resolved != null ? BuiltInRegistries.BLOCK.getKey(resolved) : null;
                            if (canonical != null
                                && !"minecraft:air".equals(canonical.toString())
                                && !canonical.equals(rawId)) {
                                entry.putString("Name", canonical.toString());
                                blockName = canonical.toString();
                                modified = true;
                            }
                        }
                    }
                    if (!"minecraft:jigsaw".equals(blockName)) continue;
                    var propsOpt = entry.getCompound("Properties");
                    if (propsOpt.isEmpty()) continue;
                    net.minecraft.nbt.CompoundTag props = propsOpt.get();
                    String facing = props.getStringOr("facing", "");
                    if (!facing.isEmpty() && props.getStringOr("orientation", "").isEmpty()) {
                        String orient = switch (facing) {
                            case "north" -> "north_up";
                            case "south" -> "south_up";
                            case "east" -> "east_up";
                            case "west" -> "west_up";
                            case "up" -> "up_north";
                            case "down" -> "down_north";
                            default -> "north_up";
                        };
                        props.remove("facing");
                        props.putString("orientation", orient);
                        modified = true;
                    }
                }
            }

            // 2. Upgrade block NBT `attachement_type` -> `name`, `target_pool` -> `pool`
            var blocksOpt = root.getList("blocks");
            if (blocksOpt.isPresent()) {
                net.minecraft.nbt.ListTag blocks = blocksOpt.get();
                for (int i = 0; i < blocks.size(); i++) {
                    var bOpt = blocks.getCompound(i);
                    if (bOpt.isEmpty()) continue;
                    var nbtOpt = bOpt.get().getCompound("nbt");
                    if (nbtOpt.isEmpty()) continue;
                    net.minecraft.nbt.CompoundTag nbt = nbtOpt.get();
                    if (!"minecraft:jigsaw".equals(nbt.getStringOr("id", ""))) continue;

                    String legacyAttach = nbt.getStringOr("attachement_type", "");
                    if (legacyAttach.isEmpty()) {
                        legacyAttach = nbt.getStringOr("attachment_type", "");
                    }
                    if (!legacyAttach.isEmpty() && nbt.getStringOr("name", "").isEmpty()) {
                        nbt.putString("name", legacyAttach);
                        nbt.remove("attachement_type");
                        nbt.remove("attachment_type");
                        modified = true;
                    }
                    String legacyPool = nbt.getStringOr("target_pool", "");
                    if (!legacyPool.isEmpty() && nbt.getStringOr("pool", "").isEmpty()) {
                        nbt.putString("pool", legacyPool);
                        nbt.remove("target_pool");
                        modified = true;
                    }
                    if (nbt.getStringOr("target", "").isEmpty()) {
                        nbt.putString("target", "minecraft:empty");
                        modified = true;
                    }
                    if (nbt.getStringOr("joint", "").isEmpty()) {
                        nbt.putString("joint", "rollable");
                        modified = true;
                    }
                }
            }

            if (!modified) return rawBytes;
            if (root.getIntOr("DataVersion", 0) < 3953) {
                root.putInt("DataVersion", 3953);
            }
            var baos = new java.io.ByteArrayOutputStream();
            net.minecraft.nbt.NbtIo.writeCompressed(root, baos);
            return baos.toByteArray();
        } catch (Throwable ignored) {
            return rawBytes;
        }
    }
}
