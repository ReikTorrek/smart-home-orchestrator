package ru.reik.smarthome.orchestrator.dto.llm;

import com.fasterxml.jackson.annotation.JsonProperty;
import ru.reik.smarthome.orchestrator.dto.assistant.PlanType;

import java.util.List;
import java.util.Map;

public record LlmPlan(
        @JsonProperty(required = true) PlanType type,
        String answer,
        @JsonProperty(required = true) List<Action> actions
) {
    public LlmPlan {
        actions = List.copyOf(actions);
    }

    public record Action(
            String entityId,
            String actionCode,
            Map<String, Object> parameters
    ) {
        public Action {
            parameters = parameters == null
                    ? Map.of()
                    : Map.copyOf(parameters);
        }
    }
}
