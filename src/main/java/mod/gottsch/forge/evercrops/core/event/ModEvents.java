/*
 * This file is part of EverCrops.
 * Copyright (c) 2026 Mark Gottschling (gottsch)
 *
 * EverCrops is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * EverCrops is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with EverCrops.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */
package mod.gottsch.forge.evercrops.core.event;

import mod.gottsch.forge.evercrops.core.EverCrops;
import mod.gottsch.forge.evercrops.core.config.Config;
import mod.gottsch.forge.evercrops.api.CropBlockPredicates;
import mod.gottsch.forge.evercrops.core.persistence.BeehiveRegistry;
import mod.gottsch.forge.evercrops.core.persistence.CropCatchUp;
import mod.gottsch.forge.evercrops.core.persistence.CropEligibility;
import mod.gottsch.forge.evercrops.core.persistence.CropRegistry;
import mod.gottsch.forge.evercrops.api.CropState;
import mod.gottsch.forge.evercrops.core.catchup.ScheduledCatchUp;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ImposterProtoChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.BeehiveBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CaveVinesBlock;
import net.minecraft.world.level.block.CaveVinesPlantBlock;
import net.minecraft.world.level.block.GrowingPlantBodyBlock;
import net.minecraft.world.level.block.TwistingVinesBlock;
import net.minecraft.world.level.block.TwistingVinesPlantBlock;
import net.minecraft.world.level.block.WeepingVinesBlock;
import net.minecraft.world.level.block.WeepingVinesPlantBlock;
import net.minecraft.world.level.block.GrowingPlantHeadBlock;
import net.minecraft.world.level.block.KelpBlock;
import net.minecraft.world.level.block.KelpPlantBlock;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import java.util.Optional;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.event.level.block.BreakBlockEvent;
import net.neoforged.neoforge.event.level.ChunkDataEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;

/**
 * Game-bus event listeners for EverCrops.
 *
 * @author Mark Gottschling on 4/26/2026
 */
@EventBusSubscriber(modid = EverCrops.MOD_ID)
public class ModEvents {

    /**
     * Explicitly register this mod's crop predicate with the shared cleanup set.
     * Called from {@link mod.gottsch.forge.evercrops.core.EverCrops} constructor so
     * registration is guaranteed before any game events fire.
     */
    public static void registerPredicates() {
        CropBlockPredicates.register(ModEvents::isCropBlock);
    }

    /**
     * Register a CropState entry whenever a tracked crop block is placed by an entity.
     */
    @SubscribeEvent
    public static void onBlockPlaced(BlockEvent.EntityPlaceEvent event) {
        if (event.getLevel().isClientSide()) {
            return;
        }
        BlockState state = event.getPlacedBlock();
        if (!isTracked(state)) {
            return;
        }
        ServerLevel serverLevel = (ServerLevel) event.getLevel();
        BlockPos pos = event.getPos();
        CropRegistry.put(serverLevel, pos, CropCatchUp.createState(serverLevel, pos));
    }

