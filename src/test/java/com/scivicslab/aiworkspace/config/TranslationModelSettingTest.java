package com.scivicslab.aiworkspace.config;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TranslationModelSettingTest {

    @TempDir
    Path dir;

    private final ActorSystem system = new ActorSystem("settings-test");
    private final ActorRef<SettingsFiles> files = system.actorOf("settings-files", new SettingsFiles());

    @AfterEach
    void tearDown() {
        system.terminate();
    }

    @Test
    void unsetIsBlank() {
        assertEquals("", new TranslationModelSetting(files, dir.resolve("config/s.properties")).get());
    }

    @Test
    void savedValueIsReadBackByAnotherInstance() throws Exception {
        Path file = dir.resolve("config/s.properties");
        new TranslationModelSetting(files, file).set("google/gemma-4-26B-A4B-it");
        assertEquals("google/gemma-4-26B-A4B-it", new TranslationModelSetting(files, file).get());
    }

    @Test
    void blankClearsTheChoice() throws Exception {
        TranslationModelSetting s = new TranslationModelSetting(files, dir.resolve("s.properties"));
        s.set("GLM-5.3-Flash-EXL3");
        s.set("  ");
        assertEquals("", s.get());
    }
}
