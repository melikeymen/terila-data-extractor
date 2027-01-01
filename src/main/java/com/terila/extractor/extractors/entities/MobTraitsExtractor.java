package com.terila.extractor.extractors.entities;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.terila.extractor.core.AbstractExtractor;
import com.terila.extractor.core.DataType;
import com.terila.extractor.core.ExtractorContext;
import com.terila.extractor.extractors.entities.model.EntityData;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attribute;
import net.minecraft.world.entity.ai.attributes.AttributeSupplier;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes {@code entities/mob_traits.json}: the per-type attributes, goal chains, food lists and
 * spawn rules the server's mob catalog reads (Terila's {@code entity/entity_table.hpp}).
 *
 * <p>Everything here is read from the live game, not hardcoded: attribute values come from
 * {@link DefaultAttributes}, spawn placement and the light rule from the
 * {@code SpawnPlacements} registrations, and goals plus food from the entity class files'
 * bytecode via {@link MobClassScanner} — entity instances need a level the extractor does not
 * have, so the classes are parsed instead of run.
 *
 * <p>The document carries three top-level arrays: {@code data} (one row per spawnable type,
 * with {@code goal_begin}/{@code goal_count} and {@code food_begin}/{@code food_count} slicing
 * into the shared {@code goals} and {@code food} lists), {@code goals} and {@code food}.
 */
public final class MobTraitsExtractor extends AbstractExtractor {

    /** The attribute values a mob type starts from when it registers no supplier of its own. */
    private static final Map<String, Double> DEFAULT_ATTRIBUTES = Map.of(
            "max_health", 20.0,
            "movement_speed", 0.7,
            "attack_damage", 2.0,
            "follow_range", 32.0,
            "armor", 0.0);

    private record WantedAttribute(String field, Holder<Attribute> holder) {
    }

    private static final List<WantedAttribute> WANTED_ATTRIBUTES = List.of(
            new WantedAttribute("max_health", Attributes.MAX_HEALTH),
            new WantedAttribute("movement_speed", Attributes.MOVEMENT_SPEED),
            new WantedAttribute("attack_damage", Attributes.ATTACK_DAMAGE),
            new WantedAttribute("follow_range", Attributes.FOLLOW_RANGE),
            new WantedAttribute("armor", Attributes.ARMOR));

    public MobTraitsExtractor() {
        super("mob_traits", DataType.ENTITIES, "entities/mob_traits.json");
    }

    @Override
    public int extract(ExtractorContext context) throws IOException {
        try {
            Class.forName("org.objectweb.asm.tree.ClassNode");
        }
        catch (Throwable missing) {
            // The mod-jar runtime does not carry the bytecode reader; standalone runs always do.
            context.errors().warning("MOB_TRAITS_UNAVAILABLE", name(), "entities",
                    "ASM is not on the classpath, mob traits were not extracted");
            return 0;
        }

        Map<String, MobClassScanner.SpawnRule> spawnRules = spawnRulesByEntity();
        Map<String, String> classByEntity = entityClassesById();

        JsonArray data = new JsonArray();
        JsonArray goals = new JsonArray();
        JsonArray food = new JsonArray();
        Map<String, List<String>> foodCache = new HashMap<>();

        for (EntityData entity : EntityExtractor.catalog(context)) {
            // Misc types are objects, not mobs; the villager is the one exception that still
            // lives its own day through brains and goals.
            if ("misc".equals(entity.category()) && !"minecraft:villager".equals(entity.id())) {
                continue;
            }
            EntityType<?> type = BuiltInRegistries.ENTITY_TYPE.getValue(
                    Identifier.parse(entity.id()));
            if (type == null) {
                context.errors().warning("ENTITY_TYPE_MISSING", name(), entity.id(),
                        "catalog entry has no registered entity type");
                continue;
            }

            Map<String, Double> attributes = attributesOf(type);
            MobClassScanner.EntityScan scan = scanOf(entity.id(), classByEntity);
            List<String> items = foodOf(scan.foods(), foodCache);

            MobClassScanner.SpawnRule rule = spawnRules.get(entity.id());
            String placement = rule == null ? "NoRestrictions"
                    : MobClassScanner.placementName(rule.placement());
            String light = rule == null ? defaultLight(entity.category())
                    : MobClassScanner.spawnLight(rule.predicateOwner(), rule.predicateName());

            JsonObject row = new JsonObject();
            row.addProperty("id", entity.id());
            for (WantedAttribute wanted : WANTED_ATTRIBUTES) {
                row.addProperty(wanted.field(), attributes.get(wanted.field()));
            }
            row.addProperty("placement", placement);
            row.addProperty("light", light);
            row.addProperty("goal_begin", goals.size());
            row.addProperty("goal_count", scan.goals().size());
            row.addProperty("food_begin", food.size());
            row.addProperty("food_count", items.size());
            data.add(row);

            for (MobClassScanner.RawGoal goal : scan.goals()) {
                JsonObject entry = new JsonObject();
                entry.addProperty("kind", goal.kind());
                entry.addProperty("priority", goal.priority());
                entry.addProperty("speed", goal.speed());
                entry.addProperty("target", goal.target());
                goals.add(entry);
            }
            for (String item : items) {
                food.add(item);
            }
        }

        JsonObject root = new JsonObject();
        root.add("_meta", context.meta(name(), data.size()));
        root.add("data", data);
        root.add("goals", goals);
        root.add("food", food);
        write(context, root);
        return data.size();
    }

