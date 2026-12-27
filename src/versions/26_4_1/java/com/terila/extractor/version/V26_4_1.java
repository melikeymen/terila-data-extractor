package com.terila.extractor.version;

// Written by AI
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.terila.extractor.core.ExtractorContext;
import com.terila.extractor.core.FunctionTagSource;
import com.terila.extractor.util.CommandTrees;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.SerializableArgument;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.world.level.block.sounds.BlockSoundSet;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import java.util.List;
import java.util.Optional;

/**
 * Minecraft 26.4.1 adapter.
 *
 * <p>26.4 moved block sounds into the {@code BLOCK_SOUND_SET} datapack registry, replaced
 * {@code ArgumentTypeInfos} with {@code SerializableArgument} types, made
 * {@code StructureTemplate.load} the private-constructor factory, hid the dispatcher inside
 * {@code Commands}' boxes and turned rule tests into codec registry entries.
 */
public final class V26_4_1 implements MinecraftVersion {

    private static final V26_4_1 INSTANCE = new V26_4_1();

    private Registry<BlockSoundSet> soundSets;
    private boolean soundSetsLoaded;

    private V26_4_1() {
    }

    public static V26_4_1 instance() {
        return INSTANCE;
    }

    @Override
    public String id() {
        return "26.4.1";
    }

    @Override
    public String breakSoundName(BlockState state, ExtractorContext context) {
        Registry<BlockSoundSet> sets = soundSets(context);
        if (sets == null) {
            return null;
        }
        return state.getSounds()
                .map(sets::getValue)
                .flatMap(BlockSoundSet::breakSound)
                .map(Holder::value)
                .map(sound -> BuiltInRegistries.SOUND_EVENT.getKey(sound))
                .map(Identifier::toString)
                .orElse(null);
    }

    private Registry<BlockSoundSet> soundSets(ExtractorContext context) {
        if (!soundSetsLoaded) {
            soundSets = context.registry(Registries.BLOCK_SOUND_SET).orElse(null);
            soundSetsLoaded = true;
        }
        return soundSets;
    }

    @Override
    public Optional<CommandDispatcher<CommandSourceStack>> commandDispatcher(Commands commands) {
        // The loaded Commands keeps the dispatcher behind its parse/suggestion boxes; the
        // registration entry points stayed public, so the tree is rebuilt the way the server builds it.
        return Optional.of(CommandTrees.vanillaDispatcher());
    }

    @Override
    public String argumentParserName(ArgumentType<?> argumentType) {
        try {
            var key = BuiltInRegistries.COMMAND_ARGUMENT_TYPE
                    .getKey(SerializableArgument.unwrapOrThrow(argumentType).type());
            return key != null ? key.toString() : null;
        } catch (RuntimeException notSerializable) {
            return null;
        }
    }

    @Override
    public List<MiscRegistrySpec> ruleTestRegistries() {
        // 26.4 turned rule tests into codec entries and added block-entity rule modifiers for the
        // data-driven dispenser rework.
        return List.of(
                new MiscRegistrySpec("rule_test_types", "misc/rule_test_types.json",
                        Registries.RULE_TEST_TYPE),
                new MiscRegistrySpec("rule_block_entity_modifier_types",
                        "misc/rule_block_entity_modifier_types.json",
                        Registries.RULE_BLOCK_ENTITY_MODIFIER));
    }

    @Override
    public int[] structureTemplateSize(CompoundTag tag) {
        StructureTemplate probe = StructureTemplate.load(BuiltInRegistries.BLOCK, tag);
        var loaded = probe.getSize();
        if (loaded == null) {
            return null;
        }
        int[] size = {loaded.getX(), loaded.getY(), loaded.getZ()};
        return size[0] == 0 && size[1] == 0 && size[2] == 0 ? null : size;
    }

    @Override
    public FunctionTagSource functionTags(ServerFunctionLibrary library) {
        return new FunctionTagSource() {
            @Override
            public Iterable<Identifier> tagIds() {
                return library.getAvailableTags();
            }

            @Override
            public List<Identifier> functions(Identifier tag) {
                return library.getTag(tag)
                        .map(functions -> functions.stream().map(CommandFunction::id).toList())
                        .orElse(List.of());
            }

            @Override
            public int functionCount() {
                return library.getFunctions().size();
            }
        };
    }

    @Override
    public FunctionTagSource functionTags(ServerFunctionManager manager) {
        return new FunctionTagSource() {
            @Override
            public Iterable<Identifier> tagIds() {
                return manager.getTagNames();
            }

            @Override
            public List<Identifier> functions(Identifier tag) {
                return manager.getTag(tag)
                        .map(functions -> functions.stream().map(CommandFunction::id).toList())
                        .orElse(List.of());
            }

            @Override
            public int functionCount() {
                int count = 0;
                for (Identifier ignored : manager.getFunctionNames()) {
                    count++;
                }
                return count;
            }
        };
    }
}
