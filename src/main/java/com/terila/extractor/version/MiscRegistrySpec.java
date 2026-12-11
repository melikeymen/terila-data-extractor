package com.terila.extractor.version;

// Written by AI
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceKey;

/**
 * One registry-dump entry whose set differs between Minecraft versions.
 *
 * @param name     extractor name written into the document's {@code _meta}.
 * @param path     output path relative to the extraction root.
 * @param registry the registry key the dump iterates.
 */
public record MiscRegistrySpec(String name, String path,
                               ResourceKey<? extends Registry<?>> registry) {
}
