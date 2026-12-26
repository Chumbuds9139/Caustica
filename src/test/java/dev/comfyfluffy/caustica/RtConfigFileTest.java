package dev.comfyfluffy.caustica;

import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Players edit the file by hand. Nothing they do to it may keep the game from starting. */
class RtConfigFileTest {
    @TempDir
    Path folder;

    private CommentedFileConfig load(String text) throws IOException {
        Path file = folder.resolve("caustica.toml");
        Files.writeString(file, text);
        return CausticaConfig.loadFile(file);
    }

    @Test
    void aValueOfAnotherTypeCountsAsNone() throws IOException {
        CommentedFileConfig config = load("enabled = \"yes\"\n[composite]\nspp = \"2\"\nmax-bounces = 3\n");
        assertNull(CausticaConfig.read(config, "enabled", Boolean.class));
        assertNull(CausticaConfig.read(config, "composite.spp", Number.class));
        assertEquals(3, CausticaConfig.read(config, "composite.max-bounces", Number.class).intValue());
        assertNull(CausticaConfig.read(config, "composite.missing", Number.class));
        assertNull(CausticaConfig.read(config, "enabled.deeper", Boolean.class), "a value where a table should be");
        assertFalse(Files.exists(folder.resolve("caustica.toml.broken")));
    }

    @Test
    void aFileThatCannotBeReadIsKept() throws IOException {
        String text = "enabled = true\n[composite\nspp = 4\n";
        load(text).save();
        assertEquals(text, Files.readString(folder.resolve("caustica.toml.broken")));
    }

    @Test
    void aSettingNobodyTouchedTakesUpItsNewDefaultOnce() throws IOException {
        CommentedFileConfig config = load("enabled = true\n[lights]\nris-candidates = 8\n");
        assertEquals(4, CausticaConfig.read(config, "lights.ris-candidates", Number.class).intValue());
        // Someone who wants the old value back gets to keep it.
        config.set("lights.ris-candidates", 8);
        config.save();
        config = CausticaConfig.loadFile(folder.resolve("caustica.toml"));
        assertEquals(8, CausticaConfig.read(config, "lights.ris-candidates", Number.class).intValue());
    }

    @Test
    void aSettingSomeoneChoseStays() throws IOException {
        CommentedFileConfig config = load("[lights]\nris-candidates = 12\n");
        assertEquals(12, CausticaConfig.read(config, "lights.ris-candidates", Number.class).intValue());
        // This file has been through the first change of defaults already.
        config = load("defaults-version = 1\n[lights]\nris-candidates = 8\nrestir-spatial-neighbours = 4\n");
        assertEquals(8, CausticaConfig.read(config, "lights.ris-candidates", Number.class).intValue());
        assertEquals(2, CausticaConfig.read(config, "lights.restir-spatial-neighbours", Number.class).intValue());
        assertTrue(load("").isEmpty(), "a new file is still known to be one");
    }

    @Test
    void savingReplacesTheFile() throws IOException {
        CommentedFileConfig config = load("enabled = true\n");
        config.set("enabled", false);
        config.save();
        assertTrue(Files.readString(folder.resolve("caustica.toml")).contains("enabled = false"));
        try (var files = Files.list(folder)) {
            assertEquals(1, files.count(), "nothing is left lying around");
        }
    }
}
