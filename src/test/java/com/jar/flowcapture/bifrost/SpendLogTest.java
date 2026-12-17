package com.jar.flowcapture.bifrost;

import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class SpendLogTest {

    private static final JSONObject USAGE = new JSONObject()
            .put("input_tokens", 1_000_000).put("cache_read_input_tokens", 1_000_000).put("output_tokens", 100_000);

    @Test
    void eachModelIsPricedAsItself() {
        assertEquals(3.10, SpendLog.costOf("vertex/claude-sonnet-5-5", USAGE), 1e-9);
        assertEquals(0.16, SpendLog.costOf("vertex/claude-haiku-5-5", USAGE), 1e-9);
    }

    @Test
    void todaySurvivesARestartAndYesterdayDoesNot(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("spend.json");
        new SpendLog(file).add("vertex/claude-sonnet-5-5", USAGE);
        assertEquals(3.10, new SpendLog(file).today().dollars(), 1e-9);
        assertEquals(1, new SpendLog(file).today().calls());

        Files.writeString(file, "{\"day\":\"2020-01-01\",\"dollars\":9,\"calls\":4}");
        assertEquals(0, new SpendLog(file).today().dollars());
    }

    @Test
    void aCaseIsChargedOnlyForItsOwnThread() throws Exception {
        SpendLog log = new SpendLog(null);
        Thread draft = new Thread(() -> log.add("vertex/claude-sonnet-5-5", USAGE));
        draft.start();
        draft.join();
        assertEquals(0, log.byThisThread());
        assertEquals(3.10, log.today().dollars(), 1e-9);
    }
}