    /**
     * Remove (or relocate) the CropState entry when a player breaks a tracked crop block.
     *
     * <p><b>HEAD breaks:</b> the body block adjacent to the root side will convert to a
     * new head via vanilla {@code updateShape}. The existing CropState is moved there so
     * the vine stays tracked with its full offline history intact.
     *
     * <p><b>BODY breaks:</b> vanilla cascades the head off but {@code BreakEvent} does not
     * fire for cascade-broken blocks. We scan for the now-stale head entry and pre-register
     * the body block on the root side of the break (which will convert to the new head) so
     * it is already tracked when its first {@code randomTick} fires.
     */
    @SubscribeEvent
    public static void onBlockBroken(BreakBlockEvent event) {
        if (event.getLevel().isClientSide()) {
            return;
        }
        ServerLevel serverLevel = (ServerLevel) event.getLevel();
        BlockState state = event.getState();
        BlockPos pos = event.getPos();
        Block block = state.getBlock();

        // Beehives track in their own store; drop the entry so a hive later placed here does not
        // inherit this hive's stale clock/learned rate. (Piston-moved/other removals are caught by
        // the periodic auto-cleanup instead.)
        if (block instanceof BeehiveBlock) {
            BeehiveRegistry.remove(serverLevel, pos);
            return;
        }

        if (isTracked(state)) {
            // HEAD broken directly. Move the CropState to the body block that will become
            // the new head via updateShape, preserving the vine's offline history.
            Optional<CropState> existing = CropRegistry.get(serverLevel, pos);
            CropRegistry.remove(serverLevel, pos);
            if (existing.isPresent()) {
                BlockPos newHeadPos = vineRootSidePos(block, pos);
                if (newHeadPos != null && isVineBodyBlock(serverLevel.getBlockState(newHeadPos))) {
                    CropRegistry.put(serverLevel, newHeadPos, existing.get());
                }
            }
            return;
        }

        // BODY broken — cascade removes the head (no BreakEvent for cascade-broken blocks).
        // Relocate the stale head entry to the new head pos on the root side of the break.
        if (Config.SERVER.columnCropsEnabled.get() && block instanceof KelpPlantBlock) {
            relocateVineEntry(serverLevel, pos, Direction.UP, pos.below());
        } else if (Config.SERVER.twistingVinesEnabled.get() && block instanceof TwistingVinesPlantBlock) {
            relocateVineEntry(serverLevel, pos, Direction.UP, pos.below());
        } else if (Config.SERVER.weepingVinesEnabled.get() && block instanceof WeepingVinesPlantBlock) {
            relocateVineEntry(serverLevel, pos, Direction.DOWN, pos.above());
        } else if (Config.SERVER.caveVinesEnabled.get() && block instanceof CaveVinesPlantBlock) {
            relocateVineEntry(serverLevel, pos, Direction.DOWN, pos.above());
        }
    }

    /**
     * Returns the position adjacent to the root side of a vine head block (the body block
     * that will convert to a new head via updateShape when the current head is broken).
     * Returns {@code null} if the block is not an orphan-relocating vine head.
     */
    private static BlockPos vineRootSidePos(Block block, BlockPos pos) {
        // Upward-growing: head is top, root side is below
        if (block instanceof KelpBlock || block instanceof TwistingVinesBlock) return pos.below();
        // Downward-growing: head is bottom, root side is above
        if (block instanceof WeepingVinesBlock || block instanceof CaveVinesBlock) return pos.above();
        return null;
    }

    /**
     * Returns true if this block state is a vine body type that converts to a head block
     * via {@code updateShape} when its head-side neighbour is removed.
     */
    private static boolean isVineBodyBlock(BlockState state) {
        Block b = state.getBlock();
        return b instanceof KelpPlantBlock
            || b instanceof TwistingVinesPlantBlock
            || b instanceof WeepingVinesPlantBlock
            || b instanceof CaveVinesPlantBlock;
    }

    /**
     * Relocates a vine's tracking entry from the (cascade-destroyed) head position to the
     * new head that will appear via {@code updateShape} after a body block is player-broken.
     *
     * <p>Scans up to 30 blocks in {@code headDir} from the broken body block to find the
     * existing CropState, then moves it to {@code newHeadPos}. If no entry is found (the
     * vine was untracked, e.g. wild), creates a fresh CropState so the vine stays tracked.
     */
    private static void relocateVineEntry(ServerLevel level, BlockPos brokenPos,
                                          Direction headDir, BlockPos newHeadPos) {
        BlockPos scanPos = brokenPos.relative(headDir);
        for (int i = 0; i < 30; i++) {
            Optional<CropState> existing = CropRegistry.get(level, scanPos);
            if (existing.isPresent()) {
                CropRegistry.remove(level, scanPos);
                CropRegistry.put(level, newHeadPos, existing.get());
                return;
            }
            Block b = level.getBlockState(scanPos).getBlock();
            if (!(b instanceof GrowingPlantBodyBlock) && !(b instanceof GrowingPlantHeadBlock)) break;
            scanPos = scanPos.relative(headDir);
        }
        // No existing entry — create a fresh one so the vine stays tracked after the harvest.
        CropRegistry.put(level, newHeadPos, CropCatchUp.createState(level, newHeadPos));
    }

