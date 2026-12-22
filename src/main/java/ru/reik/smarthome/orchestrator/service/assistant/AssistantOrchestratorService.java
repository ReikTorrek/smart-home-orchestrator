package ru.reik.smarthome.orchestrator.service.assistant;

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

import java.util.stream.Collectors;

@Service
public class AssistantOrchestratorService {
    private static final Logger log = LoggerFactory.getLogger(AssistantOrchestratorService.class);

    private final AssistantActionExecutor assistantActionExecutor;
    private final AssistantRequestHandlerRegistry assistantRequestHandlerRegistry;
    private final LlmExecutionResultMapper executionResultMapper;
    private final LlmConversationStore conversationStore;

    public AssistantOrchestratorService(
            AssistantActionExecutor assistantActionExecutor,
            AssistantRequestHandlerRegistry assistantRequestHandlerRegistry,
            LlmExecutionResultMapper executionResultMapper,
            LlmConversationStore conversationStore
    ) {
        this.assistantActionExecutor = assistantActionExecutor;
        this.assistantRequestHandlerRegistry = assistantRequestHandlerRegistry;
        this.executionResultMapper = executionResultMapper;
        this.conversationStore = conversationStore;
    }

    public AssistantResponse handle(AssistantRequest request) {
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

        ActionExecutionReport report = assistantActionExecutor.executeAll(result.response().actions());
        AssistantResponse response = buildResultResponse(request.clientType(), report, result.response());
        if (result.policy() == ConversationPolicy.SAVE) {
            try {
                AssistantResponse recorded = AssistantResponse.withActions(response.answer(), result.response().actions());
                saveConversationTurn(request, recorded, report);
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
        LlmConversationKey llmConversationKey = new LlmConversationKey(request.clientType(), request.conversationId());
        conversationStore.append(
                llmConversationKey,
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
        if (report.isSuccessful()) {
            String answer = report.results().size() == 1
                    ? "Home Assistant принял команду."
                    : "Home Assistant принял команд: %d.".formatted(report.successCount());
            if (clientType == AssistantClientType.TELEGRAM && report.results().size() == 1) {
                var action = report.results().getFirst().payload();
                answer += "\n%s → %s".formatted(action.entityId(), action.actionCode());
            }
            return AssistantResponse.withActions(answer, plan.actions());
        }
        return AssistantResponse.text("""
                Home Assistant принял команд: %d.
                Приём не подтверждён для команд: %d.
                %s
                """.formatted(report.successCount(), report.failureCount(), formatFailures(report)).strip());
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
