package ru.reik.smarthome.orchestrator.service.llm.context;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantClientType;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;
import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionResult;
import ru.reik.smarthome.orchestrator.dto.homeassistant.DeviceSnapshot;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationKey;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationTurn;
import ru.reik.smarthome.orchestrator.dto.llm.LlmExecutionResult;
import ru.reik.smarthome.orchestrator.service.llm.context.UserFactStore.Kind;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "RIN_TEST_DB_URL", matches = "jdbc:postgresql://(localhost|127\\.0\\.0\\.1):[0-9]+/rin_test")
class PostgresMemoryTest {
    @TestConfiguration
    @EnableAutoConfiguration
    @ComponentScan(basePackageClasses = LlmConversationStore.class)
    static class TestConfig {}

    private final ApplicationContextRunner app = new ApplicationContextRunner()
            .withUserConfiguration(TestConfig.class)
            .withPropertyValues("spring.profiles.active=postgres",
                    "spring.datasource.url=" + System.getenv("RIN_TEST_DB_URL"),
                    "spring.datasource.username=rin_test",
                    "spring.datasource.password=" + System.getenv("RIN_TEST_DB_PASSWORD"),
                    "spring.flyway.default-schema=rin_memory");

    @Test
    void restoresRecentTurnsAfterRestartAndClearsJustOneConversation() {
        String dialog = UUID.randomUUID().toString();
        var key = new LlmConversationKey(AssistantClientType.TELEGRAM, dialog, "owner");
        var other = new LlmConversationKey(AssistantClientType.TELEGRAM, dialog, "other");
        var shared = new LlmConversationKey(AssistantClientType.TELEGRAM, dialog);
        var turn = new LlmConversationTurn("Свет", AssistantResponse.clarification("Где?"), null);
        var action = new HomeAssistantActionPayload("light.desk", "set_brightness", Map.of("brightness_pct", 60));
        var observed = OffsetDateTime.parse("2026-01-01T10:00:00Z");
        var before = new DeviceSnapshot("on", observed, 20, "rgb", List.of(1, 2, 3), null, null);
        var after = new DeviceSnapshot("on", observed.plusSeconds(1), 60, "rgb", List.of(1, 2, 3), null, null);
        var result = new LlmExecutionResult.ActionResult(action.entityId(), action.actionCode(),
                ActionExecutionResult.Status.VERIFIED, true, null, before, after);
        var executed = new LlmConversationTurn("Сделай ярче", AssistantResponse.withAction("Проверено", action),
                new LlmExecutionResult(LlmExecutionResult.Status.SUCCESS, 1, 0, List.of(result)));
        app.run(ctx -> {
            var history = ctx.getBean(LlmConversationStore.class);
            for (int i = 1; i <= 6; i++) {
                history.append(key, new LlmConversationTurn("вопрос " + i, AssistantResponse.text("ответ"), null));
            }
            history.append(key, turn);
            history.append(key, executed);
            history.append(other, turn);
            history.append(shared, turn);
            assertThat(history.get(shared)).containsExactly(turn);
        });
        app.run(ctx -> {
            var history = ctx.getBean(LlmConversationStore.class);
            assertThat(history.get(shared)).isEmpty();
            assertThat(history.get(key)).hasSize(6).endsWith(turn, executed);
            assertThat(history.get(key).getFirst().userMessage()).isEqualTo("вопрос 3");
            assertThat(history.get(new LlmConversationKey(AssistantClientType.AUDIO, dialog, "owner"))).isEmpty();
            history.clear(key);
            assertThat(history.get(key)).isEmpty();
            assertThat(history.get(other)).containsExactly(turn);
            history.clear(other);
        });
    }

    @Test
    void personalFactsSurviveDialogCleanupAndRestartAndCanBeUpdatedAndDeleted() {
        String owner = UUID.randomUUID().toString();
        app.run(ctx -> {
            var store = ctx.getBean(UserFactStore.class);
            store.put(owner, Kind.ALIAS, "рабочий свет", "light.one");
            store.put(owner, Kind.PREFERENCE, "работа", "40%");
            store.put(owner, Kind.PREFERENCE, "работа", "60%");
            ctx.getBean(LlmConversationStore.class).clear(new LlmConversationKey(AssistantClientType.AUDIO, "dialog", owner));
        });
        app.run(ctx -> {
            var store = ctx.getBean(UserFactStore.class);
            assertThat(store.get("other")).isEqualTo(UserFactStore.Facts.EMPTY);
            assertThat(store.get(owner).aliases()).containsEntry("рабочий свет", "light.one");
            assertThat(store.get(owner).preferences()).containsOnlyKeys("работа").containsEntry("работа", "60%");
            assertThat(store.delete("other", Kind.ALIAS, "рабочий свет")).isFalse();
            assertThat(store.delete(owner, Kind.ALIAS, "рабочий свет")).isTrue();
            assertThat(store.delete(owner, Kind.PREFERENCE, "работа")).isTrue();
            assertThat(store.get(owner)).isEqualTo(UserFactStore.Facts.EMPTY);
        });
    }
}
