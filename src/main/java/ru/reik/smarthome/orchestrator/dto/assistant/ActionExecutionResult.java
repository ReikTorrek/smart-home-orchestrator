package ru.reik.smarthome.orchestrator.dto.assistant;

import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.homeassistant.DeviceSnapshot;

public record ActionExecutionResult(
        HomeAssistantActionPayload payload,
        Status status,
        String error,
        DeviceSnapshot before,
        DeviceSnapshot after
) {
    public enum Status {
        VERIFIED, ACCEPTED, UNCONFIRMED, REJECTED, UNKNOWN
    }

    public boolean success() {
        return switch (status) {
            case VERIFIED, ACCEPTED, UNCONFIRMED -> true;
            case REJECTED, UNKNOWN -> false;
        };
    }
}
