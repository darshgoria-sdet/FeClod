package com.jar.flowcapture.web;

import com.jar.flowcapture.config.FlowCaptureProperties;
import com.jar.flowcapture.settings.OutputPathService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class RepoGateTest {

    @TempDir
    Path dir;

    private final FlowCaptureProperties properties = new FlowCaptureProperties();
    private final RepoGate gate = new RepoGate(new OutputPathService(properties));
    private MockHttpServletResponse response = new MockHttpServletResponse();

    private boolean allowed(String path) throws Exception {
        response = new MockHttpServletResponse();
        return gate.preHandle(new MockHttpServletRequest("GET", path), response, new Object());
    }

    @Test
    void withoutARepoPagesGoToSetup() throws Exception {
        assertFalse(allowed("/plans"));
        assertEquals("/setup", response.getRedirectedUrl());
    }

    @Test
    void withoutARepoActionsAreRefusedWithTheReason() throws Exception {
        assertFalse(allowed("/api/plans"));
        assertEquals(409, response.getStatus());
        assertTrue(response.getContentAsString().contains("Setup page"), response.getContentAsString());
    }

    @Test
    void aFolderThatIsNotTheFeRepoDoesNotCount() throws Exception {
        properties.setTargetRepoPath(dir.toString());
        assertFalse(allowed("/plans"));
        properties.setTargetRepoPath(dir.resolve("gone").toString());
        assertFalse(allowed("/plans"));
    }

    @Test
    void withTheRepoEverythingOpens() throws Exception {
        Files.createDirectories(dir.resolve("src/main/Java/locaters"));
        properties.setTargetRepoPath(dir.toString());
        assertTrue(allowed("/plans"));
        assertTrue(allowed("/api/plans"));
    }
}
