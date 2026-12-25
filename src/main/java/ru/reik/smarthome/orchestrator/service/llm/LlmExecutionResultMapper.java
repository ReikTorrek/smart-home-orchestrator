package ru.reik.smarthome.orchestrator.service.llm;

import org.springframework.stereotype.Component;
import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionReport;
import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionResult;
import ru.reik.smarthome.orchestrator.dto.llm.LlmExecutionResult;
import ru.reik.smarthome.orchestrator.dto.llm.LlmExecutionResult.Status;

import java.util.List;

@Component
public class LlmExecutionResultMapper {
    public LlmExecutionResult map(ActionExecutionReport actionExecutionReport) {
        List<LlmExecutionResult.ActionResult> actions = actionExecutionReport.results().stream()
                .map(result -> new LlmExecutionResult.ActionResult(
                        result.payload().entityId(),
                        result.payload().actionCode(),
                        result.status(),
                        result.success(),
                        result.error(),
                        result.before(),
                        result.after()
                ))
                .toList();

        return new LlmExecutionResult(
                resolveStatus(actionExecutionReport),
                actionExecutionReport.successCount(),
                actionExecutionReport.failureCount(),
                actions
        );
    }

    private Status resolveStatus(
            ActionExecutionReport report
    ) {
        if (report.results().isEmpty()) {
            return Status.NO_ACTIONS;
        }

        if (report.isSuccessful()) {
            return Status.SUCCESS;
        }

        if (report.hasSuccesses()) {
            return Status.PARTIAL_SUCCESS;
        }

        return report.results().stream().anyMatch(result -> result.status() == ActionExecutionResult.Status.UNKNOWN)
                ? Status.UNKNOWN : Status.FAILURE;
    }
}
