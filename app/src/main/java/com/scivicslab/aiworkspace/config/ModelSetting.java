package com.scivicslab.aiworkspace.config;

import com.scivicslab.pojoactor.core.ActorRef;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.concurrent.CompletionException;

/**
 * One model chosen on the Settings screen for html-saurus, kept under its own key in
 * {@code ${user.dir}/config/ai-workspace-settings.properties}.
 *
 * <p>Several settings share that file, so saving one reads the file first and keeps the other keys. Read on every
 * call rather than held in a field, so a value saved on the Settings screen is what the next question gets
 * ({@code ServiceDirectory_260905_oo01}). A blank value means "not chosen": the asker keeps its own default.</p>
 */
public abstract class ModelSetting {

    private final ActorRef<SettingsFiles> files;
    private final Path file;
    private final String key;

    /** @param files the actor that owns every read and write of the settings file */
    protected ModelSetting(ActorRef<SettingsFiles> files, Path file, String key) {
        this.files = files;
        this.file = file;
        this.key = key;
    }

    /** @return the settings file in the directory AI-workspace was started in */
    protected static Path defaultFile() {
        return Path.of(System.getProperty("user.dir"), "config", "ai-workspace-settings.properties");
    }

    /** @return the chosen model, or {@code ""} when none is chosen */
    public String get() {
        return files.ask(f -> f.get(file, key)).join();
    }

    /**
     * @param model the model to choose; blank clears the choice
     * @throws IOException when the file cannot be written
     */
    public void set(String model) throws IOException {
        try {
            files.ask(f -> { f.set(file, key, model); return null; }).join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof UncheckedIOException u) throw u.getCause();
            throw e;
        }
    }
}
