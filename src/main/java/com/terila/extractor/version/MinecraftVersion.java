package com.terila.extractor.version;

// Written by AI
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.terila.extractor.core.ExtractorContext;
import com.terila.extractor.core.FunctionTagSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;
import java.util.Optional;

/**
 * The Minecraft-version-specific calls the extractors cannot share.
 *
 * <p>Mojang renames and reshapes its APIs every release — 26.4 moved block sounds into the
 * {@code BLOCK_SOUND_SET} registry, replaced {@code ArgumentTypeInfos} with
 * {@code SerializableArgument}, made {@code StructureTemplate.load} a factory and hid the command
 * dispatcher inside {@code Commands}' boxes. The shared extractors call this interface instead;
 * each supported version ships one implementation under {@code src/versions/<id>/}.
 *
 * <p>The build selects the implementation through {@code minecraft_version}: the matching
 * {@code src/versions/<id>/java} directory is added to the main source set, so exactly one
 * {@link Versions} class is ever on the classpath.
 */
public interface MinecraftVersion {

    /** Machine id of the targeted Minecraft version, e.g. {@code "26.4"}. */
    String id();

    /**
     * Identifier of the break sound of {@code state}'s sound group, or {@code null}.
     *
     * @param state   the block state whose sound is wanted.
     * @param context the run's context; 26.4 resolves the sound set through its registries.
     */
    String breakSoundName(BlockState state, ExtractorContext context);

    /**
     * The vanilla command dispatcher.
     *
     * @param commands the loaded {@link Commands}; versions that still expose the dispatcher read
     *                 it from here, versions that hide it rebuild the tree through the registration
     *                 entry point and ignore the argument.
     */
    Optional<CommandDispatcher<CommandSourceStack>> commandDispatcher(Commands commands);

    /**
     * Registry name of a brigadier argument type.
     *
     * @param argumentType the brigadier type held by an argument node.
     * @return the {@code COMMAND_ARGUMENT_TYPE} registry key, or {@code null} for a raw brigadier
     *         type with no registry entry.
     */
    String argumentParserName(ArgumentType<?> argumentType);

    /**
     * Registry-dump entries in the rule-test group.
     *
     * <p>26.3 dumps {@code Registries.RULE_TEST}; 26.4 replaced it with the codec registry
     * {@code RULE_TEST_TYPE} and added {@code RULE_BLOCK_ENTITY_MODIFIER}. Only this slice of the
     * misc registry table diverges, so only it is routed through here.
     */
    List<MiscRegistrySpec> ruleTestRegistries();

    /**
     * The size the game computes when it loads {@code tag} as a structure template.
     *
     * @param tag the raw structure template NBT.
     * @return {@code {x, y, z}} or {@code null} when the template is degenerate or unloadable.
     */
    int[] structureTemplateSize(CompoundTag tag);

    /** Effective function tags of a head-less {@link ServerFunctionLibrary}. */
    FunctionTagSource functionTags(ServerFunctionLibrary library);

    /** Effective function tags of a running server's {@link ServerFunctionManager}. */
    FunctionTagSource functionTags(ServerFunctionManager manager);
}
