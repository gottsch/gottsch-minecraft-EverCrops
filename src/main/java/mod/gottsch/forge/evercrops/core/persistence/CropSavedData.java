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
package mod.gottsch.forge.evercrops.core.persistence;
import mod.gottsch.forge.evercrops.api.CropState;

import com.mojang.serialization.Codec;
import mod.gottsch.forge.evercrops.core.EverCrops;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Per-dimension crop state storage backed by Minecraft's SavedData system.
 * One instance is created per ServerLevel; data is saved automatically
 * to <world>/data/evercrops.dat when the level saves.
 *
 * @author Mark Gottschling on 4/25/2026
 */
public class CropSavedData extends SavedData {

    public static final String DATA_NAME = "evercrops";

    private static final Codec<CropSavedData> CODEC = CompoundTag.CODEC.xmap(CropSavedData::load, CropSavedData::save);
    public static final SavedDataType<CropSavedData> TYPE = new SavedDataType<>(
            Identifier.fromNamespaceAndPath(EverCrops.MOD_ID, "crops"), CropSavedData::new, CODEC);

    private final Map<Long, CropState> crops = new HashMap<>();

    public CropSavedData() {}

    // -------------------------------------------------
    // Factory / lifecycle
    // -------------------------------------------------

    public static CropSavedData getOrCreate(ServerLevel level) {
        return LegacySavedData.getOrImport(level, TYPE, DATA_NAME, CODEC);
    }

    // -------------------------------------------------
    // Serialization
    // -------------------------------------------------

    public static CropSavedData load(CompoundTag tag) {
        CropSavedData data = new CropSavedData();
        ListTag list = tag.getListOrEmpty("crops");
        for (int i = 0; i < list.size(); i++) {
            CompoundTag entry = list.getCompoundOrEmpty(i);
            long posKey = entry.getLongOr("pos", 0L);
            CropState state = new CropState();
            state.setLastCallGameTime(entry.getLongOr("lastCallTime", 0L))
                 .setLastGrowthGameTime(entry.getLongOr("lastGrowthTime", 0L))
                 .setLastCallLightLevel(entry.getIntOr("lastCallLight", 0))
                 .setLastGrowthLightLevel(entry.getIntOr("lastGrowthLight", 0))
                 // Pre-existing saves have no lastAge; -1 = "not yet observed".
                 .setLastAge(entry.getIntOr("lastAge", -1))
                 // Absent for almost every entry — only written when non-zero (see save).
                 .setBankedSteps(entry.getIntOr("bankedSteps", 0));
            data.crops.put(posKey, state);
        }
        return data;
    }

    public CompoundTag save() {
        CompoundTag tag = new CompoundTag();
        ListTag list = new ListTag();
        for (Map.Entry<Long, CropState> entry : crops.entrySet()) {
            CompoundTag e = new CompoundTag();
            e.putLong("pos", entry.getKey());
            CropState s = entry.getValue();
            e.putLong("lastCallTime", s.getLastCallGameTime());
            e.putLong("lastGrowthTime", s.getLastGrowthGameTime());
            e.putInt("lastCallLight", s.getLastCallLightLevel());
            e.putInt("lastGrowthLight", s.getLastGrowthLightLevel());
            e.putInt("lastAge", s.getLastAge());
            if (s.getBankedSteps() > 0) {
                e.putInt("bankedSteps", s.getBankedSteps());
            }
            list.add(e);
        }
        tag.put("crops", list);
        return tag;
    }

    // -------------------------------------------------
    // Data access
    // -------------------------------------------------

    public Optional<CropState> get(BlockPos pos) {
        return Optional.ofNullable(crops.get(pos.asLong()));
    }

    public void put(BlockPos pos, CropState state) {
        crops.put(pos.asLong(), state);
        setDirty();
    }

    public void remove(BlockPos pos) {
        if (crops.remove(pos.asLong()) != null) {
            setDirty();
        }
    }

    // -------------------------------------------------
    // Dev / command utilities
    // -------------------------------------------------

    /**
     * Subtracts {@code ticks} from the lastCallGameTime and lastGrowthGameTime of
     * every entry within {@code radius} blocks of {@code origin}.
     * Returns the number of entries backdated.
     */
    public int backdateInRadius(BlockPos origin, int radius, long ticks) {
        long radiusSq = (long) radius * radius;
        int count = 0;
        for (Map.Entry<Long, CropState> entry : crops.entrySet()) {
            BlockPos pos = BlockPos.of(entry.getKey());
            if (pos.distSqr(origin) <= radiusSq) {
                CropState state = entry.getValue();
                state.setLastCallGameTime(state.getLastCallGameTime() - ticks);
                state.setLastGrowthGameTime(state.getLastGrowthGameTime() - ticks);
                count++;
            }
        }
        if (count > 0) setDirty();
        return count;
    }

    /**
     * Removes entries whose block is no longer a tracked crop, but only for positions
     * in currently loaded chunks. Unloaded entries are intentionally left untouched —
     * the crop may still be alive; we just can't confirm it without loading the chunk.
     *
     * <p>This is the safety net for non-player block removals (pistons, explosions,
     * fluids, other mods' {@code setBlock} calls) that bypass {@code BlockEvent.BreakEvent}
     * and would otherwise leave the registry slowly accumulating stale entries.
     *
     * <p>Called periodically by the auto-cleanup tick handler and by the
     * {@code /evercrops cleanup} command.
     *
     * @param level       the dimension to scan
     * @param isCropBlock  predicate identifying a block state that is still a tracked crop
     * @return number of stale entries removed
     */
    public int cleanupStale(ServerLevel level, Predicate<BlockState> isCropBlock) {
        List<Long> toRemove = new ArrayList<>();
        for (long packedPos : crops.keySet()) {
            BlockPos pos = BlockPos.of(packedPos);
            if (!level.isLoaded(pos)) continue; // skip — can't confirm without loading chunk
            if (!isCropBlock.test(level.getBlockState(pos))) {
                toRemove.add(packedPos);
            }
        }
        toRemove.forEach(crops::remove);
        if (!toRemove.isEmpty()) setDirty();
        return toRemove.size();
    }

    /** Returns all tracked positions as packed longs (see {@link BlockPos#asLong()}). */
    public Set<Long> getKeys() {
        return Collections.unmodifiableSet(crops.keySet());
    }

    public int size() {
        return crops.size();
    }
}
