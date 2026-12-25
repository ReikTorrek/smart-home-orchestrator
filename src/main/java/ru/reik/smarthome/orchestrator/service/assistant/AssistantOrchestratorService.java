package ru.reik.smarthome.orchestrator.service.assistant;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import ru.reik.smarthome.orchestrator.dto.assistant.*;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationKey;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationTurn;
import ru.reik.smarthome.orchestrator.service.assistant.client.AssistantRequestHandler;
import ru.reik.smarthome.orchestrator.service.assistant.client.AssistantRequestHandlerRegistry;
import ru.reik.smarthome.orchestrator.service.llm.LlmExecutionResultMapper;
import ru.reik.smarthome.orchestrator.service.llm.context.LlmConversationStore;

import java.util.List;
import java.util.stream.Collectors;

@Service
public class AssistantOrchestratorService {
    private static final Logger log = LoggerFactory.getLogger(AssistantOrchestratorService.class);

    private final AssistantActionExecutor assistantActionExecutor;
    private final AssistantRequestHandlerRegistry assistantRequestHandlerRegistry;
    private final LlmExecutionResultMapper executionResultMapper;
    private final LlmConversationStore conversationStore;
    private final MeterRegistry metrics;
    private final RecentRequests recentRequests = new RecentRequests();

    public AssistantOrchestratorService(
            AssistantActionExecutor assistantActionExecutor,
            AssistantRequestHandlerRegistry assistantRequestHandlerRegistry,
            LlmExecutionResultMapper executionResultMapper,
            LlmConversationStore conversationStore,
            MeterRegistry metrics
    ) {
        this.assistantActionExecutor = assistantActionExecutor;
        this.assistantRequestHandlerRegistry = assistantRequestHandlerRegistry;
        this.executionResultMapper = executionResultMapper;
        this.conversationStore = conversationStore;
        this.metrics = metrics;
    }

    public AssistantResponse handle(AssistantRequest request) {
        return metrics.timer("assistant.stage", "stage", "total")
                .record(() -> recentRequests.run(request, () -> process(request)));
    }

    private AssistantResponse process(AssistantRequest request) {
        AssistantHandlerResult result;
        try {
            AssistantRequestHandler handler = assistantRequestHandlerRegistry.get(request.clientType());
            result = handler.handle(request);
        } catch (RestClientException exception) {
            log.warn("Home Assistant request failed before execution", exception);
            return AssistantResponse.text("Не удалось получить данные из Home Assistant.");
        } catch (RuntimeException exception) {
            log.error("Assistant request failed before execution", exception);
            return AssistantResponse.text("Не удалось подготовить ответ на команду.");
        }

        ActionExecutionReport report = result.response().type() == PlanType.ACTION
                ? metrics.timer("assistant.stage", "stage", "execution")
                        .record(() -> assistantActionExecutor.executeAll(result.response().actions(), request.deadline()))
                : new ActionExecutionReport(List.of());
        AssistantResponse response = buildResultResponse(request.clientType(), report, result.response());
        if (result.policy() == ConversationPolicy.SAVE) {
            try {
                saveConversationTurn(request, response, report);
            } catch (RuntimeException exception) {
                log.warn("Failed to save assistant conversation turn", exception);
            }
        }
        return response;
    }

    private void saveConversationTurn(
            AssistantRequest request,
            AssistantResponse response,
            ActionExecutionReport report
    ) {
        conversationStore.append(
                LlmConversationKey.from(request),
                new LlmConversationTurn(
                        request.text(),
                        response,
                        executionResultMapper.map(report)
                ));
    }

    private AssistantResponse buildResultResponse(
            AssistantClientType clientType, ActionExecutionReport report, AssistantResponse plan
    ) {
        if (report.results().isEmpty()) {
            return plan;
        }
        String answer;
        if (report.results().size() == 1 && report.isSuccessful()) {
            var result = report.results().getFirst();
            answer = "Home Assistant принял команду." + switch (result.status()) {
                case VERIFIED -> " Состояние подтверждено.";
                case UNCONFIRMED -> " Состояние не подтверждено.";
                default -> "";
            };
            if (clientType == AssistantClientType.TELEGRAM) {
                answer += "\n%s → %s".formatted(result.payload().entityId(), result.payload().actionCode());
            }
        } else {
            answer = "Home Assistant принял команд: %d.".formatted(report.successCount());
            if (report.hasSuccesses()) {
                long verified = report.results().stream()
                        .filter(result -> result.status() == ActionExecutionResult.Status.VERIFIED).count();
                answer += " Состояние подтверждено для %d из %d.".formatted(verified, report.successCount());
            }
        }
        if (report.hasFailures()) {
            answer += "\nПриём не подтверждён для команд: %d.\n%s".formatted(report.failureCount(), formatFailures(report));
        }
        return AssistantResponse.withActions(answer, plan.actions());
    }

    private String formatFailures(ActionExecutionReport report) {
        return report.results().stream()
                .filter(result -> !result.success())
                .map(this::formatFailure)
                .collect(Collectors.joining("\n"));
    }

    private String formatFailure(ActionExecutionResult result) {
        return "- %s → %s: %s".formatted(
                result.payload().entityId(),
                result.payload().actionCode(),
                result.error()
        );
    }
}
