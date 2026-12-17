package com.jar.flowcapture.unleash;

import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FlagKeeperTest {

    @TempDir
    Path dir;

    private final FakeUnleash unleash = new FakeUnleash();
    private FlagKeeper keeper;
    private String before;

    @BeforeEach
    void setUp() {
        keeper = new FlagKeeper(unleash, dir.resolve("restore.json"));
        before = unleash.environment.toString();
    }

    private static FlagSetting on(String variant, String payload) {
        return new FlagSetting("locker-cta", true, variant, payload);
    }

    private void assertAsBefore() {
        JSONObject now = new JSONObject(unleash.environment.toString());
        assertEquals("", unleash.rule().optString("title", ""), "the mark is gone");
        now.getJSONArray("strategies").getJSONObject(0).put("title", JSONObject.NULL);
        assertTrue(now.similar(new JSONObject(before)), now.toString(2));
        assertFalse(Files.exists(dir.resolve("restore.json")));
    }

    @Test
    void everybodyGetsTheChosenVariantWithTheGivenJsonAndThenItGoesBack() {
        assertTrue(keeper.apply(List.of(on("TEST", "{\"amount\":500}"))));

        assertTrue(unleash.environment.getBoolean("enabled"));
        var variants = unleash.rule().getJSONArray("variants");
        assertEquals(0, variants.getJSONObject(0).getInt("weight"));
        assertEquals(1000, variants.getJSONObject(1).getInt("weight"));
        assertEquals("{\"amount\":500}", variants.getJSONObject(1).getJSONObject("payload").getString("value"));
        assertEquals("100", unleash.rule().getJSONObject("parameters").getString("rollout"));
        assertTrue(unleash.writes.stream().allMatch(w -> w.contains("/environments/development/")), unleash.writes.toString());

        assertEquals(List.of(), keeper.restoreAll(false));
        assertAsBefore();
    }

    @Test
    void theSameFlagsAgainChangeNothingAndOneCasesJsonDoesNotReachTheNext() {
        keeper.apply(List.of(on("TEST", "{\"amount\":500}")));
        int writes = unleash.writes.size();
        assertFalse(keeper.apply(List.of(on("TEST", "{\"amount\":500}"))));
        assertEquals(writes, unleash.writes.size());

        keeper.apply(List.of(on("TEST", null)));
        assertEquals("{\"amount\":200}", unleash.rule().getJSONArray("variants").getJSONObject(1)
                .getJSONObject("payload").getString("value"));
        assertTrue(keeper.apply(List.of()), "a case without flags gets the original back");
        assertAsBefore();
    }

    @Test
    void aCrashDoesNotLoseTheOriginal() {
        keeper.apply(List.of(on("TEST", null)));

        FlagKeeper restarted = new FlagKeeper(unleash, dir.resolve("restore.json"));
        restarted.load();
        assertEquals(List.of("locker-cta"), restarted.heldNames());
        assertEquals(List.of(), restarted.restoreAll(false));
        assertAsBefore();
    }

    @Test
    void aChangeThatStopsHalfwayIsStillPutBack() {
        unleash.refuseToggle = true;
        assertThrows(IllegalStateException.class, () -> keeper.apply(List.of(on("TEST", null))));
        assertEquals(List.of(), keeper.restoreAll(false));
        assertAsBefore();
    }

    @Test
    void somebodyElsesChangeIsNotOverwrittenUnlessAskedFor() {
        keeper.apply(List.of(on("TEST", null)));
        unleash.environment.put("enabled", false);

        List<String> problems = keeper.restoreAll(false);
        assertTrue(problems.get(0).contains("changed by somebody else"), problems.toString());
        assertEquals(List.of("locker-cta"), keeper.heldNames(), "the way back is kept");

        assertEquals(List.of(), keeper.restoreAll(true));
        assertAsBefore();
    }

    @Test
    void aFlagInSomebodyElsesRunIsRefused() {
        keeper.apply(List.of(on("TEST", null)));
        FlagKeeper colleague = new FlagKeeper(unleash, dir.resolve("theirs.json"));
        var thrown = assertThrows(IllegalStateException.class, () -> colleague.apply(List.of(on("CONTROL", null))));
        assertTrue(thrown.getMessage().contains("somebody else's test run"), thrown.getMessage());
        assertEquals(List.of(), colleague.heldNames());
    }

    @Test
    void nothingIsWrittenForAnUnknownVariantBadJsonOrAFlagForSomeUsersOnly() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> keeper.apply(List.of(on("NEW", null))))
                .getMessage().contains("CONTROL, TEST"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> keeper.apply(List.of(on("TEST", "{amount:1}"))))
                .getMessage().contains("not valid JSON"));
        unleash.rule().getJSONArray("constraints").put(new JSONObject().put("contextName", "userId"));
        assertThrows(IllegalStateException.class, () -> keeper.apply(List.of(on("TEST", null))));
        assertEquals(List.of(), unleash.writes);
    }

    @Test
    void productionIsRefusedByNameAndByType() {
        unleash.useEnvironment("production");
        assertThrows(IllegalStateException.class, () -> keeper.apply(List.of(on("TEST", null))));
        unleash.useEnvironment("development");
        unleash.environment.put("type", "production");
        assertThrows(IllegalStateException.class, () -> keeper.apply(List.of(on("TEST", null))));
        assertEquals(List.of(), unleash.writes);
    }

    @Test
    void aFlagIsFoundByItsExactNameOnly() {
        assertThrows(IllegalArgumentException.class, () -> unleash.flag("locker"));
        assertThrows(IllegalArgumentException.class, () -> new FlagSetting("Buy Gold revamp", true, null, null));
    }
}
