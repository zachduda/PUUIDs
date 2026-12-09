package com.zachduda.puuids.storage;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ValuesTest {

    @Test
    void validPaths() {
        assertTrue(Values.validPath("a"));
        assertTrue(Values.validPath("a.b.c"));
        assertFalse(Values.validPath(null));
        assertFalse(Values.validPath(""));
        assertFalse(Values.validPath(".a"));
        assertFalse(Values.validPath("a."));
        assertFalse(Values.validPath("a..b"));
    }

    @Test
    void rejectsNullMapKey() {
        final Map<String, Object> map = new HashMap<>();
        map.put(null, 1);
        assertThrows(IllegalArgumentException.class, () -> Values.normalize(map));
    }

    @Test
    void rejectsEmptyOrBrokenMapKeys() {
        assertThrows(IllegalArgumentException.class, () -> Values.normalize(Map.of("", 1)));
        assertThrows(IllegalArgumentException.class, () -> Values.normalize(Map.of("a..b", 1)));
        assertThrows(IllegalArgumentException.class, () -> Values.normalize(Map.of("ok", Map.of(".x", 1))));
    }

    @Test
    void keepsDottedKeys() {
        final Object out = Values.normalize(Map.of("a.b", 1));
        assertEquals(Map.of("a.b", 1), out);
    }

    @Test
    void convertsUuidsAndEnums() {
        final UUID id = UUID.randomUUID();
        assertEquals(id.toString(), Values.normalize(id));
        assertEquals("SECONDS", Values.normalize(java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(Map.of("SECONDS", 1), Values.normalize(Map.of(java.util.concurrent.TimeUnit.SECONDS, 1)));
    }

    @Test
    void copiesSoCallerChangesDontLeak() {
        final List<Object> inner = new ArrayList<>(List.of("x"));
        final Map<String, Object> map = new LinkedHashMap<>();
        map.put("list", inner);

        @SuppressWarnings("unchecked")
        final Map<String, Object> out = (Map<String, Object>) Values.normalize(map);
        inner.add("y");
        map.put("other", 2);

        assertEquals(List.of("x"), out.get("list"));
        assertFalse(out.containsKey("other"));
    }

    @Test
    void serializableValuesAreCopied() {
        final org.bukkit.util.Vector vector = new org.bukkit.util.Vector(1, 2, 3);
        final Object out = Values.normalize(vector);
        assertNotSame(vector, out);
        assertEquals(vector, out);
    }

    @Test
    void arraysBecomeLists() {
        assertEquals(List.of(1, 2, 3), Values.normalize(new int[]{1, 2, 3}));
    }

    @Test
    void rejectsPlainObjects() {
        assertThrows(IllegalArgumentException.class, () -> Values.normalize(new Object()));
    }

    @Test
    void rejectsSelfContainingList() {
        final List<Object> loop = new ArrayList<>();
        loop.add(loop);
        assertThrows(IllegalArgumentException.class, () -> Values.normalize(loop));
    }
}
