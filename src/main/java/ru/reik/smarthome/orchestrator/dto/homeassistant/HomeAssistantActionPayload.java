package ru.reik.smarthome.orchestrator.dto.homeassistant;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

public record HomeAssistantActionPayload(
        String entityId,
        String actionCode,
        Map<String, Object> parameters,
        @JsonIgnore int brightnessDirection
) {
    @JsonCreator
    public HomeAssistantActionPayload(@JsonProperty("entityId") String entityId,
                                      @JsonProperty("actionCode") String actionCode,
                                      @JsonProperty("parameters") Map<String, Object> parameters) {
        this(entityId, actionCode, parameters, 0);
    }

    public HomeAssistantActionPayload {
        if (entityId == null || entityId.isBlank()) {
            throw new IllegalArgumentException(
                    "entityId must not be blank"
            );
        }

        if (actionCode == null || actionCode.isBlank()) {
            throw new IllegalArgumentException(
                    "actionCode must not be blank"
            );
        }

        parameters = parameters == null
                ? Map.of()
                : Map.copyOf(parameters);
    }
}