    /**
     * Periodic automatic cleanup of stale registry entries.
     *
     * <p>Fires every game tick per loaded dimension, but the body is gated behind a
     * modulo check so actual work runs only every {@code autoCleanupIntervalTicks}
     * ticks (default 36 000 = 30 minutes). Only ServerLevel dimensions are scanned;
     * client-side levels and the modulo check itself are skipped cheaply.
     *
     * <p>This is the safety net for the {@link #onBlockBroken} gap: BreakEvent only
     * fires for player mining, so crops removed by pistons, explosions, fluids or
     * other mods would otherwise leave orphaned entries in the registry forever.
     */
    @SubscribeEvent
    public static void onLevelTick(LevelTickEvent.Post event) {
        Level level = event.getLevel();
        if (level.isClientSide()) return;
        if (!(level instanceof ServerLevel serverLevel)) return;
        if (!Config.SERVER.autoCleanupEnabled.get()) return;

        int interval = Config.SERVER.autoCleanupIntervalTicks.get();
        if (serverLevel.getGameTime() % interval != 0) return;

        int removed = CropRegistry.cleanup(serverLevel, CropBlockPredicates::isCropBlock);
        int removedHives = BeehiveRegistry.cleanup(serverLevel, s -> s.getBlock() instanceof BeehiveBlock);
        if (removed > 0 || removedHives > 0) {
            EverCrops.LOGGER.info("Auto-cleanup removed {} stale crop and {} stale hive entr{} in {}.",
                    removed, removedHives, (removed + removedHives) == 1 ? "y" : "ies", serverLevel.dimension().identifier());
        } else {
            EverCrops.LOGGER.debug("Auto-cleanup: no stale entries in {}.",
                    serverLevel.dimension().identifier());
        }
    }

    /**
     * A saved chunk was read back: remember when it was saved, for scheduled-tick catch-up
     * (sniffer eggs, frogspawn). The credit is applied when the chunk starts ticking.
     */
    @SubscribeEvent
    public static void onChunkDataLoad(ChunkDataEvent.Load event) {
        // a finished chunk arrives wrapped, not as the LevelChunk itself
        ChunkAccess loaded = event.getChunk() instanceof ImposterProtoChunk wrapper ? wrapper.getWrapped() : event.getChunk();
        if (loaded instanceof LevelChunk chunk) {
            ScheduledCatchUp.onChunkLoaded(chunk, event.getData().lastUpdateTime());
        }
    }

    @SubscribeEvent
    public static void onChunkUnload(ChunkEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            ScheduledCatchUp.onChunkUnload(level, event.getChunk().getPos());
        }
    }

    @SubscribeEvent
    public static void onServerStopped(ServerStoppedEvent event) {
        ScheduledCatchUp.clearAll();
    }

    /**
     * Whether a placed/broken block should be tracked by EverCrops, respecting the
     * per-category config toggles. Used by the place/break handlers.
     *
     * <p>Delegates to {@link CropEligibility#isTrackingEnabled(BlockState)} — capability
     * detection (random-ticking + a recognized growth property) gated by the category toggle.
     */
    private static boolean isTracked(BlockState state) {
        return CropEligibility.isTrackingEnabled(state);
    }

    /**
     * Whether a block state is a tracked crop type, independent of the per-category config
     * toggles. Used by registry cleanup so that disabling a category does not cause its
     * still-valid entries to be purged — cleanup only removes entries whose block is
     * genuinely no longer a crop.
     *
     * <p>Delegates to {@link CropEligibility#isEligible(BlockState)} (pure capability).
     */
    public static boolean isCropBlock(BlockState state) {
        return CropEligibility.isEligible(state);
    }
}
