package com.terila.extractor.extractors.tags;

import com.terila.extractor.TestSupport;
import com.terila.extractor.bootstrap.VanillaDataLoader;
import com.terila.extractor.core.ExtractorLogger;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The client tag registry list is a capture of a vanilla {@code update_tags} packet, kept in
 * {@code config/versions/<version>/tag_registries.json}. When a release adds or drops a registry the
 * game sends, the capture drifts and the extractor can only warn about it — this test turns that
 * warning into a failure so the list is updated in the same change that targets the version.
 */
class ClientTagRegistriesDriftTest {

    @Test
    void configuredRegistriesMatchWhatTheGameSends() throws IOException {
        TestSupport.bootStrap();
        Optional<ClientTagRegistries.Config> configuration = ClientTagRegistries.load();
        assertTrue(configuration.isPresent(),
                "no client tag registry configuration for this version");

        try (VanillaDataLoader data = VanillaDataLoader.load(null, ExtractorLogger.scoped("test"))) {
            List<String> derived = ClientTagRegistries.derive(data.layers());
            String difference = ClientTagRegistries.difference(
                    configuration.get().registries(), derived);
            assertNull(difference,
                    "client tag registries drifted from the game: " + difference
                            + " — update " + ClientTagRegistries.configPath());
        }
    }
}
