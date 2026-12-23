package com.scivicslab.aiworkspace.web;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The page title comes from ai-workspace.title, and is the old title when it is not set. */
@DisplayName("PageGlobals — the page title")
class PageGlobalsTest {

    @Test
    @DisplayName("Without the property, the title is AI Workspace")
    void defaultTitle() {
        assertEquals("AI Workspace", PageGlobals.titleOf(Optional.empty()));
        assertEquals("AI Workspace", PageGlobals.titleOf(Optional.of(" ")));
        assertEquals("AI Workspace", PageGlobals.pageTitle());
    }

    @Test
    @DisplayName("The property sets the title")
    void titleFromProperty() {
        assertEquals("quarkus-AI-workspace", PageGlobals.titleOf(Optional.of("quarkus-AI-workspace")));
    }
}
