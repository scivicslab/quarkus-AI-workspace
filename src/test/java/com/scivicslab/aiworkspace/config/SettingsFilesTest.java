package com.scivicslab.aiworkspace.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.scivicslab.pojoactor.core.ActorRef;
import com.scivicslab.pojoactor.core.ActorSystem;

/**
 * The settings file is read and written only through one actor, so saving one setting (read the file,
 * change one key, write it back) cannot interleave with saving another. Replaces the
 * {@code synchronized (ModelSetting.class)} the two settings used.
 */
class SettingsFilesTest {

    @TempDir
    Path dir;

    private final ActorSystem system = new ActorSystem("settings-files-test");
    private final ActorRef<SettingsFiles> files = system.actorOf("settings-files", new SettingsFiles());

    @AfterEach
    void tearDown() {
        system.terminate();
    }

    @Test
    void thePlainObjectKeepsTheOtherKeysWhenOneIsSet() {
        SettingsFiles plain = new SettingsFiles();
        Path file = dir.resolve("config/s.properties");
        plain.set(file, "a", " one ");
        plain.set(file, "b", "two");
        plain.set(file, "a", null);
        assertThat(plain.get(file, "a")).isEmpty();
        assertThat(plain.get(file, "b")).isEqualTo("two");
        assertThat(plain.get(dir.resolve("none.properties"), "a")).isEmpty();
    }

    @Test
    void thePlainObjectReportsAnUnwritableFileAsUncheckedIo() throws IOException {
        Path blocker = Files.writeString(dir.resolve("file"), "x");
        assertThatThrownBy(() -> new SettingsFiles().set(blocker.resolve("s.properties"), "a", "1"))
                .isInstanceOf(java.io.UncheckedIOException.class);
    }

    @Test
    void manySettingsSavedAtOnceByTellAllSurvive() {
        // tell: fire and forget, from many threads; the file ends with every key.
        Path file = dir.resolve("s.properties");
        int n = 40;
        List<CompletableFuture<Void>> sent = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String key = "k" + i;
            sent.add(CompletableFuture.runAsync(() -> files.tell(f -> f.set(file, key, "v")),
                    r -> Thread.ofVirtual().start(r)));
        }
        sent.forEach(CompletableFuture::join);
        files.ask(f -> "barrier").join(); // messages are handled in order: every save above has run
        for (int i = 0; i < n; i++) {
            String key = "k" + i;
            assertThat(files.ask(f -> f.get(file, key)).join()).as(key).isEqualTo("v");
        }
    }

    @Test
    void manySettingsSavedAtOnceByAskAllSurvive() {
        // ask: the same, each caller waiting for its save.
        Path file = dir.resolve("s2.properties");
        int n = 40;
        List<CompletableFuture<Void>> sent = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String key = "k" + i;
            sent.add(CompletableFuture.runAsync(() -> files.ask(f -> { f.set(file, key, "v"); return null; }).join(),
                    r -> Thread.ofVirtual().start(r)));
        }
        sent.forEach(CompletableFuture::join);
        for (int i = 0; i < n; i++) {
            String key = "k" + i;
            assertThat(new SettingsFiles().get(file, key)).as(key).isEqualTo("v");
        }
    }

    @Test
    void aSettingFailingToSaveThrowsIoExceptionToItsCaller() throws IOException {
        Path blocker = Files.writeString(dir.resolve("file"), "x");
        TranslationModelSetting setting = new TranslationModelSetting(files, blocker.resolve("s.properties"));
        assertThatThrownBy(() -> setting.set("m")).isInstanceOf(IOException.class);
    }
}
