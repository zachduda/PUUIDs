package com.zachduda.puuids.storage;

import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class FileStoreTest {

    @TempDir
    File root;

    @AfterEach
    void reset() {
        FileStore.clearCache();
        FileStore.unpinAll();
    }

    private File playerFile(String name) {
        return new File(new File(root, "Data"), name + ".yml");
    }

    @Test
    void savesAndReadsBack() throws IOException {
        final File f = playerFile("a");
        final YamlConfiguration config = new YamlConfiguration();
        config.set("Plugins.TEST.value", 5);
        FileStore.save(config, f);

        assertTrue(f.isFile());
        assertFalse(new File(f.getParentFile(), f.getName() + FileStore.TEMP_SUFFIX).exists());
        assertEquals(5, FileStore.read(f).getInt("Plugins.TEST.value"));
    }

    @Test
    void readSeesTheLatestSaveOfACachedFile() throws IOException {
        final File f = playerFile("b");
        final YamlConfiguration first = new YamlConfiguration();
        first.set("v", 1);
        FileStore.save(first, f);
        assertEquals(1, FileStore.read(f).getInt("v"));

        final YamlConfiguration second = new YamlConfiguration();
        second.set("v", 2);
        FileStore.save(second, f);
        assertEquals(2, FileStore.read(f).getInt("v"));
    }

    @Test
    void missingFileReadsEmpty() throws IOException {
        final File f = playerFile("missing");
        assertTrue(FileStore.read(f).getKeys(true).isEmpty());
        assertTrue(FileStore.loadForUpdate(f, Logger.getLogger("test")).getKeys(true).isEmpty());
        assertFalse(FileStore.exists(f));
    }

    @Test
    void corruptFileIsCopiedAsideAndSalvaged() throws IOException {
        final File f = playerFile("corrupt");
        f.getParentFile().mkdirs();
        Files.writeString(f.toPath(), "Username: Steve\nBad: !!java.util.UUID 'x'\n", StandardCharsets.UTF_8);

        final FileConfiguration loaded = FileStore.loadForUpdate(f, Logger.getLogger("test"));

        assertEquals("Steve", loaded.getString("Username"));
        final File[] copies = new File(root, "Corrupt").listFiles();
        assertNotNull(copies);
        assertEquals(1, copies.length);
    }

    @Test
    void deleteRemovesFileAndCache() throws IOException {
        final File f = playerFile("gone");
        final YamlConfiguration config = new YamlConfiguration();
        config.set("v", 1);
        FileStore.save(config, f);
        FileStore.read(f);

        assertTrue(FileStore.delete(f));
        assertFalse(f.exists());
        assertFalse(FileStore.read(f).contains("v"));
    }

    @Test
    void sameFileSharesALock() {
        final File f = playerFile("lock");
        assertSame(FileStore.lockFor(f), FileStore.lockFor(new File(f.getPath())));
    }

    @Test
    void differentFilesUsuallyDontShareALock() {
        int shared = 0;
        final Object first = FileStore.lockFor(playerFile("p0"));
        for (int i = 1; i <= 64; i++) {
            if (FileStore.lockFor(playerFile("p" + i)) == first) {
                shared++;
            }
        }
        assertTrue(shared < 16, "too many files share one lock: " + shared);
    }
}
