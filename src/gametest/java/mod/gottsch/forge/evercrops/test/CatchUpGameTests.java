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
package mod.gottsch.forge.evercrops.test;

import mod.gottsch.forge.evercrops.api.BeehiveState;
import mod.gottsch.forge.evercrops.api.CropState;
import mod.gottsch.forge.evercrops.core.EverCrops;
import mod.gottsch.forge.evercrops.core.catchup.ScheduledCatchUp;
import mod.gottsch.forge.evercrops.core.persistence.BeehiveRegistry;
import mod.gottsch.forge.evercrops.core.persistence.CropCatchUp;
import mod.gottsch.forge.evercrops.core.persistence.CropRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.FunctionGameTestInstance;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.TestData;
import net.minecraft.gametest.framework.TestEnvironmentDefinition;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.BambooStalkBlock;
import net.minecraft.world.level.block.BeehiveBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CactusBlock;
import net.minecraft.world.level.block.CocoaBlock;
import net.minecraft.world.level.block.FarmlandBlock;
import net.minecraft.world.level.block.GrowingPlantHeadBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.StemBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.TurtleEggBlock;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.ticks.LevelChunkTicks;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterGameTestsEvent;
import net.neoforged.neoforge.registries.RegisterEvent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Catch-up growth of real blocks, through the mixins. Run with {@code ./gradlew runGameTestServer}.
 *
 * <p>Each test places a tracked block, backdates its record, and gives it one random tick, as the first one after a
 * chunk loads. One random tick alone can never grow a plant as far as these tests ask.
 *
 * @author Mark Gottschling on 12/12/2026
 */
@EventBusSubscriber(modid = EverCrops.MOD_ID)
public final class CatchUpGameTests {

    private static final BlockPos POS = new BlockPos(0, 2, 0);
    private static final long LONG_AWAY = 2_000_000;
    private static final Map<String, Consumer<GameTestHelper>> TESTS = new LinkedHashMap<>();

