package com.scivicslab.aiworkspace.config;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The revision model shares the settings file with the translation model (RevisionPanel_261120_oo01). */
class RevisionModelSettingTest {

    @TempDir
    Path dir;

    private final ActorSystem system = new ActorSystem("settings-test");
    private final ActorRef<SettingsFiles> files = system.actorOf("settings-files", new SettingsFiles());

    @AfterEach
    void tearDown() {
        system.terminate();
    }

    @Test
    void savingOneModelKeepsTheOther() throws Exception {
        Path file = dir.resolve("config/s.properties");
        new TranslationModelSetting(files, file).set("google/gemma-4-26B-A4B-it");
        new RevisionModelSetting(files, file).set("GLM-5.3-Flash-Uncensored");
        assertEquals("google/gemma-4-26B-A4B-it", new TranslationModelSetting(files, file).get());
        assertEquals("GLM-5.3-Flash-Uncensored", new RevisionModelSetting(files, file).get());
        new TranslationModelSetting(files, file).set("");
        assertEquals("GLM-5.3-Flash-Uncensored", new RevisionModelSetting(files, file).get());
    }

    @Test
    void unsetIsBlank() {
        assertEquals("", new RevisionModelSetting(files, dir.resolve("none.properties")).get());
    }
}
