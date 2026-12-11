package com.terila.extractor.version;

// Written by AI
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.terila.extractor.core.ExtractorContext;
import com.terila.extractor.core.FunctionTagSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.synchronization.ArgumentTypeInfos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import java.util.List;
import java.util.Optional;

/**
 * Minecraft 26.3 adapter.
 *
 * <p>26.3 still exposes the pieces 26.4 hid: block sounds live on the state's
 * {@code SoundType}, argument types map back through {@code ArgumentTypeInfos},
 * {@code StructureTemplate} keeps a public constructor, {@code Commands} hands out its
 * dispatcher, rule tests sit in {@code Registries.RULE_TEST} and function tag lookups return
 * plain lists.
 */
public final class V26_3 implements MinecraftVersion {

    private static final V26_3 INSTANCE = new V26_3();

    private V26_3() {
    }

    public static V26_3 instance() {
        return INSTANCE;
    }

    @Override
    public String id() {
        return "26.3";
    }

    @Override
    public String breakSoundName(BlockState state, ExtractorContext context) {
        var soundEvent = state.getSoundType().getBreakSound();
        Identifier key = BuiltInRegistries.SOUND_EVENT.getKey(soundEvent);
        return key != null ? key.toString() : null;
    }

    @Override
    public Optional<CommandDispatcher<CommandSourceStack>> commandDispatcher(Commands commands) {
        return Optional.ofNullable(commands).map(Commands::getDispatcher);
    }

    @Override
    public String argumentParserName(ArgumentType<?> argumentType) {
        // The argument type registry stores the serialisers (ArgumentTypeInfo), so the type has
        // to be mapped back through ArgumentTypeInfos to find its registry name.
        var info = ArgumentTypeInfos.byClass(argumentType);
        var key = BuiltInRegistries.COMMAND_ARGUMENT_TYPE.getKey(info);
        return key != null ? key.toString() : null;
    }

    @Override
    public List<MiscRegistrySpec> ruleTestRegistries() {
        return List.of(new MiscRegistrySpec("rule_tests", "misc/rule_tests.json",
                Registries.RULE_TEST));
    }

    @Override
    public int[] structureTemplateSize(CompoundTag tag) {
        StructureTemplate probe = new StructureTemplate();
        probe.load(BuiltInRegistries.BLOCK, tag);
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
                return library.getTag(tag).stream().map(CommandFunction::id).toList();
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
                return manager.getTag(tag).stream().map(CommandFunction::id).toList();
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