    static {
        // standard crops
        TESTS.put("wheat", h -> crop(h, Blocks.WHEAT, BlockStateProperties.AGE_7, 7));
        TESTS.put("carrots", h -> crop(h, Blocks.CARROTS, BlockStateProperties.AGE_7, 7));
        TESTS.put("beetroot", h -> crop(h, Blocks.BEETROOTS, BlockStateProperties.AGE_3, 3));
        TESTS.put("pitcher_crop", h -> crop(h, Blocks.PITCHER_CROP, BlockStateProperties.AGE_4, 4));
        TESTS.put("torchflower", h -> {
            farmland(h);
            // it ignores one random tick in three
            for (int i = 0; i < 50 && !h.getBlockState(POS).is(Blocks.TORCHFLOWER); i++) {
                grow(h, POS, Blocks.TORCHFLOWER_CROP.defaultBlockState(), LONG_AWAY);
            }
            h.assertBlockPresent(Blocks.TORCHFLOWER, POS);
            h.succeed();
        });
        // bushes
        TESTS.put("sweet_berries", h -> age(h, Blocks.GRASS_BLOCK, Blocks.SWEET_BERRY_BUSH.defaultBlockState(), BlockStateProperties.AGE_3, 3));
        TESTS.put("nether_wart", h -> age(h, Blocks.SOUL_SAND, Blocks.NETHER_WART.defaultBlockState(), BlockStateProperties.AGE_3, 3));
        TESTS.put("cocoa", h -> {
            h.setBlock(POS.north(), Blocks.JUNGLE_LOG);
            age(h, Blocks.STONE, Blocks.COCOA.defaultBlockState().setValue(CocoaBlock.FACING, Direction.NORTH), BlockStateProperties.AGE_2, 2);
        });
        TESTS.put("melon_stem", CatchUpGameTests::melonStem);
        // columns
        TESTS.put("sugar_cane", h -> {
            h.setBlock(POS.below().north(), Blocks.WATER);
            column(h, Blocks.GRASS_BLOCK, Blocks.SUGAR_CANE.defaultBlockState(), 2);
        });
        TESTS.put("cactus", CatchUpGameTests::cactus);
        TESTS.put("kelp", CatchUpGameTests::kelp);
        TESTS.put("twisting_vines", h -> vines(h, Blocks.TWISTING_VINES, 1));
        TESTS.put("weeping_vines", h -> vines(h, Blocks.WEEPING_VINES, -1));
        TESTS.put("cave_vines", h -> vines(h, Blocks.CAVE_VINES, -1));
        TESTS.put("bamboo", h -> {
            h.setBlock(POS.below(), Blocks.GRASS_BLOCK);
            grow(h, POS, Blocks.BAMBOO.defaultBlockState().setValue(BambooStalkBlock.STAGE, 0), 5 * 4500);
            h.assertBlockPresent(Blocks.BAMBOO, POS.above(4));
            h.succeed();
        });
        TESTS.put("bamboo_sapling", h -> {
            h.setBlock(POS.below(), Blocks.GRASS_BLOCK);
            grow(h, POS, Blocks.BAMBOO_SAPLING.defaultBlockState(), LONG_AWAY);
            h.assertBlockPresent(Blocks.BAMBOO, POS.above());
            h.succeed();
        });
        TESTS.put("sapling", h -> {
            h.setBlock(POS.below(), Blocks.GRASS_BLOCK);
            grow(h, POS, Blocks.BIRCH_SAPLING.defaultBlockState(), LONG_AWAY);
            h.assertBlockPresent(Blocks.BIRCH_LOG, POS);
            h.succeed();
        });
        TESTS.put("chorus_flower", h -> {
            h.setBlock(POS.below(), Blocks.END_STONE);
            grow(h, POS, Blocks.CHORUS_FLOWER.defaultBlockState(), LONG_AWAY);
            h.assertTrue(CropRegistry.get(h.getLevel(), h.absolutePos(POS)).isEmpty(), "the old flower's record should be gone");
            h.assertBlockPresent(Blocks.CHORUS_FLOWER, POS.above());
            h.succeed();
        });
        // everything else
        TESTS.put("turtle_eggs", CatchUpGameTests::turtleEggs);
        TESTS.put("budding_amethyst", h -> {
            grow(h, POS, Blocks.BUDDING_AMETHYST.defaultBlockState(), 100 * LONG_AWAY);
            h.assertBlockPresent(Blocks.AMETHYST_CLUSTER, POS.above());
            h.succeed();
        });
        TESTS.put("copper_block", h -> copper(h, Blocks.COPPER_BLOCK, Blocks.OXIDIZED_COPPER));
        // new since 1.21.1: copper lanterns, chests and so on weather the same way
        TESTS.put("copper_lantern", h -> {
            h.setBlock(POS.below(), Blocks.STONE);
            copper(h, Blocks.COPPER_LANTERN.unaffected(), Blocks.COPPER_LANTERN.oxidized());
        });
        TESTS.put("copper_chest", h -> copper(h, Blocks.COPPER_CHEST, Blocks.OXIDIZED_COPPER_CHEST));
        TESTS.put("beehive", CatchUpGameTests::beehive);
        TESTS.put("sniffer_egg", CatchUpGameTests::snifferEgg);
        // what shouldn't grow
        TESTS.put("nothing_without_an_absence", h -> {
            farmland(h);
            grow(h, POS, Blocks.WHEAT.defaultBlockState(), 2000);
            h.assertTrue(h.getBlockState(POS).getValue(BlockStateProperties.AGE_7) <= 1, "wheat shouldn't catch up on 2000 ticks");
            h.succeed();
        });
        TESTS.put("removed_with_its_block", h -> {
            farmland(h);
            h.setBlock(POS, Blocks.WHEAT);
            track(h, POS, 0);
            // wheat can't survive without its farmland
            h.setBlock(POS.below(), Blocks.AIR);
            h.assertBlockPresent(Blocks.AIR, POS);
            h.assertTrue(CropRegistry.get(h.getLevel(), h.absolutePos(POS)).isEmpty(), "the record should be gone");
            h.succeed();
        });
    }

    private CatchUpGameTests() {}

    @SubscribeEvent
    public static void onRegister(RegisterEvent event) {
        event.register(Registries.TEST_FUNCTION, registry -> TESTS.forEach((name, test) -> registry.register(id(name), test)));
    }

    @SubscribeEvent
    public static void onRegisterTests(RegisterGameTestsEvent event) {
        Holder<TestEnvironmentDefinition<?>> environment = event.registerEnvironment(id("default"));
        TESTS.keySet().forEach(name -> event.registerTest(id(name), new FunctionGameTestInstance(
                ResourceKey.create(Registries.TEST_FUNCTION, id(name)),
                // the padding leaves room for trees
                new TestData<>(environment, Identifier.withDefaultNamespace("empty"), 20, 5, true, Rotation.NONE, false, 1, 1, true, 8))));
    }

    private static Identifier id(String name) {
        return Identifier.fromNamespaceAndPath(EverCrops.MOD_ID, name);
    }

    // -------------------------------------------------------------------------
    // Tests
    // -------------------------------------------------------------------------

