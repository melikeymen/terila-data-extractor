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

    @Test
    void spawnRulesComeFromSpawnPlacements() {
        JsonObject zombie = row("minecraft:zombie");
        assertEquals("OnGround", zombie.get("placement").getAsString());
        assertEquals("Dark", zombie.get("light").getAsString());

        JsonObject axolotl = row("minecraft:axolotl");
        assertEquals("InWater", axolotl.get("placement").getAsString());
    }
}
