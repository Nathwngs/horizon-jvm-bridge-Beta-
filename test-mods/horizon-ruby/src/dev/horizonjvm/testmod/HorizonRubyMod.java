package dev.horizonjvm.testmod;

import com.mojang.serialization.Codec;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.attachment.v1.AttachmentRegistry;
import net.fabricmc.fabric.api.attachment.v1.AttachmentTarget;
import net.fabricmc.fabric.api.attachment.v1.AttachmentType;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.fabricmc.fabric.api.object.builder.v1.block.entity.FabricBlockEntityTypeBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.MapColor;

/**
 * Authentic Fabric 26.3 mod compiled against real Minecraft 26.3 + Fabric API 26.3.
 * Designed to run unchanged on BOTH Official Minecraft 26.3 (Fabric) and Horizon JVM Bridge
 * for side-by-side behavioral parity testing.
 */
public final class HorizonRubyMod implements ModInitializer {
    public static final String MOD_ID = "horizon_ruby";

    public static Block RUBY_BLOCK;
    public static Item RUBY_BLOCK_ITEM;
    public static Item RUBY_WAND;
    public static BlockEntityType<RubyPedestalBlockEntity> RUBY_BE_TYPE;
    public static DataComponentType<Integer> RUBY_CHARGE;
    public static AttachmentType<Integer> PLAYER_USES;

    private static int tickCount = 0;

    public static final class RubyPedestalBlockEntity extends BlockEntity {
        public int energy = 0;

        public RubyPedestalBlockEntity(BlockPos pos, BlockState state) {
            super(RUBY_BE_TYPE, pos, state);
        }
    }

    @Override
    public void onInitialize() {
        Identifier rubyBlockId = Identifier.fromNamespaceAndPath(MOD_ID, "ruby_block");
        ResourceKey<Block> rubyBlockKey = ResourceKey.create(Registries.BLOCK, rubyBlockId);
        RUBY_BLOCK = Registry.register(
            BuiltInRegistries.BLOCK,
            rubyBlockId,
            new Block(
                BlockBehaviour.Properties.of()
                    .setId(rubyBlockKey)
                    .mapColor(MapColor.CRIMSON_NYLIUM)
                    .strength(5.0f, 6.0f)
                    .requiresCorrectToolForDrops()
                    .lightLevel(s -> 7)
            )
        );

        ResourceKey<Item> rubyBlockItemKey = ResourceKey.create(Registries.ITEM, rubyBlockId);
        RUBY_BLOCK_ITEM = Registry.register(
            BuiltInRegistries.ITEM,
            rubyBlockId,
            new BlockItem(RUBY_BLOCK, new Item.Properties().setId(rubyBlockItemKey).useBlockDescriptionPrefix())
        );

        Identifier wandId = Identifier.fromNamespaceAndPath(MOD_ID, "ruby_wand");
        ResourceKey<Item> wandKey = ResourceKey.create(Registries.ITEM, wandId);
        RUBY_WAND = Registry.register(
            BuiltInRegistries.ITEM,
            wandId,
            new Item(new Item.Properties().setId(wandKey).stacksTo(1).rarity(Rarity.RARE))
        );

        RUBY_BE_TYPE = Registry.register(
            BuiltInRegistries.BLOCK_ENTITY_TYPE,
            Identifier.fromNamespaceAndPath(MOD_ID, "ruby_pedestal"),
            FabricBlockEntityTypeBuilder.create(RubyPedestalBlockEntity::new, RUBY_BLOCK).build()
        );

        RUBY_CHARGE = Registry.register(
            BuiltInRegistries.DATA_COMPONENT_TYPE,
            Identifier.fromNamespaceAndPath(MOD_ID, "charge"),
            DataComponentType.<Integer>builder().persistent(Codec.INT).build()
        );

        PLAYER_USES = AttachmentRegistry.create(
            Identifier.fromNamespaceAndPath(MOD_ID, "player_uses"),
            b -> b.initializer(() -> 0).persistent(Codec.INT).copyOnDeath()
        );

        boolean loadedSelf = FabricLoader.getInstance().isModLoaded(MOD_ID);
        System.out.println("[HorizonRubyMod] Initialized! isModLoaded=" + loadedSelf
            + ", block=" + BuiltInRegistries.BLOCK.getKey(RUBY_BLOCK)
            + ", wand=" + BuiltInRegistries.ITEM.getKey(RUBY_WAND));

        ServerLifecycleEvents.SERVER_STARTED.register(server ->
            System.out.println("[HorizonRubyMod] SERVER_STARTED fired on " + server.getClass().getName())
        );

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            tickCount++;
            if (tickCount == 1) {
                System.out.println("[HorizonRubyMod] First END_SERVER_TICK reached!");
            }
        });

        ServerMessageEvents.ALLOW_CHAT_MESSAGE.register((message, sender, params) -> {
            String raw = message.signedContent();
            if (raw != null && raw.contains("!ruby")) {
                sender.sendSystemMessage(Component.literal("[HorizonRuby] Magic ruby reply for: " + raw));
                return false;
            }
            return true;
        });

        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            BlockPos pos = hitResult.getBlockPos();
            BlockState clicked = world.getBlockState(pos);
            AttachmentTarget target = (AttachmentTarget) (Object) player;
            int uses = target.getAttachedOrCreate(PLAYER_USES) + 1;
            target.setAttached(PLAYER_USES, uses);
            if (clicked.is(Blocks.STONE)) {
                world.setBlock(pos, RUBY_BLOCK.defaultBlockState(), 3);
                player.sendSystemMessage(Component.literal(
                    "[HorizonRuby] Transmuted stone -> ruby_block at " + pos + " (uses=" + uses + ")"
                ));
                return InteractionResult.SUCCESS;
            }
            return InteractionResult.PASS;
        });

        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, be) -> {
            if (state.is(RUBY_BLOCK)) {
                player.sendSystemMessage(Component.literal("[HorizonRuby] Breaking ruby_block at " + pos));
            }
            return true;
        });

        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
            dispatcher.register(Commands.literal("rubyinfo").executes(ctx -> {
                String msg = "[HorizonRuby] Loaded on Fabric 26.3! ticks=" + tickCount;
                ctx.getSource().sendSuccess(() -> Component.literal(msg), false);
                System.out.println(msg);
                return 1;
            }))
        );
    }
}
