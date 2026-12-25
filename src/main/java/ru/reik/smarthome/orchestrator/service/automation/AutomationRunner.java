package ru.reik.smarthome.orchestrator.service.automation;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantContextProperties;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.service.assistant.AssistantActionExecutor;
import ru.reik.smarthome.orchestrator.service.llm.LlmContextService;
import ru.reik.smarthome.orchestrator.service.llm.LlmExecutionResultMapper;
import ru.reik.smarthome.orchestrator.service.llm.LlmPlanMapper;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.List;

@Service
@Profile("postgres")
public record AutomationRunner(AutomationStore store, LlmContextService context, LlmPlanMapper mapper,
                               AssistantActionExecutor executor, LlmExecutionResultMapper results,
                               AssistantContextProperties settings) {
    void run(AutomationStore.Entry entry, JsonNode trigger) {
        var rule = entry.rule();
        Instant fired;
        String key;
        if (rule.at() != null) {
            if (!"time".equals(trigger.path("platform").asString(""))) {
                return;
            }
            fired = OffsetDateTime.parse(trigger.path("now").asString()).toInstant();
            var local = fired.atZone(ZoneId.of(settings.timeZone()));
            if (!rule.at().equals(local.format(DateTimeFormatter.ofPattern("HH:mm")))) {
                return;
            }
            key = "day/" + local.toLocalDate();
        } else {
            var from = trigger.path("from_state");
            var to = trigger.path("to_state");
            String old = from.path("state").asString("");
            if (!"state".equals(trigger.path("platform").asString(""))
                    || !rule.when().entityId().equals(from.path("entity_id").asString(""))
                    || !rule.when().entityId().equals(to.path("entity_id").asString(""))
                    || !rule.when().state().equals(to.path("state").asString(""))
                    || old.isBlank() || "unavailable".equals(old) || "unknown".equals(old)
                    || rule.when().state().equals(old)) {
                return;
            }
            fired = OffsetDateTime.parse(to.path("last_changed").asString()).toInstant();
            key = "change/" + fired;
        }

        long id = entry.id();
        if (!store.claim(id, key)) {
            return;
        }
        Instant deadline = fired.plusSeconds(60);
        if (!deadline.isAfter(Instant.now()) || fired.isAfter(Instant.now().plusSeconds(5))) {
            store.finish(id, key, "STALE", null);
            return;
        }

        var snapshot = context.freshSnapshot(Map.of());
        if (rule.when() != null) {
            var source = snapshot.states().get(rule.when().entityId());
            if (source == null || source.lastChanged() == null || !source.lastChanged().toInstant().equals(fired)
                    || !rule.when().state().equals(source.state())) {
                store.finish(id, key, "STALE", null);
                return;
            }
        }
        if (!rule.conditions().stream().allMatch(c -> c.matches(snapshot.entities()))) {
            store.finish(id, key, "SKIPPED", null);
            return;
        }
        List<HomeAssistantActionPayload> actions;
        try {
            actions = rule.validate(snapshot.entities(), mapper);
        } catch (IllegalArgumentException ex) {
            store.finish(id, key, "REJECTED", null);
            return;
        }
        var outcome = results.map(executor.executeAll(actions, deadline));
        store.finish(id, key, outcome.status().name(), outcome);
    }
}