    private static void crop(GameTestHelper helper, Block crop, IntegerProperty age, int max) {
        farmland(helper);
        // beetroot ignores one random tick in three
        for (int i = 0; i < 50 && helper.getBlockState(POS).getOptionalValue(age).orElse(0) < max; i++) {
            grow(helper, POS, crop.defaultBlockState(), LONG_AWAY);
        }
        helper.assertValueEqual(helper.getBlockState(POS).getValue(age), max, "age");
        helper.succeed();
    }

    private static void age(GameTestHelper helper, Block soil, BlockState plant, IntegerProperty age, int max) {
        helper.setBlock(POS.below(), soil);
        grow(helper, POS, plant, LONG_AWAY);
        helper.assertValueEqual(helper.getBlockState(POS).getValue(age), max, "age");
        helper.succeed();
    }

    private static void melonStem(GameTestHelper helper) {
        for (BlockPos pos : BlockPos.betweenClosed(POS.offset(-1, -1, -1), POS.offset(1, -1, 1))) {
            helper.setBlock(pos, Blocks.FARMLAND.defaultBlockState().setValue(FarmlandBlock.MOISTURE, 7));
        }
        grow(helper, POS, Blocks.MELON_STEM.defaultBlockState().setValue(StemBlock.AGE, 3), LONG_AWAY);
        helper.assertBlockPresent(Blocks.ATTACHED_MELON_STEM, POS);
        helper.assertBlockPresent(Blocks.MELON, POS.relative(helper.getBlockState(POS).getValue(HorizontalDirectionalBlock.FACING)));
        helper.succeed();
    }

    private static void column(GameTestHelper helper, Block soil, BlockState plant, int grown) {
        helper.setBlock(POS.below(), soil);
        grow(helper, POS, plant.setValue(SugarCaneBlock.AGE, 15), 40 * 1400);
        helper.assertBlockPresent(plant.getBlock(), POS.above(grown));
        helper.assertBlockPresent(Blocks.AIR, POS.above(grown + 1));
        helper.succeed();
    }

    /** a cactus may stop early for a flower, so this only asks for the first block, and then that nothing is too tall */
    private static void cactus(GameTestHelper helper) {
        helper.setBlock(POS.below(), Blocks.SAND);
        grow(helper, POS, Blocks.CACTUS.defaultBlockState().setValue(CactusBlock.AGE, 15), 3 * 1400);
        helper.assertBlockPresent(Blocks.CACTUS, POS.above());

        // each tall cactus has a 1 in 4 chance of a flower
        boolean flower = false;
        for (int i = 0; i < 100 && !flower; i++) {
            helper.setBlock(POS.above(3), Blocks.AIR);
            helper.setBlock(POS, Blocks.CACTUS);
            helper.setBlock(POS.above(), Blocks.CACTUS);
            grow(helper, POS.above(2), Blocks.CACTUS.defaultBlockState(), 40 * 1400);
            helper.assertTrue(!helper.getBlockState(POS.above(3)).is(Blocks.CACTUS), "a cactus shouldn't grow past 3 blocks");
            flower = helper.getBlockState(POS.above(3)).is(Blocks.CACTUS_FLOWER);
        }
        helper.assertTrue(flower, "one of 100 tall cacti should have flowered");
        helper.succeed();
    }

    private static void kelp(GameTestHelper helper) {
        helper.setBlock(POS.below(), Blocks.STONE);
        for (int i = 0; i < 5; i++) {
            helper.setBlock(POS.above(i), Blocks.WATER);
        }
        grow(helper, POS, Blocks.KELP.defaultBlockState().setValue(GrowingPlantHeadBlock.AGE, 0), 3 * 9800);
        helper.assertBlockPresent(Blocks.KELP, POS.above(3));
        helper.assertTrue(CropRegistry.get(helper.getLevel(), helper.absolutePos(POS.above(3))).isPresent(), "the record should move to the new head");
        helper.succeed();
    }

    private static void vines(GameTestHelper helper, Block vine, int up) {
        BlockPos head = up > 0 ? POS : POS.above(6);
        helper.setBlock(head.above(-up), Blocks.STONE);
        grow(helper, head, vine.defaultBlockState().setValue(GrowingPlantHeadBlock.AGE, 0), 3 * 13500);
        helper.assertBlockPresent(vine, head.above(3 * up));
        helper.succeed();
    }

