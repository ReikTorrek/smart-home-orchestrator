package ru.reik.smarthome.orchestrator.dto.homeassistant;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.OffsetDateTime;

@JsonIgnoreProperties(ignoreUnknown = true)
public record HomeAssistantState(
        @JsonProperty("entity_id")
        String entityId,
        String state,

        @JsonProperty("attributes")
        HomeAssistantStateAttributes attributes,

        @JsonProperty("last_changed")
        OffsetDateTime lastChanged,

        @JsonProperty("last_updated")
        OffsetDateTime lastUpdated
) {
    public String actionUnavailableReason() {
        if ("unavailable".equals(state)) {
            return "Устройство недоступно.";
        }
        // Home Assistant reports an unactivated scene as unknown.
        if (state == null || state.isBlank() || ("unknown".equals(state) && !entityId.startsWith("scene."))) {
            return "Состояние устройства неизвестно.";
        }
        return null;
    }
}
