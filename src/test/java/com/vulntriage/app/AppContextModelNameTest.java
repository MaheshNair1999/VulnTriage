package com.vulntriage.app;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Triage screen stays alive between visits and binds its model label to
 * {@link AppContext#triageModelNameProperty()}: every model switch must update it.
 * (AppConfig stores settings in the project DB, which is in-memory in tests.)
 */
class AppContextModelNameTest {

    static {
        System.setProperty("vulntriage.db.url", "jdbc:sqlite::memory:");
    }

    @Test
    void modelNameProperty_followsEverySwitch() {
        AppContext ctx = AppContext.getInstance();
        assertEquals(ctx.triageStrategy().getModelName(), ctx.triageModelNameProperty().get(),
            "starts with the active model");

        List<String> seen = new ArrayList<>();
        ctx.triageModelNameProperty().addListener((obs, o, n) -> seen.add(n));

        String original = ctx.triageStrategy().getModelName();
        try {
            ctx.enableOllama("http://localhost:11434", "qwen3:4b-test");
            assertEquals("qwen3:4b-test", ctx.triageModelNameProperty().get());
            assertEquals("qwen3:4b-test", ctx.triageStrategy().getModelName());

            ctx.enableMock();
            assertEquals("mock", ctx.triageModelNameProperty().get());
            assertEquals(List.of("qwen3:4b-test", "mock"), seen);
        } finally {
            ctx.enableMock();
            assertNotNull(original);
        }
    }
}
