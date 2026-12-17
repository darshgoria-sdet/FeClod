package com.jar.flowcapture.settings;

import com.jar.flowcapture.config.FlowCaptureProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;

class KeysServiceTest {

    @TempDir
    Path home;

    private final FlowCaptureProperties properties = new FlowCaptureProperties();

    private KeysService keys() {
        return new KeysService(properties, home.resolve("studio/secrets.env"));
    }

    @Test
    void savedKeysApplyAtOnceAndAfterARestart() {
        keys().save(" bf-key-1 ", null, "figd_token", null, null);
        assertEquals("bf-key-1", properties.getBifrost().getApiKey());

        FlowCaptureProperties next = new FlowCaptureProperties();
        new KeysService(next, home.resolve("studio/secrets.env")).load();
        assertEquals("bf-key-1", next.getBifrost().getApiKey());
        assertEquals("figd_token", next.getFigma().getToken());
    }

    @Test
    void onlyTheOwnerCanReadTheFile() throws Exception {
        keys().save("bf-key-1", null, null, null, null);
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(home.resolve("studio/secrets.env"))));
    }

    @Test
    void savingOneKeyLeavesTheOtherAndAnythingElseInTheFile() throws Exception {
        Files.createDirectories(home.resolve("studio"));
        Files.writeString(home.resolve("studio/secrets.env"),
                "# mine\nexport FIGMA_TOKEN=\"figd_old\"\nOTHER='a b'\n");
        keys().save("bf-key-1", null, "", null, null);
        assertEquals("figd_old", properties.getFigma().getToken());
        assertTrue(Files.readString(home.resolve("studio/secrets.env")).contains("OTHER='a b'"));
    }

    @Test
    void aSavedKeyWinsOverOneFromTheEnvironment() {
        keys().save("bf-new", null, null, null, null);
        properties.getBifrost().setApiKey("bf-from-environment");
        keys().load();
        assertEquals("bf-new", properties.getBifrost().getApiKey());
    }

    @Test
    void aPasteThatIsNotAKeyIsRefusedAndNothingIsSaved() {
        var thrown = assertThrows(IllegalArgumentException.class,
                () -> keys().save("bf'; rm -rf ~ #", null, null, null, null));
        assertTrue(thrown.getMessage().contains("Bifrost API key"));
        assertFalse(thrown.getMessage().contains("rm"), "the pasted value must not be echoed");
        assertFalse(Files.exists(home.resolve("studio/secrets.env")));
    }

    @Test
    void theKeyItselfIsNeverDescribed() {
        assertFalse(KeysService.describe("figd_secret_abcd").toString().contains("secret"));
        assertEquals("", KeysService.describe("short").get("ending"));
        assertEquals(false, KeysService.describe("").get("set"));
    }

    @Test
    void aTokenRefusedOnlyForItsScopeStillWorks() {
        assertEquals(true, KeysService.figmaRefusal(403, "{\"message\":\"Invalid scope: [\\\"file_content:read\\\"]. "
                + "This endpoint requires the file_read or files:read or current_user:read scope.\"}").ok());
        assertEquals(false, KeysService.figmaRefusal(403, "{\"message\":\"Invalid scope: [\\\"file_comments:read\\\"]. "
                + "This endpoint requires the file_read or files:read or current_user:read scope.\"}").ok());
        assertEquals(false, KeysService.figmaRefusal(401, "{\"err\":\"Invalid token\"}").ok());
        assertNull(KeysService.figmaRefusal(429, "").ok());
    }

    @Test
    void anyUnleashPageGivesItsAddressAndAnythingButHttpsIsRefused() {
        keys().save(null, null, null, "https://unleash.example.com/projects/default?sort=name", "user:abc123");
        assertEquals("https://unleash.example.com", properties.getUnleash().getUrl());
        assertEquals("user:abc123", properties.getUnleash().getToken());
        assertThrows(IllegalArgumentException.class, () -> KeysService.unleashRoot("http://unleash.example.com"));
        assertThrows(IllegalArgumentException.class, () -> KeysService.unleashRoot("unleash.example.com"));
    }

    @Test
    void halfAnUnleashSetupSaysWhichHalfIsMissing() {
        assertNull(keys().checkUnleash().ok());
        properties.getUnleash().setToken("user:abc123");
        assertTrue(keys().checkUnleash().message().contains("URL"));
    }

    @Test
    void theUnleashCheckSaysWhatTheTokenMayChange() {
        var editor = KeysService.unleashAccess("{\"user\":{\"id\":1},\"permissions\":["
                + "{\"permission\":\"UPDATE_FEATURE_ENVIRONMENT_VARIANTS\",\"environment\":\"staging\"}]}");
        assertEquals(true, editor.ok());
        assertTrue(editor.message().contains("staging"));
        assertTrue(KeysService.unleashAccess("{\"user\":{\"id\":1},\"permissions\":[{\"permission\":\"ADMIN\"}]}")
                .message().contains("production"));
        assertTrue(KeysService.unleashAccess("{\"user\":{\"id\":1},\"permissions\":[]}").message().contains("no permission"));
        assertEquals(false, KeysService.unleashAccess("<html>Sign in</html>").ok(), "a login page is not Unleash");
    }
}
