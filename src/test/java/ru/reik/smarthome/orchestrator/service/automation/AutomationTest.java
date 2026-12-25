package ru.reik.smarthome.orchestrator.service.automation;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import ru.reik.smarthome.orchestrator.client.llm.LlmClient;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantContextProperties;
import ru.reik.smarthome.orchestrator.config.assistant.MemoryBindings;
import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionReport;
import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionResult;
import ru.reik.smarthome.orchestrator.dto.assistant.PlanType;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;
import ru.reik.smarthome.orchestrator.dto.llm.LlmEntityContext;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeAction;
import ru.reik.smarthome.orchestrator.service.assistant.AssistantActionExecutor;
import ru.reik.smarthome.orchestrator.service.homeassistant.HomeAssistantActionValidator;
import ru.reik.smarthome.orchestrator.service.llm.*;
import ru.reik.smarthome.orchestrator.service.llm.context.UserFactStore;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "RIN_TEST_DB_URL", matches = "jdbc:postgresql://(localhost|127\\.0\\.0\\.1):[0-9]+/rin_test")
class AutomationTest {
    private static final String STATE_RULE = """
            {"when":{"entityId":"switch.door","state":"on"},
             "conditions":[{"entityId":"sensor.mode","state":"night"}],
             "actions":[{"entityId":"light.desk","actionCode":"turn_on","parameters":{}}]}
            """;
    private final String user = UUID.randomUUID().toString();
    private final JsonMapper json = JsonMapper.builder().build();
    private final LlmClient llm = mock(LlmClient.class);
    private final LlmContextService context = mock(LlmContextService.class);
    private final AssistantActionExecutor executor = mock(AssistantActionExecutor.class);
    private final LlmPlanMapper mapper = new LlmPlanMapper(new HomeAssistantActionValidator());
    private final AssistantContextProperties settings = new AssistantContextProperties("UTC", Map.of(), Map.of());
    private AutomationStore store;
    private AutomationCommands commands;

