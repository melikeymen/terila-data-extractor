package com.terila.extractor.version;

// Written by AI
/**
 * Selects the {@link MinecraftVersion} implementation for this build.
 *
 * <p>Only the source set matching {@code minecraft_version} is compiled, so this class exists once
 * per build and always returns that version's adapter.
 */
public final class Versions {

    private static final MinecraftVersion CURRENT = V26_4_1.instance();

    private Versions() {
    }

    /** The adapter for the Minecraft version this build targets. */
    public static MinecraftVersion current() {
        return CURRENT;
    }
}
