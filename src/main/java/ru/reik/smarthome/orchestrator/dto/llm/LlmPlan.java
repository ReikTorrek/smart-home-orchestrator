package ru.reik.smarthome.orchestrator.dto.llm;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

public record LlmPlan(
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
