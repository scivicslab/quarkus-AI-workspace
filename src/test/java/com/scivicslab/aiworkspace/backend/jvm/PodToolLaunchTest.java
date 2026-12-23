package com.scivicslab.aiworkspace.backend.jvm;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.scivicslab.aiworkspace.config.AiWorkspaceConfig;

/**
 * A tool of the Pod's catalog is a script of the image, started with its port as the one argument, and its
 * registration with the k8s-pups controller is retried with growing delays (PupsIntegratedEnvironment_261224_oo01).
 */
@DisplayName("Pod tools: launch command and registration retries")
class PodToolLaunchTest {

    @Test
    @DisplayName("A script tool is run directly, with the port as its first argument")
    void scriptTool_isRunWithItsPort() {
        var tool = new AiWorkspaceConfig.ToolDefinition("html-saurus", "/opt/tools/bin/run-html-saurus.sh", 28001,
                true, true, true, List.of("${PORT}"), null, List.of(), null);
        assertEquals(List.of("/opt/tools/bin/run-html-saurus.sh", "28001"),
                new ProcessSupervisor(tool, 28001, Map.of()).buildCommand());
    }

    @Test
    @DisplayName("Retries wait 5 s, then twice as long each time, at most 60 s, and stop after the last attempt")
    void registrationRetryDelays() {
        assertEquals(5_000, ProcessSupervisor.registrationRetryDelayMs(1));
        assertEquals(10_000, ProcessSupervisor.registrationRetryDelayMs(2));
        assertEquals(20_000, ProcessSupervisor.registrationRetryDelayMs(3));
        assertEquals(40_000, ProcessSupervisor.registrationRetryDelayMs(4));
        assertEquals(60_000, ProcessSupervisor.registrationRetryDelayMs(5));
        assertEquals(60_000, ProcessSupervisor.registrationRetryDelayMs(ProcessSupervisor.REGISTRATION_MAX_ATTEMPTS - 1));
        assertEquals(-1, ProcessSupervisor.registrationRetryDelayMs(ProcessSupervisor.REGISTRATION_MAX_ATTEMPTS));
        assertEquals(-1, ProcessSupervisor.registrationRetryDelayMs(0));
    }
}
