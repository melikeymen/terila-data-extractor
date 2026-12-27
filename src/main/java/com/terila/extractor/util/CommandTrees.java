package com.terila.extractor.util;

// Written by AI
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandBox;
import net.minecraft.commands.Commands;
import net.minecraft.commands.ParseContext;

import java.lang.reflect.Field;

/**
 * Access to the Brigadier command tree of a {@link Commands} instance.
 *
 * <p>26.4.1 removed {@code Commands#getDispatcher()}: the tree now lives inside the parse and
 * suggestion boxes as a context-typed dispatcher. The field is protected, so it is reached
 * reflectively — that keeps the standalone (non-Fabric) path working, where mixins never apply.
 */
public final class CommandTrees {

    private static final Field DISPATCHER;

    static {
        try {
            DISPATCHER = CommandBox.class.getDeclaredField("dispatcher");
            DISPATCHER.setAccessible(true);
        } catch (NoSuchFieldException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private CommandTrees() {
    }

    /**
     * The suggestion tree's dispatcher, typed by its parse context.
     *
     * <p>The suggestion box carries the full command tree; its nodes are typed
     * {@code CommandNode<SuggestionContext>} instead of the source-stack type the tree was built
     * with, which does not change the node structure the extractor walks.
     */
    @SuppressWarnings("unchecked")
    public static CommandDispatcher<? extends ParseContext> dispatcher(Commands commands) {
        try {
            return (CommandDispatcher<? extends ParseContext>) DISPATCHER.get(commands.suggestionBox());
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("cannot read the command dispatcher", failure);
        }
    }
}
