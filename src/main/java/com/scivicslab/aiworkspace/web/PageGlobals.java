package com.scivicslab.aiworkspace.web;

import com.scivicslab.aiworkspace.config.ToolRegistryLoader;
import io.quarkus.qute.TemplateGlobal;
import org.eclipse.microprofile.config.ConfigProvider;

import java.util.Optional;

/**
 * What every page reads without each screen handing it over: the page title and whether the Pod's catalog is in use
 * (PupsIntegratedEnvironment_261224_oo01).
 */
public final class PageGlobals {

    /** The startup property naming the page title. */
    public static final String TITLE_PROPERTY = "ai-workspace.title";
    /** The title when {@value #TITLE_PROPERTY} is not set. */
    public static final String DEFAULT_TITLE = "AI Workspace";

    private PageGlobals() {}

    /** @return the title shown in the browser tab and the header */
    @TemplateGlobal
    static String pageTitle() {
        return titleOf(ConfigProvider.getConfig().getOptionalValue(TITLE_PROPERTY, String.class));
    }

    /** @return whether the page is the Pod's: one table of the catalog's tools, nothing to build, download or add */
    @TemplateGlobal
    static boolean podCatalog() {
        return ToolRegistryLoader.podCatalog();
    }

    /**
     * @param property the value of {@value #TITLE_PROPERTY}, if set
     * @return the property's value, or {@value #DEFAULT_TITLE} when it is unset or blank
     */
    static String titleOf(Optional<String> property) {
        return property.map(String::strip).filter(v -> !v.isEmpty()).orElse(DEFAULT_TITLE);
    }
}
