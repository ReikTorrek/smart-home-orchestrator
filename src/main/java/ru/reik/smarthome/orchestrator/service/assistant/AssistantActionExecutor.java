package ru.reik.smarthome.orchestrator.service.assistant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionReport;
import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionResult;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.service.homeassistant.HomeAssistantActionService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Service
public class AssistantActionExecutor {
    private static final Logger log = LoggerFactory.getLogger(AssistantActionExecutor.class);
    private final HomeAssistantActionService homeAssistantActionService;

    public AssistantActionExecutor(HomeAssistantActionService homeAssistantActionService) {
        this.homeAssistantActionService = homeAssistantActionService;
    }

    public ActionExecutionReport executeAll(List<HomeAssistantActionPayload> actions, Instant deadline) {
        List<ActionExecutionResult> results = new ArrayList<>();

        for (HomeAssistantActionPayload action : actions) {
            results.add(execute(action, deadline));
        }

        // Share one grace period across the plan so a slow lamp cannot delay the next command.
        Instant until = Instant.now().plusMillis(350);
        Instant limit = until.isBefore(deadline) ? until : deadline;
        try {
            results.replaceAll(result -> result.status() == ActionExecutionResult.Status.UNCONFIRMED
                    ? homeAssistantActionService.confirmFromEvents(result, limit) : result);
        } catch (RuntimeException exception) {
            log.warn("Could not verify accepted actions from HA events", exception);
        }
        return new ActionExecutionReport(results);
    }

    private ActionExecutionResult execute(HomeAssistantActionPayload action, Instant deadline) {
        try {
            return homeAssistantActionService.execute(action, deadline);
        } catch (Exception exception) {
            log.error(
                    "Failed to execute Home Assistant action: {}",
                    action,
                    exception
            );

            boolean rejected = exception instanceof IllegalArgumentException || exception instanceof IllegalStateException;
            return new ActionExecutionResult(action, rejected ? ActionExecutionResult.Status.REJECTED
                    : ActionExecutionResult.Status.UNKNOWN, rejected ? exception.getMessage()
                    : "Результат команды неизвестен.", null, null);
        }
    }
}
