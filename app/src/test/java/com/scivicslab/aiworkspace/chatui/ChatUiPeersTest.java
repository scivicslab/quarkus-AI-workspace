package com.scivicslab.aiworkspace.chatui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which jars this portal treats as a chat-ui, so that it gives them a node name and an actor port. */
class ChatUiPeersTest {

    @Test
    void chatUiWithAuditTrailJar_isAChatUi() {
        assertTrue(ChatUiPeers.isChatUi("chat-ui-with-audit-trail.jar"));
        assertTrue(ChatUiPeers.isChatUi("/home/x/works/chat-ui-with-audit-trail.jar"));
    }

    @Test
    void quarkusChatUiJar_isAChatUi() {
        // A second chat-ui program runs beside chat-ui-with-audit-trail; it takes the same -Dchat-ui.* options.
        assertTrue(ChatUiPeers.isChatUi("quarkus-chat-ui.jar"));
        assertTrue(ChatUiPeers.isChatUi("/home/x/works/quarkus-chat-ui.jar"));
    }

    @Test
    void pluginJarsAndOtherJars_areNotAChatUi() {
        assertFalse(ChatUiPeers.isChatUi("quarkus-chat-ui-plugin-shell.jar"));
        assertFalse(ChatUiPeers.isChatUi("chat-ui-with-audit-trail-plugin-harness.jar"));
        assertFalse(ChatUiPeers.isChatUi("html-saurus.jar"));
        assertFalse(ChatUiPeers.isChatUi(null));
        assertFalse(ChatUiPeers.isChatUi(" "));
    }
}
