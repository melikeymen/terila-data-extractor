package com.terila.extractor.extractors.entities;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.objectweb.asm.Opcodes.DCONST_0;
import static org.objectweb.asm.Opcodes.DCONST_1;
import static org.objectweb.asm.Opcodes.GETSTATIC;
import static org.objectweb.asm.Opcodes.ICONST_0;
import static org.objectweb.asm.Opcodes.ICONST_5;
import static org.objectweb.asm.Opcodes.ICONST_M1;

/**
 * Reads what a mob class registers without running it: the goal chains its
 * {@code registerGoals} (and the private helpers it calls) add to the selectors, the items its
 * {@code isFood} accepts, and the spawn rule {@code SpawnPlacements} binds to its type.
 *
 * <p>Entity construction needs a live level, which the extractor does not have, so the class
 * files themselves are parsed instead. The patterns are the ones javac emits for
 * {@code this.goalSelector.addGoal(priority, new SomeGoal(this, ...))} — a selector field load,
 * an int constant, a {@code new} goal, its constructor arguments and the {@code addGoal} call —
 * which is stable across releases because it is what the language produces, not an implementation
 * detail of a goal.
 */
final class MobClassScanner {

    private MobClassScanner() {
    }

    // ---------------------------------------------------------------------------------------------
    // Results
    // ---------------------------------------------------------------------------------------------

    /** One {@code addGoal(priority, new Goal(...))} site, reduced to what the server needs. */
    record RawGoal(String kind, int priority, double speed, String target) {
    }

    /** An {@code Items.X} or {@code ItemTags.X} reference inside {@code isFood}. */
    record FoodRef(boolean tag, String field) {
    }

    /** Everything one entity type's class hierarchy contributes. */
    record EntityScan(List<RawGoal> goals, List<FoodRef> foods) {
    }

    /** One {@code SpawnPlacements.register(...)} call, before its fields are resolved. */
    record SpawnRule(String entityField, String placement, String predicateOwner,
            String predicateName) {
    }

    // ---------------------------------------------------------------------------------------------
    // Class file access
    // ---------------------------------------------------------------------------------------------

    private static final Map<String, ClassNode> NODES = new HashMap<>();

    private static ClassNode node(String internalName) {
        if (NODES.containsKey(internalName)) {
            return NODES.get(internalName);
        }
        ClassNode node = null;
        try (InputStream in = MobClassScanner.class.getClassLoader()
                .getResourceAsStream(internalName + ".class")) {
            if (in != null) {
                node = new ClassNode();
                new ClassReader(in.readAllBytes()).accept(node, 0);
            }
        }
        catch (IOException | RuntimeException failure) {
            node = null;
        }
        NODES.put(internalName, node);
        return node;
    }

    // ---------------------------------------------------------------------------------------------
    // Goal and food extraction
    // ---------------------------------------------------------------------------------------------

    /**
     * Scans the concrete entity class and every superclass up to (but excluding)
     * {@code net.minecraft.world.entity.Entity}: each class's own {@code registerGoals} plus the
     * no-arg helpers it calls contribute goals, and the most-derived {@code isFood} chain
     * contributes the food references. The hierarchy is walked on class files alone — entity
     * instances need a level the extractor does not have.
     */
    static EntityScan scanType(String concreteInternal) {
        List<ClassNode> hierarchy = new ArrayList<>();
        for (String name = concreteInternal; name != null;) {
            if (name.equals("net/minecraft/world/entity/Entity")
                    || name.equals("java/lang/Object")) {
                break;
            }
            ClassNode node = node(name);
            if (node == null) {
                break;
            }
            hierarchy.add(node);
            name = node.superName;
        }

        // Goals: a class's registerGoals runs for the concrete type, and so does every parent's —
        // vanilla relies on each override calling super, but scanning the whole chain unconditionally
        // yields the same set either way.
        Map<String, RawGoal> goals = new LinkedHashMap<>();
        Set<String> scanned = new HashSet<>();
        for (ClassNode owner : hierarchy) {
            for (MethodNode method : owner.methods) {
                if (!method.name.equals("registerGoals")) {
                    continue;
                }
                collectGoals(owner, method, hierarchy, goals, scanned, 0);
            }
        }

        // Food: the most-derived isFood wins; it keeps scanning upwards only while it delegates
        // to the parent's implementation.
        List<FoodRef> foods = new ArrayList<>();
        for (ClassNode owner : hierarchy) {
            boolean delegated = false;
            for (MethodNode method : owner.methods) {
                if (!isFoodMethod(method)) {
                    continue;
                }
                foods.addAll(foodRefs(method));
                delegated = callsSuperIsFood(method, owner);
            }
            if (!delegated && !foods.isEmpty()) {
                break;
            }
        }

        List<RawGoal> sorted = new ArrayList<>(goals.values());
        sorted.sort((a, b) -> a.priority() != b.priority()
                ? Integer.compare(a.priority(), b.priority())
                : a.kind().compareTo(b.kind()));
        return new EntityScan(List.copyOf(sorted), List.copyOf(foods));
    }

