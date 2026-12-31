package com.scivicslab.aiworkspace.config;

import com.scivicslab.aiworkspace.actor.AiWorkspaceActorSystem;
import com.scivicslab.pojoactor.core.ActorRef;

import jakarta.inject.Singleton;
import jakarta.inject.Inject;

import java.nio.file.Path;

/**
 * The model html-saurus translates with, and the one that does the helpers' work of every quarkus-chat-ui project whose
 * Helper model is Auto; chosen on the Settings screen.
 *
 * <p>Kept in its own file, {@code ${user.dir}/config/ai-workspace-settings.properties}, not in
 * {@code config/application.yaml}: that one is read by every Quarkus tool launched from this
 * directory, and a setting only those two ask for does not belong in what they all load.</p>
 */
@Singleton
public class TranslationModelSetting extends ModelSetting {

    static final String KEY = "translation.model";

    @Inject
    public TranslationModelSetting(AiWorkspaceActorSystem actors) {
        this(actors.settingsFiles(), defaultFile());
    }

    TranslationModelSetting(ActorRef<SettingsFiles> files, Path file) {
        super(files, file, KEY);
    }
}
