package com.zachduda.puuids.storage;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CopiesTest {

    @Test
    void copiesListsDeeply() {
        final List<Object> inner = new ArrayList<>(List.of(1));
        final List<Object> outer = new ArrayList<>(List.of(inner));

        @SuppressWarnings("unchecked")
        final List<Object> copy = (List<Object>) Copies.copy(outer);
        ((List<Object>) copy.get(0)).add(2);

        assertEquals(List.of(1), inner);
    }

    @Test
    void copiesSectionsAtTheSamePath() {
        final YamlConfiguration config = new YamlConfiguration();
        config.set("a.b.c", 1);
        final ConfigurationSection original = config.getConfigurationSection("a.b");

        final ConfigurationSection copy = (ConfigurationSection) Copies.copy(original);
        copy.set("c", 2);

        assertEquals("a.b", copy.getCurrentPath());
        assertEquals(1, config.getInt("a.b.c"));
    }

    @Test
    void mapsAreCopied() {
        final Map<String, Object> copy = (Map<String, Object>) Copies.copy(Map.of("k", "v"));
        assertEquals(Map.of("k", "v"), copy);
    }
}