    @BeforeEach
    void setup() {
        var db = new DriverManagerDataSource(System.getenv("RIN_TEST_DB_URL"), "rin_test", System.getenv("RIN_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(db).defaultSchema("rin_memory").load().migrate();
        var jdbc = new JdbcTemplate(db);
        store = new AutomationStore(jdbc, json, new MemoryBindings(user, null, null));
        commands = new AutomationCommands(store, mock(HomeAssistantEvents.class), context,
                new LlmEnvironmentContextService(settings), mapper, llm, new LlmPromptFactory(json),
                new UserFactStore(jdbc), json);
        when(context.freshSnapshot(anyMap())).thenReturn(snapshot("night", OffsetDateTime.now()));
        when(llm.chat(anyList(), eq(0))).thenReturn(STATE_RULE);
        var action = new HomeAssistantActionPayload("light.desk", "turn_on", Map.of());
        when(executor.executeAll(anyList(), any())).thenReturn(new ActionExecutionReport(List.of(
                new ActionExecutionResult(action, ActionExecutionResult.Status.VERIFIED, null, null, null))));
    }

    private LlmContextService.FreshSnapshot snapshot(String mode, OffsetDateTime changed) {
        var turnOn = new SmartHomeAction("turn_on", "Включить", "light", "turn_on", Map.of(), Map.of());
        var entities = List.of(new LlmEntityContext("light.desk", "light", "Стол", "off", null, List.of(), Map.of(), List.of(turnOn)),
                new LlmEntityContext("switch.door", "switch", "Дверь", "on", null, List.of(), Map.of(), List.of(turnOn)),
                new LlmEntityContext("sensor.mode", "sensor", "Режим", mode, null, List.of(), Map.of(), List.of()));
        return new LlmContextService.FreshSnapshot(entities, Map.of("switch.door",
                new HomeAssistantState("switch.door", "on", null, changed, changed)));
    }

    private AutomationRunner runner() {
        return new AutomationRunner(store, context, mapper, executor, new LlmExecutionResultMapper(), settings);
    }

    @Test
    void editingInvalidatesOldConfirmationAndOnlyOwnerCanEnableOnce() {
        assertThat(commands.handle("stranger", "/rule Включай свет").answer()).contains("владельцу");
        verifyNoInteractions(llm);
        var response = commands.handle(user, "/rule Включай свет");
        assertThat(response.type()).isEqualTo(PlanType.DRAFT);
        assertThat(response.actions()).isEmpty();
        assertThat(response.answer()).contains("switch.door = on", "sensor.mode = night", "light.desk → turn_on");
        long old = store.list().getFirst().id();
        commands.handle(user, "/rule edit " + old + " измени устройство");
        long id = store.list().getFirst().id();
        assertThat(id).isNotEqualTo(old);
        assertThat(commands.handle(user, "/rule confirm " + old).answer()).contains("не найден");
        assertThat(commands.handle("stranger", "/rule confirm " + id).answer()).contains("владельцу");
        assertThat(store.claim(id, "not-active")).isFalse();
        assertThat(commands.handle(user, "/rule confirm " + id).answer()).contains("подтверждено");
        assertThat(commands.handle(user, "/rule confirm " + id).answer()).contains("уже подтверждён");
        verifyNoInteractions(executor);
    }

    @Test
    void rejectsImmediatePlansUnknownFieldsBadActionsAndReadOnlyTargets() {
        for (String invalid : List.of("{\"type\":\"ACTION\",\"actions\":[]}",
                STATE_RULE.replace("\"when\":", "\"at\":\"08:30\",\"when\":"),
                STATE_RULE.replace("\"when\":", "\"extra\":true,\"when\":"),
                STATE_RULE.replace("light.desk", "sensor.mode"), STATE_RULE.replace("light.desk", "light.missing"),
                STATE_RULE.replace("light.desk", "switch.door"), STATE_RULE.replace("{}", "{\"entity_id\":\"light.hall\"}"))) {
            when(llm.chat(anyList(), eq(0))).thenReturn(invalid);
            assertThat(commands.handle(user, "/rule включай свет").answer()).contains("Не удалось проверить");
        }
        assertThat(store.list()).isEmpty();
        verifyNoInteractions(executor);
    }

    @Test
    void doesNotActivateACycleBetweenRules() {
        commands.handle(user, "/rule при открытии двери включи свет");
        long id = store.list().getFirst().id();
        commands.handle(user, "/rule confirm " + id);
        when(llm.chat(anyList(), eq(0))).thenReturn(STATE_RULE.replace("switch.door", "temp")
                .replace("light.desk", "switch.door").replace("temp", "light.desk"));
        commands.handle(user, "/rule при включении света включи выключатель");
        long next = store.list().getLast().id();
        assertThat(commands.handle(user, "/rule confirm " + next).answer()).contains("друг друга");
        assertThat(store.claim(next, "test")).isFalse();
    }

    @Test
    void eventRequiresTransitionAndFreshConditionsAndIsNotReplayedAfterRestartOrDisable() {
        commands.handle(user, "/rule включай свет");
        long id = store.list().getFirst().id();
        commands.handle(user, "/rule confirm " + id);
        var entry = store.find(id).orElseThrow();
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        String event = """
                {"platform":"state","from_state":{"entity_id":"switch.door","state":"off"},
                "to_state":{"entity_id":"switch.door","state":"on","last_changed":"%s"}}
                """;
        runner().run(entry, json.readTree(event.formatted(now).replace("off", "unknown")));
        assertThat(store.history(id, "UTC")).isEmpty();
        when(context.freshSnapshot(anyMap())).thenReturn(snapshot("day", now.minusSeconds(1)));
        runner().run(entry, json.readTree(event.formatted(now.minusSeconds(1))));
        assertThat(store.history(id, "UTC").getFirst()).contains("SKIPPED");
        verifyNoInteractions(executor);
        when(context.freshSnapshot(anyMap())).thenReturn(snapshot("night", now));
        runner().run(entry, json.readTree(event.formatted(now.minusSeconds(2))));
        verifyNoInteractions(executor);
        assertThat(store.history(id, "UTC").getFirst()).contains("STALE");
        var actual = json.readTree(event.formatted(now));
        runner().run(entry, actual);
        store = new AutomationStore(store.jdbc(), json, store.owner());
        runner().run(store.find(id).orElseThrow(), actual);
        commands.handle(user, "/rule disable " + id);
        runner().run(entry, json.readTree(event.formatted(now.plusSeconds(1))));
        verify(executor).executeAll(eq(List.of(new HomeAssistantActionPayload("light.desk", "turn_on", Map.of()))), any());
        verify(llm).chat(anyList(), eq(0));
        assertThat(commands.handle(user, "/rule history " + id).answer()).contains("SKIPPED", "SUCCESS", "VERIFIED");
        assertThat(store.history(id, "UTC")).hasSize(3);
    }

    @Test
    void dailyRuleRunsAtMostOncePerLocalDateAndSkipsMissedDays() {
        var now = OffsetDateTime.now(ZoneOffset.UTC);
        String at = now.format(DateTimeFormatter.ofPattern("HH:mm"));
        when(llm.chat(anyList(), eq(0))).thenReturn(STATE_RULE.replace(
                "\"when\":{\"entityId\":\"switch.door\",\"state\":\"on\"}", "\"at\":\"" + at + "\""));
        assertThat(commands.handle(user, "/rule ежедневно").answer()).contains(at, "UTC");
        long id = store.list().getFirst().id();
        commands.handle(user, "/rule confirm " + id);
        var entry = store.find(id).orElseThrow();
        assertThat(entry.rule().trigger()).containsEntry("at", at + ":00");
        for (var date : List.of(now.minusDays(1), now, now)) {
            runner().run(entry, json.valueToTree(Map.of("platform", "time", "now", date.toString())));
        }
        verify(executor).executeAll(anyList(), any());
        assertThat(commands.handle(user, "/rule history " + id).answer()).contains("STALE", "VERIFIED");
    }
}
