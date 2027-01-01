package com.terila.extractor.extractors.entities;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;
import org.objectweb.asm.tree.VarInsnNode;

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

    // ---------------------------------------------------------------------------------------------
    // Brain AI extraction
    // ---------------------------------------------------------------------------------------------

    /**
     * One behavior inside a brain activity: its kind, its pair weight and, best-effort, the
     * parameters its constructor or factory carried (a target entity type, a memory module and
     * the first speed constant) plus the wrapper group it was flattened out of.
     */
    record BrainBehavior(String kind, int priority, Map<String, Object> params, String group) {
        BrainBehavior(String kind, int priority) {
            this(kind, priority, Map.of(), null);
        }
    }

    /** One {@code ActivityData.create} condition: a memory that must hold a status. */
    record BrainCondition(String memory, String status) {
    }

    /** One {@code ActivityData}: a schedule activity, its priority, its behaviors, its
     * entry conditions and the memories erased when it stops. */
    record BrainActivity(String name, int priority, List<BrainBehavior> behaviors,
            List<BrainCondition> conditions, List<String> erase) {
    }

    /** Everything one entity type's {@code Brain.provider} registration contributes. */
    record BrainInfo(List<BrainActivity> activities, List<String> memories,
            List<String> sensors) {
        static final BrainInfo EMPTY = new BrainInfo(List.of(), List.of(), List.of());
    }

    /** Transient stack markers the simulator uses; only the item lists survive. */
    private record Vals(List<Object> items) {
    }

    private record ActRef(String name) {
    }

    private record IntVal(int value) {
    }

    /** A float or double constant: the speed-shaped arguments behavior constructors carry. */
    private record NumVal(double value) {
    }

    private record MemRef(String field) {
    }

    private record StatRef(String field) {
    }

    private record EntRef(String field) {
    }

    /** A {@code Pair.of(MemoryModuleType, MemoryStatus)} condition pair. */
    private record CondRef(String memory, String status) {
    }

    /** A set factory result carrying condition pairs and bare erase memories. */
    private record SetVals(List<CondRef> conds, List<String> erase) {
    }

    private record PendingNew(String desc) {
    }

    /** An accumulating list/builder marker for the {@code ImmutableList.builder()} pattern. */
    private static final class Acc {
        final List<Object> items = new ArrayList<>();
    }

    /** Per-entity scan state: which classes may have their helpers inlined, plus memoisation. */
    private static final class BrainCtx {
        final Set<String> roots = new HashSet<>();
        final Map<String, List<Object>> memo = new HashMap<>();
        final Set<String> visiting = new HashSet<>();
    }

    private static final String BEHAVIOR_CONTROL = "net/minecraft/world/entity/ai/behavior/BehaviorControl";
    private static final String ACTIVITY_DATA = "net/minecraft/world/entity/ai/ActivityData";
    private static final String ACTIVITY = "net/minecraft/world/entity/schedule/Activity";
    private static final String DECLARATIVE = "net/minecraft/world/entity/ai/behavior/declarative/";
    private static final String PAIR = "com/mojang/datafixers/util/Pair";
    private static final String IMMUTABLE_LIST = "com/google/common/collect/ImmutableList";
    private static final String JAVA_UTIL_LIST = "java/util/List";
    private static final String MEMORY_MODULE_TYPE = "net/minecraft/world/entity/ai/memory/MemoryModuleType";
    private static final String MEMORY_STATUS = "net/minecraft/world/entity/ai/memory/MemoryStatus";
    private static final String ENTITY_TYPES = "net/minecraft/world/entity/EntityTypes";

    /**
     * The brain of one entity type: its {@code Brain.provider} call in the class initializer
     * names the memory and sensor types and carries the {@code ActivitySupplier} method
     * reference whose activities are then scanned like the goal chains.
     */
    static BrainInfo brainOf(String entityInternal) {
        ClassNode node = node(entityInternal);
        if (node == null) {
            return BrainInfo.EMPTY;
        }
        MethodNode clinit = null;
        for (MethodNode method : node.methods) {
            if (method.name.equals("<clinit>")) {
                clinit = method;
                break;
            }
        }
        if (clinit == null) {
            return BrainInfo.EMPTY;
        }

        int providerIndex = -1;
        List<AbstractInsnNode> insns = new ArrayList<>();
        clinit.instructions.forEach(insns::add);
        for (int i = 0; i < insns.size(); i++) {
            AbstractInsnNode insn = insns.get(i);
            if (insn instanceof MethodInsnNode call
                    && call.getOpcode() == Opcodes.INVOKESTATIC
                    && call.owner.equals("net/minecraft/world/entity/ai/Brain")
                    && call.name.equals("provider")) {
                providerIndex = i;
            }
        }
        if (providerIndex < 0) {
            if (System.getenv("MOB_DEBUG") != null) {
                System.err.println("brainOf " + entityInternal + ": no provider call");
            }
            return BrainInfo.EMPTY;
        }

        // The activity supplier is the invokedynamic feeding the provider call; its impl
        // handle names the method that builds the activity list.
        Handle supplier = null;
        for (int i = providerIndex - 1; i >= 0 && i > providerIndex - 12; i--) {
            AbstractInsnNode insn = insns.get(i);
            if (insn instanceof InvokeDynamicInsnNode indy
                    && indy.bsm.getOwner().equals("java/lang/invoke/LambdaMetafactory")) {
                for (Object arg : indy.bsmArgs) {
                    if (arg instanceof Handle handle) {
                        supplier = handle;
                        break;
                    }
                }
                if (supplier != null) {
                    break;
                }
            }
        }

        List<String> memories = new ArrayList<>();
        List<String> sensors = new ArrayList<>();
        collectBrainCollections(insns, providerIndex, memories, sensors);

        List<BrainActivity> activities = new ArrayList<>();
        if (supplier != null && !supplier.getName().equals("<init>")) {
            BrainCtx ctx = new BrainCtx();
            ctx.roots.add(entityInternal);
            ctx.roots.add(supplier.getOwner());
            List<Object> items = callMethod(supplier.getOwner(), supplier.getName(),
                    supplier.getDesc(), ctx);
            for (Object item : items) {
                if (item instanceof BrainActivity activity) {
                    activities.add(activity);
                }
            }
        }
        if (System.getenv("MOB_DEBUG") != null) {
            System.err.println("brainOf " + entityInternal + ": provider@" + providerIndex
                    + " supplier=" + (supplier == null ? "null" : supplier.getOwner() + "."
                            + supplier.getName() + supplier.getDesc())
                    + " mem=" + memories + " sen=" + sensors);
        }
        return new BrainInfo(List.copyOf(activities), List.copyOf(memories),
                List.copyOf(sensors));
    }

    /**
     * The two {@code List.of(...)} arguments in front of {@code Brain.provider`` carry the
     * memory module types and sensor types; their {@code GETSTATIC} fields name them.
     */
    private static void collectBrainCollections(List<AbstractInsnNode> insns, int providerIndex,
            List<String> memories, List<String> sensors) {
        // Brain.provider(memories, sensors, supplier): the two List.of calls nearest the
        // provider are the sensor list (closest) and the memory list (before it); the
        // registry fields sit in the argument windows in front of each call.
        int sensorOf = -1;
        int memoryOf = -1;
        for (int i = providerIndex - 1; i >= 0; i--) {
            if (isListOf(insns.get(i))) {
                if (sensorOf < 0) {
                    sensorOf = i;
                }
                else {
                    memoryOf = i;
                    break;
                }
            }
        }
        if (memoryOf < 0) {
            // Pattern not recognised; sweep the whole window for both registries.
            for (int i = Math.max(0, providerIndex - 80); i < providerIndex; i++) {
                collectRegistryField(insns.get(i), memories, sensors);
            }
            return;
        }
        int memoryFloor = Math.max(0, memoryOf - 80);
        int memoryStart = memoryFloor;
        for (int i = memoryOf - 1; i > memoryFloor; i--) {
            AbstractInsnNode insn = insns.get(i);
            if (isListOf(insn) || (insn instanceof FieldInsnNode put
                    && put.getOpcode() == Opcodes.PUTSTATIC)) {
                memoryStart = i + 1;
                break;
            }
        }
        for (int i = memoryStart; i < memoryOf; i++) {
            AbstractInsnNode insn = insns.get(i);
            if (insn instanceof FieldInsnNode field && field.getOpcode() == GETSTATIC
                    && field.owner.equals("net/minecraft/world/entity/ai/memory/MemoryModuleType")
                    && !memories.contains(field.name)) {
                memories.add(field.name);
            }
        }
        for (int i = memoryOf + 1; i < sensorOf; i++) {
            AbstractInsnNode insn = insns.get(i);
            if (insn instanceof FieldInsnNode field && field.getOpcode() == GETSTATIC
                    && field.owner.equals("net/minecraft/world/entity/ai/sensing/SensorType")) {
                if (!sensors.contains(field.name)) {
                    sensors.add(field.name);
                }
            }
        }
    }

    private static boolean isListOf(AbstractInsnNode insn) {
        return insn instanceof MethodInsnNode call
                && call.getOpcode() == Opcodes.INVOKEINTERFACE
                && call.owner.equals("java/util/List") && call.name.equals("of");
    }

    private static void collectRegistryField(AbstractInsnNode insn, List<String> memories,
            List<String> sensors) {
        if (insn instanceof FieldInsnNode field && field.getOpcode() == GETSTATIC) {
            if (field.owner.equals("net/minecraft/world/entity/ai/memory/MemoryModuleType")
                    && !memories.contains(field.name)) {
                memories.add(field.name);
            }
            else if (field.owner.equals("net/minecraft/world/entity/ai/sensing/SensorType")
                    && !sensors.contains(field.name)) {
                sensors.add(field.name);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Brain method scanning
    // ---------------------------------------------------------------------------------------------

    /**
     * The flattened products of one method: {@link BrainActivity} entries for activity
     * factories, {@link BrainBehavior} entries for behavior producers, in production order.
     * Memoised per {@code owner.name+desc}; cycles answer empty.
     */
    private static List<Object> callMethod(String owner, String name, String desc, BrainCtx ctx) {
        String key = owner + "." + name + desc;
        List<Object> cached = ctx.memo.get(key);
        if (cached != null) {
            return cached;
        }
        if (!ctx.visiting.add(key)) {
            return List.of();
        }
        ctx.roots.add(owner);
        List<Object> result = List.of();
        ClassNode ownerNode = node(owner);
        if (ownerNode != null) {
            MethodNode method = findMethodByDesc(ownerNode, name, desc);
            if (method == null) {
                method = findMethodAnyDesc(ownerNode, name);
            }
            if (method != null) {
                List<Object> items = simulate(method, ctx);
                result = items == null ? naiveItems(method, ctx) : items;
            }
        }
        ctx.visiting.remove(key);
        ctx.memo.put(key, result);
        return result;
    }

    private static MethodNode findMethodByDesc(ClassNode owner, String name, String desc) {
        for (MethodNode method : owner.methods) {
            if (method.name.equals(name) && method.desc.equals(desc)) {
                return method;
            }
        }
        return null;
    }

    private static MethodNode findMethodAnyDesc(ClassNode owner, String name) {
        for (MethodNode method : owner.methods) {
            if (method.name.equals(name)) {
                return method;
            }
        }
        return null;
    }

    // ----- stack simulation -------------------------------------------------

    /**
     * Interprets a method's straight-line bytecode, tracking which stack slots carry
     * behavior/activity items so {@code ActivityData.create} and {@code ImmutableList.of}
     * can be resolved to real entries. Returns null when the method branches or uses an
     * instruction the simulation does not model; the caller then falls back to
     * {@link #naiveItems}.
     */
    private static List<Object> simulate(MethodNode method, BrainCtx ctx) {
        List<Object> stack = new ArrayList<>();
        Map<Integer, Object> locals = new HashMap<>();
        List<Object> lost = new ArrayList<>();
        Object returned = null;

        List<AbstractInsnNode> insns = new ArrayList<>();
        method.instructions.forEach(insns::add);
        for (AbstractInsnNode insn : insns) {
            int op = insn.getOpcode();
            if (op < 0 || insn instanceof LabelNode || insn instanceof LineNumberNode
                    || insn instanceof FrameNode) {
                continue;
            }
            if (insn instanceof JumpInsnNode || insn instanceof TableSwitchInsnNode
                    || insn instanceof LookupSwitchInsnNode) {
                return null;
            }
            if (insn instanceof VarInsnNode var) {
                if (isStore(op)) {
                    locals.put(var.var, pop(stack));
                }
                else {
                    stack.add(locals.getOrDefault(var.var, OTHER));
                }
                continue;
            }
            if (insn instanceof LdcInsnNode ldc) {
                stack.add(constant(ldc.cst));
                continue;
            }
            if (insn instanceof IntInsnNode intInsn) {
                switch (intInsn.getOpcode()) {
                    case Opcodes.BIPUSH, Opcodes.SIPUSH -> stack.add(new IntVal(intInsn.operand));
                    case Opcodes.IINC -> { /* no stack effect */ }
                    default -> {
                        pop(stack, 1);
                        stack.add(OTHER);
                    }
                }
                continue;
            }
            if (insn instanceof TypeInsnNode type) {
                if (type.getOpcode() == Opcodes.CHECKCAST) {
                    continue;
                }
                if (type.getOpcode() == Opcodes.NEW) {
                    stack.add(new PendingNew(type.desc));
                    continue;
                }
                pop(stack, 1);
                stack.add(OTHER);
                continue;
            }
            if (insn instanceof FieldInsnNode field) {
                if (field.getOpcode() == GETSTATIC) {
                    stack.add(staticMarker(field));
                }
                else if (field.getOpcode() == Opcodes.PUTFIELD) {
                    pop(stack, 2);
                }
                else {
                    pop(stack, 1);
                }
                continue;
            }
            if (insn instanceof MethodInsnNode call) {
                CallOut out = invoke(call.owner, call.name, call.desc, call.getOpcode(),
                        stack, lost, ctx);
                if (out.marker() != null) {
                    stack.add(out.marker());
                }
                continue;
            }
            if (insn instanceof InvokeDynamicInsnNode indy) {
                pop(stack, argCount(indy.desc));
                stack.add(OTHER);
                continue;
            }
            if (op == Opcodes.POP) {
                pop(stack, 1);
                continue;
            }
            if (op == Opcodes.ACONST_NULL) {
                stack.add(OTHER);
                continue;
            }
            Double constant = constantNumber(op);
            if (constant != null) {
                stack.add(new NumVal(constant));
                continue;
            }
            if (op >= Opcodes.LCONST_0 && op <= Opcodes.DCONST_1) {
                stack.add(OTHER);
                continue;
            }
            if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) {
                stack.add(new IntVal(op - Opcodes.ICONST_0));
                continue;
            }
            if (op == Opcodes.POP2) {
                pop(stack, 2);
                continue;
            }
            if (op == Opcodes.DUP) {
                stack.add(stack.isEmpty() ? OTHER : stack.get(stack.size() - 1));
                continue;
            }
            if (op == Opcodes.DUP_X1) {
                Object a = pop(stack);
                Object b = pop(stack);
                stack.add(a);
                stack.add(b);
                stack.add(a);
                continue;
            }
            if (op == Opcodes.DUP_X2) {
                Object a = pop(stack);
                Object b = pop(stack);
                Object c = pop(stack);
                stack.add(a);
                stack.add(c);
                stack.add(b);
                stack.add(a);
                continue;
            }
            if (op == Opcodes.DUP2) {
                Object a = pop(stack);
                Object b = pop(stack);
                stack.add(b);
                stack.add(a);
                stack.add(b);
                stack.add(a);
                continue;
            }
            if (op == Opcodes.SWAP) {
                Object a = pop(stack);
                Object b = pop(stack);
                stack.add(a);
                stack.add(b);
                continue;
            }
            if (op == Opcodes.ATHROW) {
                return null;
            }
            if (op == Opcodes.ARETURN || op == Opcodes.RETURN) {
                returned = op == Opcodes.ARETURN ? pop(stack) : null;
                break;
            }
            // Arithmetic, conversions, comparisons and array operations: value-neutral
            // approximations are enough — only object identity matters here.
            if (op >= Opcodes.IADD && op <= Opcodes.DREM) {
                pop(stack, 2);
                stack.add(OTHER);
            }
            else if (op >= Opcodes.INEG && op <= Opcodes.DNEG) {
                pop(stack, 1);
                stack.add(OTHER);
            }
            else if (op >= Opcodes.ISHL && op <= Opcodes.LXOR) {
                pop(stack, 2);
                stack.add(OTHER);
            }
            else if (op >= Opcodes.I2L && op <= Opcodes.I2S) {
                pop(stack, 1);
                stack.add(OTHER);
            }
            else if (op >= Opcodes.LCMP && op <= Opcodes.DCMPG) {
                pop(stack, 2);
                stack.add(OTHER);
            }
            else if (op >= Opcodes.IALOAD && op <= Opcodes.SALOAD) {
                pop(stack, 2);
                stack.add(OTHER);
            }
            else if (op >= Opcodes.IASTORE && op <= Opcodes.SASTORE) {
                pop(stack, 3);
            }
            else if (op == Opcodes.ARRAYLENGTH) {
                pop(stack, 1);
                stack.add(OTHER);
            }
            else if (op == Opcodes.MONITORENTER || op == Opcodes.MONITOREXIT) {
                pop(stack, 1);
            }
            // Anything else (IINC arrives as IntInsnNode) leaves the stack alone.
        }

        List<Object> items = itemsOf(returned);
        if (items.isEmpty()) {
            items = lost;
        }
        return items;
    }

    private static final Object OTHER = new Object();

    private static boolean isStore(int op) {
        // ISTORE(54) through ASTORE_3(78); the _n forms share the range.
        return op >= Opcodes.ISTORE && op <= 78;
    }

    private static Object pop(List<Object> stack) {
        return stack.isEmpty() ? OTHER : stack.remove(stack.size() - 1);
    }

    private static void pop(List<Object> stack, int count) {
        for (int i = 0; i < count; i++) {
            pop(stack);
        }
    }

    private static int argCount(String desc) {
        return Type.getArgumentTypes(desc).length;
    }

    private record CallOut(Object marker, boolean accounted) {
    }

    /**
     * Resolves one method call's stack effect and result marker; argument item lists the
     * call consumed without propagating them are rescued into {@code lost}.
     */
    private static CallOut invoke(String owner, String name, String desc, int opcode,
            List<Object> stack, List<Object> lost, BrainCtx ctx) {
        int args = argCount(desc);
        boolean hasReceiver = opcode != Opcodes.INVOKESTATIC;
        int total = args + (hasReceiver ? 1 : 0);
        List<Object> popped = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            popped.add(0, pop(stack));
        }
        Object receiver = hasReceiver ? popped.get(0) : null;
        List<Object> callArgs = hasReceiver
                ? new ArrayList<>(popped.subList(1, popped.size())) : popped;

        CallOut out;
        if (opcode == Opcodes.INVOKESPECIAL && name.equals("<init>")) {
            out = initResult(owner, callArgs, receiver, stack);
        }
        else {
            out = dispatch(owner, name, desc, opcode, callArgs, receiver, ctx);
        }
        if (!out.accounted()) {
            for (Object arg : callArgs) {
                lost.addAll(itemsOf(arg));
            }
        }
        return out;
    }

    /**
     * {@code <init>} consumes the uninitialised reference and its arguments and leaves the
     * constructed object behind: the {@code dup} javac emits before the call leaves a second
     * pending reference underneath, which the result replaces.
     */
    private static CallOut initResult(String owner, List<Object> args, Object receiver,
            List<Object> stack) {
        String ownerDesc = receiver instanceof PendingNew pending ? pending.desc() : owner;
        if (receiver instanceof PendingNew
                && !stack.isEmpty()
                && stack.get(stack.size() - 1) instanceof PendingNew below
                && below.desc().equals(ownerDesc)) {
            pop(stack);
        }
        return initCall(ownerDesc, args);
    }

    private static CallOut dispatch(String owner, String name, String desc, int opcode,
            List<Object> callArgs, Object receiver, BrainCtx ctx) {
        String returnInternal = returnInternal(desc);
        boolean returnsVoid = "V".equals(Type.getReturnType(desc).getDescriptor());

        // Boxing keeps the tracked value so Integer.valueOf(7) still reads as an int.
        if (owner.startsWith("java/lang/") && name.equals("valueOf")) {
            Object arg = callArgs.isEmpty() ? OTHER : callArgs.get(0);
            return new CallOut(arg == OTHER ? OTHER : arg, true);
        }

        // Pair.of(behavior, weight): the weight is the second argument.
        if (owner.equals("com/mojang/datafixers/util/Pair") && name.equals("of")) {
            return pairCall(callArgs);
        }

        // ActivityData.create and the record constructor.
        if (owner.equals(ACTIVITY_DATA)) {
            if (name.equals("createPriorityPairs")) {
                return priorityPairs(callArgs);
            }
            return activityCall(callArgs);
        }

        // ImmutableList.builder() and Lists.newArrayList* produce accumulators.
        if ((owner.equals("com/google/common/collect/ImmutableList") && name.equals("builder"))
                || (owner.equals("com/google/common/collect/Lists")
                        && name.startsWith("newArrayList"))) {
            return new CallOut(new Acc(), true);
        }

        // Collection factories flatten their item arguments into one list.
        if (isCollectionFactory(owner, name)) {
            List<Object> items = new ArrayList<>();
            List<CondRef> conds = new ArrayList<>();
            List<String> erase = new ArrayList<>();
            for (Object arg : callArgs) {
                items.addAll(itemsOf(arg));
                if (arg instanceof CondRef cond) {
                    conds.add(cond);
                }
                else if (arg instanceof MemRef mem) {
                    erase.add(mem.field());
                }
            }
            return conds.isEmpty() && erase.isEmpty()
                    ? new CallOut(new Vals(items), true)
                    : new CallOut(new SetVals(conds, erase), true);
        }

        // Builder.add/addAll/build and List.add on tracked accumulators.
        if (name.equals("add") || name.equals("addAll") || name.equals("build")) {
            CallOut acc = accumulatorCall(name, receiver, callArgs);
            if (acc != null) {
                return acc;
            }
        }
        if (name.equals("unmodifiableList") || name.equals("unmodifiableSet")) {
            Object arg = callArgs.isEmpty() ? OTHER : callArgs.get(0);
            return new CallOut(arg, true);
        }

        if (returnsVoid) {
            return new CallOut(null, false);
        }

        if (returnInternal != null && isBehaviorType(returnInternal)) {
            return behaviorCall(owner, name, desc, callArgs, ctx);
        }
        if (ACTIVITY_DATA.equals(returnInternal)) {
            List<Object> items = callMethod(owner, name, desc, ctx);
            return new CallOut(new Vals(items), true);
        }
        if ((PAIR.equals(returnInternal) || JAVA_UTIL_LIST.equals(returnInternal)
                || IMMUTABLE_LIST.equals(returnInternal))
                && scannableBrainClass(owner, ctx)) {
            List<Object> items = callMethod(owner, name, desc, ctx);
            return new CallOut(new Vals(items), true);
        }
        return new CallOut(OTHER, false);
    }

    /**
     * Whether a helper method's body is worth simulating: classes already on the scan
     * path, the {@code *Ai} helpers, and the {@code world.entity.ai} package tree where
     * shared behavior packages such as {@code VillagerGoalPackages} live.
     */
    private static boolean scannableBrainClass(String owner, BrainCtx ctx) {
        return ctx.roots.contains(owner)
                || simpleName(owner).endsWith("Ai")
                || owner.startsWith("net/minecraft/world/entity/ai/");
    }

    /** {@code new X(...)}: a behavior class contributes its simple name unless an argument
     * already carries items (decorator wrappers propagate the wrapped behavior). */
    private static CallOut initCall(String owner, List<Object> args) {
        if (owner.equals("java/util/ArrayList")) {
            return new CallOut(new Acc(), true);
        }
        List<Object> carried = carriedItems(args);
        if (isBehaviorType(owner)) {
            if (!carried.isEmpty()) {
                return new CallOut(new Vals(tagGroup(carried, wrapperGroup(owner, "<init>"))), true);
            }
            return new CallOut(new Vals(List.of(
                    new BrainBehavior(simpleName(owner), -1, behaviorParams(args), null))), true);
        }
        if (ACTIVITY_DATA.equals(owner)) {
            return activityCall(args);
        }
        return new CallOut(OTHER, carried.isEmpty());
    }

    private static CallOut pairCall(List<Object> args) {
        if (args.size() < 2) {
            return new CallOut(OTHER, false);
        }
        // Vanilla writes the pair both ways: Pair.of(weight, behavior) in the shared
        // packages and Pair.of(behavior, weight) in the per-mob Ai helpers. The weight
        // is the IntVal side; when neither side is a constant the side carrying items
        // is the behavior.
        Object first = args.get(0);
        Object second = args.get(1);
        // Pair.of(MemoryModuleType, MemoryStatus) builds an activity condition, not a behavior.
        if ((first instanceof MemRef && second instanceof StatRef)
                || (first instanceof StatRef && second instanceof MemRef)) {
            MemRef mem = first instanceof MemRef m ? m : (MemRef) second;
            StatRef stat = second instanceof StatRef s ? s : (StatRef) first;
            return new CallOut(new CondRef(mem.field(), stat.field()), true);
        }
        Object behaviorArg;
        Object weightArg;
        if (first instanceof IntVal && !(second instanceof IntVal)) {
            weightArg = first;
            behaviorArg = second;
        }
        else if (second instanceof IntVal && !(first instanceof IntVal)) {
            behaviorArg = first;
            weightArg = second;
        }
        else if (!itemsOf(second).isEmpty() && itemsOf(first).isEmpty()) {
            weightArg = first;
            behaviorArg = second;
        }
        else {
            behaviorArg = first;
            weightArg = second;
        }
        int priority = weightArg instanceof IntVal i ? i.value() : -1;
        List<Object> items = new ArrayList<>();
        for (Object item : itemsOf(behaviorArg)) {
            if (item instanceof BrainBehavior behavior) {
                items.add(new BrainBehavior(behavior.kind(), priority, behavior.params(),
                        behavior.group()));
            }
        }
        return new CallOut(new Vals(items), true);
    }

    private static CallOut activityCall(List<Object> args) {
        String name = "?";
        int priority = -1;
        List<BrainBehavior> behaviors = new ArrayList<>();
        List<BrainCondition> conditions = new ArrayList<>();
        List<String> erase = new ArrayList<>();
        for (Object arg : args) {
            if (arg instanceof ActRef act) {
                name = act.name();
            }
            else if (arg instanceof SetVals set) {
                for (CondRef cond : set.conds()) {
                    conditions.add(new BrainCondition(cond.memory(), cond.status()));
                }
                erase.addAll(set.erase());
            }
            else if (arg instanceof MemRef mem) {
                // create(Activity, int, List, MemoryModuleType): the bare memory is erased on stop.
                erase.add(mem.field());
            }
            else if (arg instanceof IntVal i && priority < 0) {
                priority = i.value();
            }
            else {
                for (Object item : itemsOf(arg)) {
                    if (item instanceof BrainBehavior behavior) {
                        behaviors.add(behavior);
                    }
                }
            }
        }
        BrainActivity activity = new BrainActivity(name, priority, List.copyOf(behaviors),
                List.copyOf(conditions), List.copyOf(erase));
        // ActivityData.create(Activity, int, List<BehaviorControl>) applies the int as
        // the uniform pair weight of every behaviour in the list.
        if (priority >= 0) {
            List<BrainBehavior> weighted = new ArrayList<>(behaviors.size());
            for (BrainBehavior behavior : behaviors) {
                weighted.add(behavior.priority() < 0
                        ? new BrainBehavior(behavior.kind(), priority, behavior.params(),
                                behavior.group())
                        : behavior);
            }
            activity = new BrainActivity(name, priority, List.copyOf(weighted),
                    List.copyOf(conditions), List.copyOf(erase));
        }
        if ("?".equals(name) && System.getenv("MOB_DEBUG") != null) {
            System.err.println("activityCall args=" + args.stream()
                    .map(a -> a == null ? "null" : a.getClass().getSimpleName()).toList()
                    + " behaviors=" + behaviors.size());
        }
        return new CallOut(activity, true);
    }

    private static CallOut accumulatorCall(String name, Object receiver,
            List<Object> args) {
        if (!(receiver instanceof Acc acc)) {
            return null;
        }
        if (name.equals("build")) {
            return new CallOut(new Vals(List.copyOf(acc.items)), true);
        }
        for (Object arg : args) {
            acc.items.addAll(itemsOf(arg));
        }
        return new CallOut(acc, true);
    }

    private static CallOut behaviorCall(String owner, String name, String desc,
            List<Object> args, BrainCtx ctx) {
        // Transparent wrappers propagate the behavior they wrap (triggerIf, sequence,
        // RunOne's list argument, decorator constructors).
        List<Object> carried = carriedItems(args);
        if (!carried.isEmpty()) {
            return new CallOut(new Vals(tagGroup(carried, wrapperGroup(owner, name))), true);
        }
        if (ctx.roots.contains(owner) || simpleName(owner).endsWith("Ai")) {
            List<Object> items = callMethod(owner, name, desc, ctx);
            if (!items.isEmpty()) {
                return new CallOut(new Vals(items), true);
            }
        }
        String kind = owner.startsWith(DECLARATIVE)
                ? "BehaviorBuilder." + name
                : simpleName(owner);
        return new CallOut(new Vals(List.of(
                new BrainBehavior(kind, -1, behaviorParams(args), null))), true);
    }

    private static List<Object> carriedItems(List<Object> args) {
        List<Object> carried = new ArrayList<>();
        for (Object arg : args) {
            carried.addAll(itemsOf(arg));
        }
        return carried;
    }

    /** Best-effort behavior parameters: the first target type, memory module and speed constant. */
    private static Map<String, Object> behaviorParams(List<Object> args) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (Object arg : args) {
            if (arg instanceof EntRef ent && !params.containsKey("target")) {
                params.put("target", ent.field());
            }
            else if (arg instanceof MemRef mem && !params.containsKey("memory")) {
                params.put("memory", mem.field());
            }
            else if (arg instanceof NumVal num && !params.containsKey("speed")) {
                params.put("speed", num.value());
            }
        }
        return params;
    }

    /** The wrapper group carried behaviors are tagged with when they are flattened out. */
    private static String wrapperGroup(String owner, String name) {
        if (owner.endsWith("/RunOne") || name.equals("runOne")) {
            return "run_one";
        }
        if (owner.endsWith("/GateBehavior")) {
            return "gate";
        }
        if (name.equals("sequence")) {
            return "sequence";
        }
        if (name.startsWith("triggerIf")) {
            return "trigger_if";
        }
        return "wrapped";
    }

    private static List<Object> tagGroup(List<Object> items, String group) {
        List<Object> tagged = new ArrayList<>(items.size());
        for (Object item : items) {
            tagged.add(item instanceof BrainBehavior behavior
                    ? new BrainBehavior(behavior.kind(), behavior.priority(), behavior.params(), group)
                    : item);
        }
        return tagged;
    }

    /** {@code ActivityData.createPriorityPairs(int, list)}: the int weights every behavior. */
    private static CallOut priorityPairs(List<Object> args) {
        int weight = args.isEmpty() || !(args.get(0) instanceof IntVal i) ? -1 : i.value();
        List<Object> items = new ArrayList<>();
        for (int a = 1; a < args.size(); a++) {
            for (Object item : itemsOf(args.get(a))) {
                if (item instanceof BrainBehavior behavior) {
                    items.add(new BrainBehavior(behavior.kind(),
                            weight < 0 ? behavior.priority() : weight, behavior.params(),
                            behavior.group()));
                }
            }
        }
        return new CallOut(new Vals(items), true);
    }

    /** The stack marker a registry or schedule getstatic contributes to the simulation. */
    private static Object staticMarker(FieldInsnNode field) {
        return switch (field.owner) {
            case ACTIVITY -> new ActRef(field.name);
            case MEMORY_MODULE_TYPE -> new MemRef(field.name);
            case MEMORY_STATUS -> new StatRef(field.name);
            case ENTITY_TYPES -> new EntRef(field.name);
            default -> OTHER;
        };
    }

    /** Integer constants stay {@link IntVal} (pair weights); float/double become {@link NumVal}. */
    private static Object constant(Object cst) {
        if (cst instanceof Integer i) {
            return new IntVal(i);
        }
        if (cst instanceof Float f) {
            return new NumVal(f);
        }
        if (cst instanceof Double d) {
            return new NumVal(d);
        }
        return OTHER;
    }

    /**
     * The value a zero-operand constant push carries: the float family (fconst_0 through
     * fconst_2) counts up from zero, the double family restarts; long constants and every
     * other opcode answer null.
     */
    private static Double constantNumber(int op) {
        if (op > Opcodes.LCONST_1 && op < Opcodes.DCONST_0) {
            return (double) (op - Opcodes.FCONST_0);
        }
        if (op >= Opcodes.DCONST_0 && op <= Opcodes.DCONST_1) {
            return (double) (op - Opcodes.DCONST_0);
        }
        return null;
    }

    /** The item list a stack marker carries: lists unwrap, scalars become singletons. */
    private static List<Object> itemsOf(Object marker) {
        if (marker instanceof Vals vals) {
            return vals.items();
        }
        if (marker instanceof Acc acc) {
            return List.copyOf(acc.items);
        }
        if (marker instanceof BrainActivity || marker instanceof BrainBehavior) {
            return List.of(marker);
        }
        return List.of();
    }

    private static boolean isCollectionFactory(String owner, String name) {
        return (owner.equals("java/util/List") || owner.equals("java/util/Set")
                || owner.equals("com/google/common/collect/ImmutableList")
                || owner.equals("com/google/common/collect/ImmutableSet")
                || owner.equals("java/util/Arrays") || owner.equals("java/util/Collections"))
                && (name.equals("of") || name.equals("copyOf") || name.equals("asList")
                        || name.equals("singleton") || name.equals("singletonList")
                        || name.equals("emptyList") || name.equals("emptySet"));
    }

    private static String returnInternal(String desc) {
        Type type = Type.getReturnType(desc);
        return type.getSort() == Type.OBJECT ? type.getInternalName() : null;
    }

    // ----- fallback ---------------------------------------------------------

    /**
     * Producer-order scan used when the method branches: every behavior-looking
     * construction contributes its kind, helper calls in AI classes recurse, and
     * {@code ActivityData.create} sites become activities with the behaviours seen
     * before them.
     */
    private static List<Object> naiveItems(MethodNode method, BrainCtx ctx) {
        List<Object> items = new ArrayList<>();
        List<AbstractInsnNode> insns = new ArrayList<>();
        method.instructions.forEach(insns::add);
        // Behaviors accumulate into `pending` and are claimed by the next
        // ActivityData.create; `segmentStart` marks where the current Pair.of's
        // behavior began so its weight can be applied retroactively.
        List<BrainBehavior> pending = new ArrayList<>();
        int segmentStart = 0;
        int lastCreate = -1;
        Integer pendingWeight = null;
        for (int i = 0; i < insns.size(); i++) {
            AbstractInsnNode insn = insns.get(i);
            // Behaviour classes are counted at their <init>: the NEW and the
            // constructor always pair up, and <init> also covers factories.
            if (insn instanceof MethodInsnNode call) {
                if (call.getOpcode() == Opcodes.INVOKESPECIAL && call.name.equals("<init>")) {
                    if (isBehaviorType(call.owner)) {
                        pending.add(new BrainBehavior(simpleName(call.owner), -1,
                                naiveParams(insns, i), null));
                    }
                    continue;
                }
                if (call.owner.startsWith("java/lang/") && call.name.equals("valueOf")) {
                    pendingWeight = precedingInt(insns, i);
                    continue;
                }
                if (call.owner.equals(PAIR) && call.name.equals("of")) {
                    if (pendingWeight != null) {
                        for (int j = segmentStart; j < pending.size(); j++) {
                            BrainBehavior behavior = pending.get(j);
                            if (behavior.priority() < 0) {
                                pending.set(j, new BrainBehavior(behavior.kind(), pendingWeight));
                            }
                        }
                        pendingWeight = null;
                    }
                    segmentStart = pending.size();
                    continue;
                }
                String returnInternal = returnInternal(call.desc);
                if (returnInternal != null && ACTIVITY_DATA.equals(returnInternal)) {
                    int[] header = naiveActivityHeader(insns, i);
                    items.add(new BrainActivity(header[0] >= 0
                                    ? ((FieldInsnNode) insns.get(header[0])).name : "?",
                            header[1], List.copyOf(pending),
                            naiveConditions(insns, lastCreate + 1, i),
                            naiveErase(insns, call, lastCreate + 1, i)));
                    pending.clear();
                    segmentStart = 0;
                    lastCreate = i;
                }
                else if (returnInternal != null && isBehaviorType(returnInternal)) {
                    for (Object item : naiveBehaviorCall(call, ctx)) {
                        if (item instanceof BrainBehavior behavior) {
                            pending.add(behavior);
                        }
                    }
                }
                else if ((PAIR.equals(returnInternal)
                        || "java/util/List".equals(returnInternal)
                        || "com/google/common/collect/ImmutableList".equals(returnInternal))
                        && scannableBrainClass(call.owner, ctx)) {
                    for (Object item : naiveCallItems(call, ctx)) {
                        if (item instanceof BrainActivity activity) {
                            items.add(activity);
                        }
                        else if (item instanceof BrainBehavior behavior) {
                            pending.add(behavior);
                        }
                    }
                }
            }
        }
        items.addAll(pending);
        return items;
    }

    /** The int constant feeding a boxing call, found a few instructions back. */
    private static Integer precedingInt(List<AbstractInsnNode> insns, int callIndex) {
        for (int i = callIndex - 1; i >= 0 && i > callIndex - 6; i--) {
            Integer value = intConstant(insns.get(i));
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static List<Object> naiveCallItems(MethodInsnNode call, BrainCtx ctx) {
        // Helpers get the full simulator first; only genuinely branching bodies
        // fall back to the producer-order scan inside callMethod.
        return callMethod(call.owner, call.name, call.desc, ctx);
    }

    private static List<Object> naiveBehaviorCall(MethodInsnNode call, BrainCtx ctx) {
        if (call.owner.startsWith(DECLARATIVE)) {
            return List.of(new BrainBehavior("BehaviorBuilder." + call.name, -1));
        }
        if (ctx.roots.contains(call.owner)) {
            List<Object> items = naiveCallItems(call, ctx);
            if (!items.isEmpty()) {
                return items;
            }
        }
        return List.of(new BrainBehavior(simpleName(call.owner), -1));
    }

    /**
     * Locates the {@code Activity.X} getstatic feeding an {@code ActivityData.create} call
     * and reads the priority int between them; returns {@code {getstaticIndex, priority}}.
     */
    private static int[] naiveActivityHeader(List<AbstractInsnNode> insns, int createIndex) {
        int activityGetstatic = -1;
        for (int i = createIndex - 1; i >= 0; i--) {
            AbstractInsnNode insn = insns.get(i);
            if (insn instanceof FieldInsnNode field && field.getOpcode() == GETSTATIC
                    && field.owner.equals(ACTIVITY)) {
                activityGetstatic = i;
                break;
            }
        }
        if (activityGetstatic < 0) {
            return new int[] {-1, -1};
        }
        MethodInsnNode create = (MethodInsnNode) insns.get(createIndex);
        int priority = -1;
        if (create.desc.startsWith("(L" + ACTIVITY + ";I")) {
            for (int i = activityGetstatic + 1; i < createIndex; i++) {
                Integer value = intConstant(insns.get(i));
                if (value != null) {
                    priority = value;
                    break;
                }
            }
        }
        return new int[] {activityGetstatic, priority};
    }

    /**
     * The condition pairs a naive scan sees between two {@code ActivityData.create} sites: a
     * {@code MemoryModuleType} getstatic followed by a {@code MemoryStatus} getstatic and the
     * {@code Pair.of} that joins them.
     */
    private static List<BrainCondition> naiveConditions(List<AbstractInsnNode> insns, int from,
            int to) {
        List<BrainCondition> conditions = new ArrayList<>();
        for (int i = Math.max(0, from); i < to; i++) {
            if (!(insns.get(i) instanceof FieldInsnNode field) || field.getOpcode() != GETSTATIC
                    || !field.owner.equals(MEMORY_STATUS)) {
                continue;
            }
            for (int j = i + 1; j < Math.min(to, i + 4); j++) {
                if (insns.get(j) instanceof MethodInsnNode pair && pair.owner.equals(PAIR)
                        && pair.name.equals("of")) {
                    for (int k = i - 1; k >= Math.max(0, i - 6); k--) {
                        if (insns.get(k) instanceof FieldInsnNode mem
                                && mem.getOpcode() == GETSTATIC
                                && mem.owner.equals(MEMORY_MODULE_TYPE)) {
                            conditions.add(new BrainCondition(mem.name, field.name));
                            break;
                        }
                    }
                    break;
                }
            }
        }
        return conditions;
    }

    /**
     * The erase memory of {@code create(Activity, int, List, MemoryModuleType)}: the getstatic
     * pushed immediately before the call.
     */
    private static List<String> naiveErase(List<AbstractInsnNode> insns, MethodInsnNode call,
            int from, int to) {
        if (!call.desc.contains("L" + MEMORY_MODULE_TYPE + ";)")) {
            return List.of();
        }
        for (int i = to - 1; i >= Math.max(0, to - 6); i--) {
            if (insns.get(i) instanceof FieldInsnNode field && field.getOpcode() == GETSTATIC
                    && field.owner.equals(MEMORY_MODULE_TYPE)) {
                return List.of(field.name);
            }
        }
        return List.of();
    }

    /**
     * The parameters a branching method's behavior construction left behind: the registry
     * getstatics and speed constants between the {@code new} and the {@code <init>}.
     */
    private static Map<String, Object> naiveParams(List<AbstractInsnNode> insns, int initIndex) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (int i = initIndex - 1; i >= 0 && i > initIndex - 24; i--) {
            AbstractInsnNode insn = insns.get(i);
            if (insn instanceof TypeInsnNode type && type.getOpcode() == Opcodes.NEW) {
                break;
            }
            if (insn instanceof MethodInsnNode prev && prev.name.equals("<init>")) {
                break;
            }
            if (insn instanceof FieldInsnNode field && field.getOpcode() == GETSTATIC) {
                if (field.owner.equals(ENTITY_TYPES) && !params.containsKey("target")) {
                    params.put("target", field.name);
                }
                else if (field.owner.equals(MEMORY_MODULE_TYPE) && !params.containsKey("memory")) {
                    params.put("memory", field.name);
                }
            }
            else if (!params.containsKey("speed")) {
                Double value = null;
                if (insn instanceof LdcInsnNode ldc) {
                    if (ldc.cst instanceof Float f) {
                        value = f.doubleValue();
                    }
                    else if (ldc.cst instanceof Double d) {
                        value = d;
                    }
                }
                else {
                    value = constantNumber(insn.getOpcode());
                }
                if (value != null) {
                    params.put("speed", value);
                }
            }
        }
        return params;
    }


    // ----- type helpers -----------------------------------------------------

    private static final Map<String, Boolean> BEHAVIOR_TYPES = new HashMap<>();

    /** Whether the named class is (or implements) {@code BehaviorControl}. */
    private static boolean isBehaviorType(String internalName) {
        if (internalName == null || internalName.startsWith("[")) {
            return false;
        }
        Boolean cached = BEHAVIOR_TYPES.get(internalName);
        if (cached != null) {
            return cached;
        }
        boolean result = typeImplements(internalName, BEHAVIOR_CONTROL, new HashSet<>());
        BEHAVIOR_TYPES.put(internalName, result);
        return result;
    }

    private static boolean typeImplements(String internalName, String target,
            Set<String> seen) {
        if (internalName.equals(target) || !seen.add(internalName)) {
            return internalName.equals(target);
        }
        ClassNode node = node(internalName);
        if (node == null) {
            return false;
        }
        for (String iface : node.interfaces) {
            if (typeImplements(iface, target, seen)) {
                return true;
            }
        }
        return node.superName != null && typeImplements(node.superName, target, seen);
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
