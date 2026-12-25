package ru.reik.smarthome.orchestrator.dto.llm;

import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionResult;
import ru.reik.smarthome.orchestrator.dto.homeassistant.DeviceSnapshot;

import java.util.List;

public record LlmExecutionResult(
        Status status,
        long successCount,
        long failureCount,
        List<ActionResult> actions
) {
    public enum Status {
        NO_ACTIONS, SUCCESS, PARTIAL_SUCCESS, FAILURE, UNKNOWN
    }

    public record ActionResult(
            String entityId,
            String actionCode,
            ActionExecutionResult.Status status,
            boolean successful,
            String error,
            DeviceSnapshot before,
            DeviceSnapshot after
    ) {
    }
}
