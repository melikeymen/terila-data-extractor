package com.terila.extractor.util;

// Written by AI
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

/**
 * Builds the vanilla command tree without a running server.
 *
 * <p>26.4 moved the dispatcher behind {@code Commands}' parse/suggestion boxes, so the loaded
 * {@link Commands} object no longer exposes it. The registration entry points stayed public, so the
 * same tree the server builds is reproducible here: {@link Commands#registerVanillaCommands} over a
 * fresh dispatcher with the validation context — the same path {@link Commands#validate()} uses.
 */
public final class CommandTrees {

    private CommandTrees() {
    }

    /** A dispatcher holding every vanilla command, in {@code DEDICATED} selection order. */
    public static CommandDispatcher<CommandSourceStack> vanillaDispatcher() {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        Commands.registerVanillaCommands(dispatcher, Commands.CommandSelection.DEDICATED,
                Commands.createValidationContext());
        return dispatcher;
    }
}
