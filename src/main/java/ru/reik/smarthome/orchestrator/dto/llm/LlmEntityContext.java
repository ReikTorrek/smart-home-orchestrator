package ru.reik.smarthome.orchestrator.dto.llm;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeAction;

import java.util.List;
import java.util.Map;

public record LlmEntityContext(
        String entityId,
        String domain,
        String name,
        String state,
        String room,
        List<String> aliases,
        Map<String, Object> currentValues,
        @JsonIgnoreProperties({"haDomain", "haService", "defaultPayload"})
        List<SmartHomeAction> actions
) {
    public LlmEntityContext {
        currentValues = currentValues == null
                ? Map.of()
                : Map.copyOf(currentValues);

        actions = actions == null
                ? List.of()
                : List.copyOf(actions);
    }

    public LlmEntityContext withActions(List<SmartHomeAction> actions) {
        return new LlmEntityContext(entityId, domain, name, state, room, aliases, currentValues, actions);
    }
}