    // ---------------------------------------------------------------------------------------------
    // Attributes
    // ---------------------------------------------------------------------------------------------

    private static Map<String, Double> attributesOf(EntityType<?> type) {
        Map<String, Double> attributes = new LinkedHashMap<>(DEFAULT_ATTRIBUTES);
        if (!DefaultAttributes.hasSupplier(type)) {
            return attributes;
        }
        @SuppressWarnings("unchecked")
        AttributeSupplier supplier = DefaultAttributes.getSupplier(
                (EntityType<? extends LivingEntity>) type);
        for (WantedAttribute wanted : WANTED_ATTRIBUTES) {
            try {
                attributes.put(wanted.field(), supplier.getBaseValue(wanted.holder()));
            }
            catch (RuntimeException absent) {
                // The supplier simply does not carry this attribute; the default stands.
            }
        }
        return attributes;
    }

    // ---------------------------------------------------------------------------------------------
    // Goals and food
    // ---------------------------------------------------------------------------------------------

    private static MobClassScanner.EntityScan scanOf(String entityId,
            Map<String, String> classByEntity) {
        String internal = classByEntity.get(entityId);
        if (internal == null) {
            return new MobClassScanner.EntityScan(List.of(), List.of());
        }
        return MobClassScanner.scanType(internal);
    }

    /** entity id -> the internal name of the class its factory constructs. */
    private static Map<String, String> entityClassesById() {
        Map<String, String> byEntity = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : MobClassScanner.entityClasses().entrySet()) {
            String id = entityTypeId(entry.getKey());
            if (id != null) {
                byEntity.putIfAbsent(id, entry.getValue());
            }
        }
        return byEntity;
    }

    /** Resolves {@code Items.X}/{@code ItemTags.X} references to item ids, tags expanded. */
    private static List<String> foodOf(List<MobClassScanner.FoodRef> refs,
            Map<String, List<String>> cache) {
        List<String> items = new ArrayList<>();
        for (MobClassScanner.FoodRef ref : refs) {
            String key = (ref.tag() ? "#" : "") + ref.field();
            List<String> resolved = cache.computeIfAbsent(key, k -> resolveFood(ref));
            for (String item : resolved) {
                if (!items.contains(item) && items.size() < 64) {
                    items.add(item);
                }
            }
        }
        return items;
    }

    private static List<String> resolveFood(MobClassScanner.FoodRef ref) {
        try {
            if (!ref.tag()) {
                Field field = Items.class.getField(ref.field());
                Object value = field.get(null);
                if (value instanceof Item item) {
                    Identifier id = BuiltInRegistries.ITEM.getKey(item);
                    return id == null ? List.of() : List.of(id.toString());
                }
                return List.of();
            }
            Field field = ItemTags.class.getField(ref.field());
            Object value = field.get(null);
            if (!(value instanceof TagKey<?> tag)) {
                return List.of();
            }
            @SuppressWarnings("unchecked")
            TagKey<Item> itemTag = (TagKey<Item>) tag;
            List<String> items = new ArrayList<>();
            for (Holder<Item> holder : BuiltInRegistries.ITEM.getTagOrEmpty(itemTag)) {
                Identifier id = BuiltInRegistries.ITEM.getKey(holder.value());
                if (id != null && items.size() < 32) {
                    items.add(id.toString());
                }
            }
            return items;
        }
        catch (ReflectiveOperationException | RuntimeException failure) {
            return List.of();
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Spawn rules
    // ---------------------------------------------------------------------------------------------

    /** entity id -> the SpawnPlacements registration for it. */
    private static Map<String, MobClassScanner.SpawnRule> spawnRulesByEntity() {
        Map<String, MobClassScanner.SpawnRule> byEntity = new LinkedHashMap<>();
        Map<String, String> fieldIds = new HashMap<>();
        for (MobClassScanner.SpawnRule rule : MobClassScanner.spawnPlacements()) {
            String id = fieldIds.computeIfAbsent(rule.entityField(),
                    MobTraitsExtractor::entityTypeId);
            if (id != null) {
                byEntity.putIfAbsent(id, rule);
            }
        }
        return byEntity;
    }

    /** {@code EntityTypes.ZOMBIE} -> {@code "minecraft:zombie"}, or null when unresolvable. */
    private static String entityTypeId(String field) {
        try {
            Object value = EntityTypes.class.getField(field).get(null);
            if (value instanceof EntityType<?> type) {
                Identifier id = BuiltInRegistries.ENTITY_TYPE.getKey(type);
                return id == null ? null : id.toString();
            }
        }
        catch (ReflectiveOperationException | RuntimeException failure) {
            // fall through
        }
        return null;
    }

    /** The category-level light guess for types SpawnPlacements does not register. */
    private static String defaultLight(String category) {
        return switch (category) {
            case "monster" -> "Dark";
            case "creature" -> "Bright";
            default -> "Any";
        };
    }
}
