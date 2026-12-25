package ru.reik.smarthome.orchestrator.service.automation;

import ru.reik.smarthome.orchestrator.dto.assistant.PlanType;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.llm.LlmEntityContext;
import ru.reik.smarthome.orchestrator.dto.llm.LlmPlan;
import ru.reik.smarthome.orchestrator.service.llm.LlmPlanMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

public record AutomationRule(String at, State when, List<State> conditions, List<LlmPlan.Action> actions) {
    public record State(String entityId, String state) {
        public State {
            if (entityId == null || state == null || !state.matches("[\\p{L}\\p{N}_.+-]{1,64}")
                    || List.of("unknown", "unavailable", "missing").contains(state)) {
                throw new IllegalArgumentException("Invalid state");
            }
        }

        public boolean matches(List<LlmEntityContext> entities) {
            return entities.stream().anyMatch(e -> e.entityId().equals(entityId) && state.equals(e.state()));
        }

        @Override
        public String toString() {
            return entityId + " = " + state;
        }
    }

    public AutomationRule {
        if ((at == null) == (when == null) || at != null && !at.matches("([01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw new IllegalArgumentException("Expected a daily time or one state transition");
        }
        conditions = List.copyOf(conditions);
        actions = List.copyOf(actions);
        if (actions.isEmpty() || conditions.size() > 5
                || conditions.stream().map(State::entityId).distinct().count() != conditions.size()
                || when != null && (actions.stream().anyMatch(a -> when.entityId().equals(a.entityId()))
                || conditions.stream().anyMatch(c -> when.entityId().equals(c.entityId())))) {
            throw new IllegalArgumentException("Invalid actions or conflicting conditions");
        }
    }

    List<HomeAssistantActionPayload> validate(List<LlmEntityContext> entities, LlmPlanMapper mapper) {
        Stream.concat(Stream.ofNullable(when), conditions.stream()).forEach(check -> {
            if (entities.stream().noneMatch(e -> e.entityId().equals(check.entityId())
                    && ("sensor".equals(e.domain()) || !"scene".equals(e.domain())
                    && List.of("on", "off").contains(check.state())))) {
                throw new IllegalArgumentException("Unsupported trigger or condition");
            }
        });
        return mapper.map(new LlmPlan(PlanType.ACTION, "", actions), entities).actions();
    }

    Map<String, String> trigger() {
        return at != null ? Map.of("platform", "time", "at", at + ":00")
                : Map.of("platform", "state", "entity_id", when.entityId(), "to", when.state());
    }

    String describe(String zone) {
        String trigger = at != null ? "ежедневно в " + at + " (" + zone + ")" : "при переходе " + when;
        String checks = conditions.isEmpty() ? "нет" : String.join(" и ", conditions.stream().map(State::toString).toList());
        String steps = String.join("\n", actions.stream().map(a -> a.entityId() + " → " + a.actionCode()
                + (a.parameters().isEmpty() ? "" : " " + a.parameters())).toList());
        return "Запуск — " + trigger + "\nУсловия — " + checks + "\nДействия\n" + steps;
    }
}
