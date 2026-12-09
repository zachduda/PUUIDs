package com.zachduda.puuids;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BatchTest {

    private static Quartet<String, String, String, Object, Integer> write(String path, Object value, int id) {
        return new Quartet<>("u", "PL", path, value, id);
    }

    private static List<Integer> order(Timer.Batch batch) {
        return new ArrayList<>(batch.sets.keySet());
    }

    @Test
    void laterValueReplacesEarlierAtSamePath() {
        final Timer.Batch batch = new Timer.Batch();
        batch.addSet(write("a", 1, 1));
        batch.addSet(write("a", 2, 2));

        assertEquals(List.of(2), order(batch));
        final int[] ids = batch.sets.get(2).ids.clone();
        Arrays.sort(ids);
        assertArrayEquals(new int[]{1, 2}, ids);
    }

    @Test
    void listEditsBuildOnEarlierWrites() {
        final Timer.Batch batch = new Timer.Batch();
        batch.addSet(write("list", List.of("a"), 1));
        batch.addSet(write("list", new Timer.ListEdit(true, "b", false), 2));
        batch.addSet(write("list", new Timer.ListEdit(true, "c", false), 3));

        assertEquals(List.of(1, 2, 3), order(batch));
    }

    @Test
    void valueAfterListEditsReplacesThem() {
        final Timer.Batch batch = new Timer.Batch();
        batch.addSet(write("list", new Timer.ListEdit(true, "b", false), 1));
        batch.addSet(write("list", List.of("z"), 2));

        assertEquals(List.of(2), order(batch));
        assertEquals(2, batch.sets.get(2).ids.length);
    }

    @Test
    void repeatedRemovalsCollapse() {
        final Timer.Batch batch = new Timer.Batch();
        batch.addSet(write("a", null, 1));
        batch.addSet(write("a", null, 2));

        assertEquals(1, batch.sets.size());
        assertEquals(2, batch.sets.values().iterator().next().ids.length);
    }

    @Test
    void clearIsNotConfusedWithARealPath() {
        final Timer.Batch batch = new Timer.Batch();
        batch.addSet(write("null", 1, 1));
        batch.addSet(write(null, null, 2));
        batch.addSet(write("null", 3, 3));

        // The later value replaces the earlier one at "null"; the clear of everything else stays.
        assertEquals(List.of(2, 3), order(batch));
    }

    @Test
    void removalKeepsEarlierValue() {
        final Timer.Batch batch = new Timer.Batch();
        batch.addSet(write("a.b", 1, 1));
        batch.addSet(write("a.b", null, 2));

        assertEquals(List.of(1, 2), order(batch));
    }
}
