package com.tibudget.test.runner;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CollectStateTest {
    @TempDir Path temporary;

    @Test
    void preservesTheExistingStateFormatAndAccountIdentity() throws Exception {
        String saved = """
                {
                  "identity": "synthetic-input-identity",
                  "settings": {"cursor": "synthetic-cursor"},
                  "accounts": [{"id": "account-1", "uuid": "synthetic-account-uuid"}],
                  "transactions": [],
                  "recurringPayments": []
                }
                """;
        Path file = temporary.resolve("state.json");
        Files.writeString(file, saved);

        CollectState state = CollectState.load(file);
        assertEquals("synthetic-input-identity", state.getIdentity());
        assertEquals("synthetic-cursor", state.getSettings().get("cursor"));
        assertEquals("synthetic-account-uuid", state.getAccounts().getFirst().getUuid());

        state.save(file);
        var result = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        var original = JsonParser.parseString(saved).getAsJsonObject();
        assertEquals(original.keySet(), result.keySet());
        assertEquals(original.get("identity"), result.get("identity"));
        assertEquals(original.get("settings"), result.get("settings"));
        assertEquals("synthetic-account-uuid", CollectState.load(file).getAccounts().getFirst().getUuid());
    }
}