    private static void turtleEggs(GameTestHelper helper) {
        helper.setBlock(POS.below(), Blocks.SAND);
        BlockState eggs = Blocks.TURTLE_EGG.defaultBlockState().setValue(TurtleEggBlock.EGGS, 2);
        grow(helper, POS, eggs, 70_000);
        helper.assertValueEqual(helper.getBlockState(POS).getValue(TurtleEggBlock.HATCH), 2, "cracks");
        grow(helper, POS, eggs, LONG_AWAY);
        helper.assertBlockPresent(Blocks.AIR, POS);
        int turtles = helper.getLevel().getEntities(EntityType.TURTLE, new AABB(helper.absolutePos(POS)).inflate(2), turtle -> turtle.isBaby()).size();
        helper.assertValueEqual(turtles, 2, "baby turtles");
        helper.succeed();
    }

    private static void copper(GameTestHelper helper, Block copper, Block oxidized) {
        grow(helper, POS, copper.defaultBlockState(), 100 * LONG_AWAY);
        helper.assertBlockPresent(oxidized, POS);
        helper.succeed();
    }

    private static void beehive(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        helper.setBlock(POS.east().below(), Blocks.GRASS_BLOCK);
        helper.setBlock(POS.east(), Blocks.DANDELION);
        helper.setBlock(POS, Blocks.BEEHIVE);
        BlockPos pos = helper.absolutePos(POS);
        BeehiveBlockEntity hive = helper.getBlockEntity(POS, BeehiveBlockEntity.class);
        CompoundTag tag = hive.saveWithFullMetadata(level.registryAccess());
        tag.store("flower_pos", BlockPos.CODEC, helper.absolutePos(POS.east()));
        hive.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag));
        long then = level.getGameTime() - LONG_AWAY;
        BeehiveRegistry.put(level, pos, new BeehiveState().setLastCallGameTime(then).setLastGrowthGameTime(then)
                .setLastHoneyLevel(0).setLearnedIntervalTicks(1500).setLastActive(true));
        BeehiveBlockEntity.serverTick(level, pos, level.getBlockState(pos), hive);
        helper.assertValueEqual(helper.getBlockState(POS).getValue(BeehiveBlock.HONEY_LEVEL), 5, "honey");
        helper.succeed();
    }

    /** an egg's chunk that is read back, saved again before it ever ticks, read back and only then starts ticking */
    private static void snifferEgg(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pos = helper.absolutePos(POS);

        LevelChunk first = chunk(level, pos, new SavedTick<>(Blocks.SNIFFER_EGG, pos, 7_872, TickPriority.NORMAL));
        ScheduledCatchUp.onChunkLoaded(first, 1);
        SavedTick<Block> savedAgain = first.getTicksForSerialization(1 + LONG_AWAY).blocks().getFirst();

        LevelChunk second = chunk(level, pos, savedAgain);
        long now = level.getGameTime();
        ScheduledCatchUp.onChunkLoaded(second, now);
        level.startTickingChunk(second);
        long left = ((LevelChunkTicks<Block>) second.getBlockTicks()).getAll().findFirst().orElseThrow().triggerTick() - now;
        long owed = ScheduledCatchUp.owedBudget(level, pos);
        ScheduledCatchUp.clearBudget(level, pos);
        helper.assertValueEqual(left, 0L, "ticks left in this stage");
        helper.assertValueEqual(owed, LONG_AWAY - 7_872, "ticks owed to the next stages");
        helper.succeed();
    }

    private static LevelChunk chunk(ServerLevel level, BlockPos pos, SavedTick<Block> tick) {
        return new LevelChunk(level, ChunkPos.containing(pos), UpgradeData.EMPTY, new LevelChunkTicks<>(List.of(tick)),
                new LevelChunkTicks<>(), 0, null, null, null);
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void farmland(GameTestHelper helper) {
        helper.setBlock(POS.below(), Blocks.FARMLAND.defaultBlockState().setValue(FarmlandBlock.MOISTURE, 7));
    }

    /** places {@code state}, last ticked {@code ticks} ago, and gives it one random tick */
    private static void grow(GameTestHelper helper, BlockPos pos, BlockState state, long ticks) {
        helper.setBlock(pos, state);
        track(helper, pos, ticks);
        ServerLevel level = helper.getLevel();
        BlockPos at = helper.absolutePos(pos);
        BlockState placed = level.getBlockState(at);
        helper.assertTrue(placed.is(state.getBlock()), state + " didn't stay where it was placed");
        placed.randomTick(level, at, level.getRandom());
    }

    private static void track(GameTestHelper helper, BlockPos pos, long ticks) {
        ServerLevel level = helper.getLevel();
        CropState state = CropCatchUp.createState(level, helper.absolutePos(pos));
        long then = level.getGameTime() - ticks;
        CropRegistry.put(level, helper.absolutePos(pos), state.setLastCallGameTime(then).setLastGrowthGameTime(then)
                .setLastCallLightLevel(15).setLastGrowthLightLevel(15));
    }
}
