package ru.reik.smarthome.orchestrator.dto.llm;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

public record LlmUserContext(
        LlmEnvironmentContext environment,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String roomHint,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        List<LlmConversationTurn> history,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        Map<String, String> preferences,
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        List<LlmEntityContext> entities,
        String command
) {
}
