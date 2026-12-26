package net.fabricmc.fabric.api.object.builder.v1.block.entity;

import com.mojang.datafixers.types.Type;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

public final class FabricBlockEntityTypeBuilder<T extends BlockEntity> {
    private final Factory<? extends T> factory;
    private final Set<Block> blocks = new LinkedHashSet<>();
    private boolean canPotentiallyExecuteCommands;

    private FabricBlockEntityTypeBuilder(Factory<? extends T> factory, Block... blocks) {
        this.factory = factory;
        for (Block b : blocks) {
            if (b != null) this.blocks.add(b);
        }
    }

    public static <T extends BlockEntity> FabricBlockEntityTypeBuilder<T> create(
        Factory<? extends T> factory,
        Block... blocks
    ) {
        return new FabricBlockEntityTypeBuilder<>(factory, blocks);
    }

    public FabricBlockEntityTypeBuilder<T> addBlock(Block block) {
        if (block != null) this.blocks.add(block);
        return this;
    }

    public FabricBlockEntityTypeBuilder<T> addBlocks(Block... blocks) {
        for (Block b : blocks) {
            if (b != null) this.blocks.add(b);
        }
        return this;
    }

    public FabricBlockEntityTypeBuilder<T> addBlocks(Collection<? extends Block> blocks) {
        for (Block b : blocks) {
            if (b != null) this.blocks.add(b);
        }
        return this;
    }

    public FabricBlockEntityTypeBuilder<T> canPotentiallyExecuteCommands(boolean canPotentiallyExecuteCommands) {
        this.canPotentiallyExecuteCommands = canPotentiallyExecuteCommands;
        return this;
    }

    public BlockEntityType<T> build() {
        return build(null);
    }

    public BlockEntityType<T> build(Type<?> datafixerType) {
        BlockEntityType.BlockEntitySupplier<T> supplier = (pos, state) -> factory.create(pos, state);
        return new BlockEntityType<>(supplier, Set.copyOf(blocks));
    }

    @FunctionalInterface
    public interface Factory<T extends BlockEntity> {
        T create(BlockPos pos, BlockState state);
    }
}
