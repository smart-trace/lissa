/* Licensed under MIT 2025-2026. */
package edu.kit.kastel.sdq.lissa.ratlr.cache.classifier;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import com.fasterxml.jackson.core.JsonProcessingException;

import edu.kit.kastel.sdq.lissa.ratlr.cache.CacheKey;
import edu.kit.kastel.sdq.lissa.ratlr.utils.KeyGenerator;

class ClassifierCacheKeyTest {
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t"})
    void unspecifiedEffortPreservesLegacyKeys(String effort) {
        var key = keyWithEffort(effort);
        var defaultKey = keyWithEffort(null);
        assertEquals("""
                {
                  "model" : "model",
                  "seed" : 42,
                  "temperature" : 0.0,
                  "mode" : "CHAT",
                  "content" : "prompt"
                }""", key.toJsonKey());
        assertEquals(KeyGenerator.generateKey("prompt"), key.localKey());
        assertEquals(defaultKey, key);
        assertEquals(defaultKey.hashCode(), key.hashCode());
    }

    @Test
    void explicitEffortsDistinguishRemoteKeysButKeepContentOnlyLocalKeys() throws JsonProcessingException {
        var low = keyWithEffort("low");
        var high = keyWithEffort("high");
        assertEquals(
                "low",
                CacheKey.MAPPER
                        .readTree(low.toJsonKey())
                        .path("reasoningEffort")
                        .asText());
        assertEquals(
                "high",
                CacheKey.MAPPER
                        .readTree(high.toJsonKey())
                        .path("reasoningEffort")
                        .asText());
        assertNotEquals(low, high);
        assertEquals(low, keyWithEffort("low"));
        assertEquals(low.localKey(), high.localKey());
    }

    private static ClassifierCacheKey keyWithEffort(String effort) {
        return new ClassifierCacheParameter("model", 42, 0.0, effort).createCacheKey("prompt");
    }
}
