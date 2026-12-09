package com.zachduda.puuids.storage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class OpTest {

    @Test
    void withTableMovesPluginOps() {
        final Op set = new Op.Set("old", "PL", "u", "a.b", "v: 1");
        final Op moved = set.withTable("new");
        assertEquals("new", moved.table);
        assertEquals("u", moved.uuid);
        assertEquals("PL", moved.plugin);
        assertEquals(((Op.Set) set).path, ((Op.Set) moved).path);
        assertTrue(moved.sql().contains("`new`"));

        final Op.Remove remove = Op.Remove.exact("old", "PL", "u", "a");
        final Op.Remove movedremove = (Op.Remove) remove.withTable("new");
        assertEquals("new", movedremove.table);
        assertTrue(movedremove.self);
        assertFalse(movedremove.children);

        assertEquals("new", new Op.Clear("old", "PL", "u").withTable("new").table);
    }

    @Test
    void playerOpsStayPut() {
        final Op player = new Op.Player("players", "u", "Steve", null, 1L, 2L);
        assertSame(player, player.withTable("other"));
    }
}
