package com.terila.extractor.extractors.entities;

// Written by AI
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.terila.extractor.TestSupport;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the mob traits document: attributes, goal chains, food and spawn rules.
 *
 * <p>The document is produced by reading server class files rather than the live game, so these
 * tests pin the rows the server is known to carry — a regression in the bytecode scanning shows
 * up here as a missing goal or a wrong attribute.
 */
class MobTraitsExtractorTest {

    private static JsonObject document;
    private static Map<String, JsonObject> rows;

    @BeforeAll
    static void load() {
        TestSupport.bootStrap();
        document = TestSupport.document("entities/mob_traits.json");
        rows = new HashMap<>();
        for (var element : document.getAsJsonArray("data")) {
            JsonObject row = element.getAsJsonObject();
            rows.put(row.get("id").getAsString(), row);
        }
    }

    private static JsonObject row(String id) {
        JsonObject row = rows.get(id);
        assertNotNull(row, "no mob_traits row for " + id);
        return row;
    }

    @Test
    void coversTheLivingMobs() {
        assertTrue(rows.size() > 80, "expected the full mob table, got " + rows.size());
        for (String id : new String[]{"minecraft:zombie", "minecraft:cow", "minecraft:bee"}) {
            row(id);
        }
    }

    /** Attributes come from the live attribute suppliers, not the class scan. */
    @Test
    void attributesMatchTheKnownValues() {
        JsonObject zombie = row("minecraft:zombie");
        assertEquals(20.0, zombie.get("max_health").getAsDouble(), 1.0e-6);
        assertEquals(3.0, zombie.get("attack_damage").getAsDouble(), 1.0e-6);
        assertEquals("Dark", zombie.get("light").getAsString());

        JsonObject cow = row("minecraft:cow");
        assertEquals(10.0, cow.get("max_health").getAsDouble(), 1.0e-6);
        assertEquals("Bright", cow.get("light").getAsString());
    }

    /**
     * Goal-selector mobs carry their {@code registerGoals} chain; Brain-driven mobs
     * (villager, piglin, warden) legitimately have none because vanilla gives them no
     * {@code GoalSelector} goals at all.
     */
    @Test
    void goalChainsComeFromTheClassHierarchy() {
        JsonObject zombie = row("minecraft:zombie");
        assertTrue(zombie.get("goal_count").getAsInt() >= 8,
                "zombie should keep its inherited and own goals, got "
                        + zombie.get("goal_count").getAsInt());

        // A subclass inherits its parent's chain: ZombieVillager keeps Zombie's goals.
        JsonObject villagerZombie = row("minecraft:zombie_villager");
        assertTrue(villagerZombie.get("goal_count").getAsInt() >= 8);

        // Brain-driven mobs have no goal-selector entries.
        assertEquals(0, row("minecraft:villager").get("goal_count").getAsInt());
    }

    @Test
    void goalsResolveToRealGoalClasses() {
        JsonArray goals = document.getAsJsonArray("goals");
        assertTrue(goals.size() > 100, "expected hundreds of goal rows, got " + goals.size());

        JsonObject zombie = row("minecraft:zombie");
        int begin = zombie.get("goal_begin").getAsInt();
        int count = zombie.get("goal_count").getAsInt();
        boolean sawTargetGoal = false;
        for (int i = begin; i < begin + count; i++) {
            JsonObject goal = goals.get(i).getAsJsonObject();
            assertTrue(goal.get("kind").getAsString().endsWith("Goal"),
                    "goal kind should end in Goal: " + goal);
            assertTrue(goal.get("priority").getAsInt() >= 0);
            sawTargetGoal |= goal.get("kind").getAsString().contains("TargetGoal");
        }
        assertTrue(sawTargetGoal, "zombie's target goals are missing from its chain");
    }