    private static boolean isFoodMethod(MethodNode method) {
        return method.name.equals("isFood")
                && method.desc.equals("(Lnet/minecraft/world/item/ItemStack;)Z");
    }

    private static boolean callsSuperIsFood(MethodNode method, ClassNode owner) {
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call && call.name.equals("isFood")
                    && !call.owner.equals(owner.name)) {
                return true;
            }
        }
        return false;
    }

    private static void collectGoals(ClassNode owner, MethodNode method,
            List<ClassNode> hierarchy, Map<String, RawGoal> goals, Set<String> scanned,
            int depth) {
        if (depth > 8 || !scanned.add(owner.name + "." + method.name)) {
            return;
        }
        List<AbstractInsnNode> insns = new ArrayList<>();
        method.instructions.forEach(insns::add);

        int segmentStart = 0;
        for (int i = 0; i < insns.size(); i++) {
            AbstractInsnNode insn = insns.get(i);
            if (isAddGoal(insn)) {
                RawGoal goal = goalInSegment(insns, segmentStart, i);
                if (goal != null) {
                    // First registration of a (kind, priority) wins, matching how a subclass
                    // goal replaces the inherited one of the same slot.
                    goals.putIfAbsent(goal.kind() + "\u0000" + goal.priority(), goal);
                }
                segmentStart = i + 1;
            }
            else if (insn instanceof MethodInsnNode call && call.desc.equals("()V")
                    && !call.name.equals("<init>") && !call.name.equals("registerGoals")
                    && call.owner.equals(owner.name)) {
                MethodNode helper = findMethod(hierarchy, owner, call.name);
                if (helper != null) {
                    collectGoals(owner, helper, hierarchy, goals, scanned, depth + 1);
                }
            }
        }
    }

    private static MethodNode findMethod(List<ClassNode> hierarchy, ClassNode from,
            String name) {
        boolean reached = false;
        for (ClassNode candidate : hierarchy) {
            if (candidate == from) {
                reached = true;
            }
            if (!reached) {
                continue;
            }
            for (MethodNode method : candidate.methods) {
                if (method.name.equals(name) && method.desc.equals("()V")) {
                    return method;
                }
            }
        }
        return null;
    }

    private static boolean isAddGoal(AbstractInsnNode insn) {
        return insn instanceof MethodInsnNode call
                && call.name.equals("addGoal")
                && call.owner.equals("net/minecraft/world/entity/ai/goal/GoalSelector");
    }

    /**
     * The goal a segment between two {@code addGoal} calls builds: the first {@code new} of a
     * class whose simple name ends in {@code Goal}, the int constant pushed before it as the
     * priority, and the constructor window between the {@code new} and its {@code <init>}
     * for the speed (first double) and target (first class literal).
     */
    private static RawGoal goalInSegment(List<AbstractInsnNode> insns, int start, int end) {
        int newIndex = -1;
        String kind = null;
        for (int i = start; i < end; i++) {
            AbstractInsnNode insn = insns.get(i);
            if (insn instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW) {
                String simple = simpleName(type.desc);
                if (simple.endsWith("Goal")) {
                    newIndex = i;
                    kind = simple;
                    break;
                }
            }
        }
        if (newIndex < 0 || kind == null) {
            return null;
        }

        Integer priority = null;
        for (int i = newIndex - 1; i >= start; i--) {
            Integer value = intConstant(insns.get(i));
            if (value != null) {
                priority = value;
                break;
            }
        }
        if (priority == null) {
            return null;
        }

        int initIndex = -1;
        for (int i = newIndex + 1; i < end; i++) {
            AbstractInsnNode insn = insns.get(i);
            if (insn instanceof MethodInsnNode call && call.name.equals("<init>")) {
                initIndex = i;
                break;
            }
        }
        if (initIndex < 0) {
            return null;
        }

        Double speed = null;
        String target = null;
        for (int i = newIndex + 1; i < initIndex; i++) {
            AbstractInsnNode insn = insns.get(i);
            if (speed == null) {
                Double value = doubleConstant(insn);
                if (value != null) {
                    speed = value;
                }
            }
            if (target == null && insn instanceof LdcInsnNode ldc
                    && ldc.cst instanceof Type type && type.getSort() == Type.OBJECT) {
                target = simpleName(type.getInternalName());
            }
        }
        return new RawGoal(kind, priority, speed == null ? 1.0 : speed,
                target == null ? "" : target);
    }

    private static String simpleName(String internalName) {
        int slash = internalName.lastIndexOf('/');
        String name = slash < 0 ? internalName : internalName.substring(slash + 1);
        int dollar = name.lastIndexOf('$');
        return dollar < 0 ? name : name.substring(dollar + 1);
    }

    private static Integer intConstant(AbstractInsnNode insn) {
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Integer value) {
            return value;
        }
        if (insn instanceof IntInsnNode intInsn
                && (intInsn.getOpcode() == Opcodes.BIPUSH || intInsn.getOpcode() == Opcodes.SIPUSH)) {
            return intInsn.operand;
        }
        if (insn.getOpcode() >= ICONST_M1 && insn.getOpcode() <= ICONST_5) {
            return insn.getOpcode() - ICONST_0;
        }
        return null;
    }

    private static Double doubleConstant(AbstractInsnNode insn) {
        if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Double value) {
            return value;
        }
        int opcode = insn.getOpcode();
        if (opcode == DCONST_0) {
            return 0.0;
        }
        if (opcode == DCONST_1) {
            return 1.0;
        }
        return null;
    }

    private static List<FoodRef> foodRefs(MethodNode method) {
        List<FoodRef> refs = new ArrayList<>();
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof FieldInsnNode field && field.getOpcode() == GETSTATIC) {
                if (field.owner.equals("net/minecraft/world/item/Items")) {
                    refs.add(new FoodRef(false, field.name));
                }
                else if (field.owner.equals("net/minecraft/tags/ItemTags")) {
                    refs.add(new FoodRef(true, field.name));
                }
            }
        }
        return refs;
    }

    // ---------------------------------------------------------------------------------------------
    // SpawnPlacements
    // ---------------------------------------------------------------------------------------------

    /**
     * Parses the static block of {@code SpawnPlacements}: every
     * {@code register(EntityTypes.X, SpawnPlacementTypes.Y, ..., X::checkYSpawnRules)} call,
     * with the predicate's implementation method recovered from the invokedynamic bootstrap.
     */
    static List<SpawnRule> spawnPlacements() {
        List<SpawnRule> rules = new ArrayList<>();
        ClassNode node = node("net/minecraft/world/entity/SpawnPlacements");
        if (node == null) {
            return rules;
        }
        for (MethodNode method : node.methods) {
            if (!method.name.equals("<clinit>")) {
                continue;
            }
            String entityField = null;
            String placement = null;
            String predicateOwner = null;
            String predicateName = null;
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof FieldInsnNode field && field.getOpcode() == GETSTATIC) {
                    if (field.owner.equals("net/minecraft/world/entity/EntityTypes")) {
                        entityField = field.name;
                    }
                    else if (field.owner.equals("net/minecraft/world/entity/SpawnPlacementTypes")) {
                        placement = field.name;
                    }
                }
                else if (insn instanceof InvokeDynamicInsnNode indy) {
                    for (Object arg : indy.bsmArgs) {
                        if (arg instanceof Handle handle
                                && handle.getTag() == Opcodes.H_INVOKESTATIC) {
                            predicateOwner = handle.getOwner();
                            predicateName = handle.getName();
                        }
                    }
                }
                else if (insn instanceof MethodInsnNode call && call.name.equals("register")
                        && call.owner.equals("net/minecraft/world/entity/SpawnPlacements")
                        && entityField != null) {
                    rules.add(new SpawnRule(entityField, placement,
                            predicateOwner == null ? "" : predicateOwner,
                            predicateName == null ? "" : predicateName));
                }
            }
        }
        return rules;
    }

    /**
     * The light rule a spawn predicate enforces, found by following the calls its bytecode
     * makes: {@code isDarkEnoughToSpawn} means dark, {@code isBrightEnoughToSpawn} means
     * bright, and another {@code *SpawnRules} method is followed one hop deeper. Predicates
     * that check neither (water animals, nether spawns, difficulty gates) answer "Any".
     */
    static String spawnLight(String predicateOwner, String predicateName) {
        return spawnLight(predicateOwner, predicateName, new HashSet<>());
    }

    private static String spawnLight(String owner, String name, Set<String> seen) {
        if (owner.isEmpty() || name.isEmpty() || !seen.add(owner + "." + name) || seen.size() > 64) {
            return "Any";
        }
        ClassNode node = node(owner);
        if (node == null) {
            return "Any";
        }
        for (MethodNode method : node.methods) {
            if (!method.name.equals(name)) {
                continue;
            }
            MethodInsnNode firstSpawnCall = null;
            for (AbstractInsnNode insn : method.instructions) {
                if (!(insn instanceof MethodInsnNode call)) {
                    continue;
                }
                if (call.name.equals("isDarkEnoughToSpawn")) {
                    return "Dark";
                }
                if (call.name.equals("isBrightEnoughToSpawn")) {
                    return "Bright";
                }
                if (firstSpawnCall == null && call.name.endsWith("SpawnRules")
                        && call.owner.startsWith("net/minecraft/world/entity/")) {
                    firstSpawnCall = call;
                }
            }
            return firstSpawnCall == null ? "Any"
                    : spawnLight(firstSpawnCall.owner, firstSpawnCall.name, seen);
        }
        return "Any";
    }

    /**
     * {@code EntityTypes} field name -> the internal name of the entity class its factory
     * constructs. {@code EntityType.getBaseClass()} is vestigial in current releases — it answers
     * {@code Entity} for everything — so the class comes from the {@code X::new} method
     * reference each {@code register(...)} argument carries, recovered from the class's
     * invokedynamic bootstrap data exactly like the spawn predicates.
     */
    static Map<String, String> entityClasses() {
        Map<String, String> classes = new LinkedHashMap<>();
        ClassNode node = node("net/minecraft/world/entity/EntityTypes");
        if (node == null) {
            return classes;
        }
        for (MethodNode method : node.methods) {
            if (!method.name.equals("<clinit>")) {
                continue;
            }
            List<Handle> pending = new ArrayList<>();
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof InvokeDynamicInsnNode indy) {
                    for (Object arg : indy.bsmArgs) {
                        if (arg instanceof Handle handle
                                && (handle.getTag() == Opcodes.H_INVOKESTATIC
                                        || handle.getTag() == Opcodes.H_NEWINVOKESPECIAL)) {
                            pending.add(handle);
                        }
                    }
                }
                else if (insn instanceof FieldInsnNode field
                        && field.getOpcode() == Opcodes.PUTSTATIC
                        && field.owner.equals("net/minecraft/world/entity/EntityTypes")) {
                    String entityClass = resolveFactoryClass(pending);
                    pending.clear();
                    if (entityClass != null) {
                        classes.putIfAbsent(field.name, entityClass);
                    }
                }
            }
        }
        return classes;
    }

    /**
     * The class a factory method reference builds: a {@code X::new} handle names its class
     * directly, while a lambda factory is opened up and its first {@code new} answers instead.
     */
    private static String resolveFactoryClass(List<Handle> handles) {
        Handle impl = null;
        for (Handle handle : handles) {
            if (handle.getName().equals("<init>")) {
                impl = handle;
                break;
            }
            if (impl == null) {
                impl = handle;
            }
        }
        if (impl == null) {
            return null;
        }
        if (impl.getName().equals("<init>")) {
            return impl.getOwner();
        }
        ClassNode owner = node(impl.getOwner());
        if (owner == null) {
            return null;
        }
        for (MethodNode method : owner.methods) {
            if (!method.name.equals(impl.getName())) {
                continue;
            }
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof TypeInsnNode type
                        && type.getOpcode() == Opcodes.NEW
                        && !type.desc.startsWith("net/minecraft/world/entity/EntityTypes")) {
                    return type.desc;
                }
            }
        }
        return null;
    }

    /** Field name of {@code SpawnPlacementTypes} to the name the server understands. */
    static String placementName(String field) {
        return switch (field == null ? "" : field) {
            case "NO_RESTRICTIONS" -> "NoRestrictions";
            case "IN_WATER" -> "InWater";
            case "IN_LAVA" -> "InLava";
            case "ON_GROUND" -> "OnGround";
            default -> pascalCase(field);
        };
    }

    private static String pascalCase(String screaming) {
        StringBuilder out = new StringBuilder(screaming.length());
        boolean upper = true;
        for (char c : screaming.toCharArray()) {
            if (c == '_') {
                upper = true;
            }
            else if (upper) {
                out.append(Character.toUpperCase(c));
                upper = false;
            }
            else {
                out.append(Character.toLowerCase(c));
            }
        }
        return out.toString();
    }
}
