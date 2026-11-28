package com.scivicslab.aiworkspace.config;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Reads and writes the keys of the settings properties file.
 *
 * <p>A plain object with no knowledge of threads. One actor owns it, so a save (read the file, change one
 * key, write it back) and a read never overlap, whichever setting asks ({@code ActorBasedState_260907_oo01}).
 * Nothing is held between calls: the file is read on every call, so a value saved on the Settings screen is
 * what the next question gets.</p>
 */
public final class SettingsFiles {

    /** @return the value under {@code key}, trimmed, or {@code ""} when the file or the key is missing */
    public String get(Path file, String key) {
        return load(file).getProperty(key, "").trim();
    }

    /**
     * Stores {@code value} (trimmed; null is blank) under {@code key}, keeping the other keys of the file.
     *
     * @throws UncheckedIOException when the file cannot be written; its cause is the {@link IOException}
     */
    public void set(Path file, String key, String value) {
        Properties props = load(file);
        props.setProperty(key, value == null ? "" : value.trim());
        try {
            Files.createDirectories(file.getParent());
            try (Writer out = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                props.store(out, "Set from the Settings screen");
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Properties load(Path file) {
        Properties props = new Properties();
        if (!Files.exists(file)) return props;
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            props.load(in);
        } catch (IOException e) {
            // an unreadable file is the same as no choice
        }
        return props;
    }
}