    @Test
    void foodChainsResolveToRealItems() {
        JsonArray food = document.getAsJsonArray("food");
        assertTrue(food.size() > 50, "expected dozens of food rows, got " + food.size());

        JsonObject pig = row("minecraft:pig");
        assertEquals(3, pig.get("food_count").getAsInt());
        JsonObject chicken = row("minecraft:chicken");
        assertTrue(chicken.get("food_count").getAsInt() >= 6);

        // Spiders are not food-motivated; armadillos eat spider eyes.
        assertEquals(0, row("minecraft:spider").get("food_count").getAsInt());
        JsonObject armadillo = row("minecraft:armadillo");
        int begin = armadillo.get("food_begin").getAsInt();
        assertEquals("minecraft:spider_eye",
                food.get(begin).getAsString());
    }

    /**
     * Brain-driven mobs carry their {@code Brain.provider} activity supplier: villager's
     * packages live in {@code VillagerGoalPackages}, piglin's in {@code PiglinAi}. The scan
     * has to follow the supplier lambda into those helpers and weight each behaviour pair.
     */
    @Test
    void brainActivitiesResolveBehaviorsAndWeights() {
        JsonObject villager = row("minecraft:villager");
        assertTrue(villager.get("activity_count").getAsInt() >= 9,
                "villager should expose its schedule activities, got "
                        + villager.get("activity_count").getAsInt());

        JsonArray activities = document.getAsJsonArray("activities");
        JsonArray behaviors = document.getAsJsonArray("behaviors");
        assertTrue(behaviors.size() > 300, "expected hundreds of brain behaviors, got "
                + behaviors.size());

        int total = 0;
        java.util.Set<String> names = new java.util.HashSet<>();
        for (int i = 0; i < villager.get("activity_count").getAsInt(); i++) {
            JsonObject activity = activities
                    .get(villager.get("activity_begin").getAsInt() + i).getAsJsonObject();
            names.add(activity.get("name").getAsString());
            int count = activity.get("behavior_count").getAsInt();
            assertTrue(count > 0, "villager activity " + activity.get("name")
                    + " should carry behaviors");
            total += count;
            for (int j = activity.get("behavior_begin").getAsInt();
                    j < activity.get("behavior_begin").getAsInt() + count; j++) {
                JsonObject behavior = behaviors.get(j).getAsJsonObject();
                assertTrue(behavior.get("kind").getAsString().length() > 1);
            }
        }
        assertTrue(total > 100, "villager packages should yield over a hundred behaviors, got "
                + total);
        for (String expected : new String[]{"CORE", "WORK", "PLAY", "MEET", "REST", "IDLE",
                "PANIC", "PRE_RAID", "RAID", "HIDE"}) {
            assertTrue(names.contains(expected), "villager is missing activity " + expected);
        }
    }

    @Test
    void brainSensorsAndMemoriesResolveToRegistryIds() {
        JsonObject villager = row("minecraft:villager");
        JsonArray sensors = document.getAsJsonArray("sensors");
        int begin = villager.get("sensor_begin").getAsInt();
        int count = villager.get("sensor_count").getAsInt();
        assertTrue(count >= 5, "villager should register its sensor types");
        boolean sawPlayers = false;
        for (int i = begin; i < begin + count; i++) {
            String id = sensors.get(i).getAsString();
            assertTrue(id.startsWith("minecraft:"), "sensor id should be a registry id: " + id);
            sawPlayers |= id.equals("minecraft:nearest_players");
        }
        assertTrue(sawPlayers, "villager sensors should include nearest_players");

        JsonObject piglin = row("minecraft:piglin");
        JsonArray memories = document.getAsJsonArray("memories");
        int mBegin = piglin.get("memory_begin").getAsInt();
        int mCount = piglin.get("memory_count").getAsInt();
        boolean sawAnger = false;
        for (int i = mBegin; i < mBegin + mCount; i++) {
            sawAnger |= memories.get(i).getAsString().equals("minecraft:universal_anger");
        }
        assertTrue(sawAnger, "piglin should remember universal_anger");
    }

    @Test
    void spawnRulesComeFromSpawnPlacements() {
        JsonObject zombie = row("minecraft:zombie");
        assertEquals("OnGround", zombie.get("placement").getAsString());
        assertEquals("Dark", zombie.get("light").getAsString());

        JsonObject axolotl = row("minecraft:axolotl");
        assertEquals("InWater", axolotl.get("placement").getAsString());
    }
}
