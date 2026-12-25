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

import static ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionResult.Status.*;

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
            return AssistantResponse.text("Не смогла узнать, что сейчас с устройствами. Ничего не меняла.");
        } catch (RuntimeException exception) {
            log.error("Assistant request failed before execution", exception);
            return AssistantResponse.text("Что-то у меня не сложилось. Попробуем ещё раз?");
        }

        ActionExecutionReport report = result.response().type() == PlanType.ACTION
                ? metrics.timer("assistant.stage", "stage", "execution")
                        .record(() -> assistantActionExecutor.executeAll(result.response().actions(), request.deadline()))
                : new ActionExecutionReport(List.of());
        AssistantResponse response = buildResultResponse(report, result.response());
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

    private AssistantResponse buildResultResponse(ActionExecutionReport report, AssistantResponse plan) {
        var results = report.results();
        if (results.isEmpty()) {
            return plan;
        }
        long verified = results.stream().filter(result -> result.status() == VERIFIED).count();
        if (verified == results.size() && hasSpokenAnswer(plan)) {
            return plan;
        }
        String answer = results.size() == 1 ? describe(results.getFirst()) : describeGroup(results, verified);
        return AssistantResponse.withActions(answer, plan.actions());
    }

    private boolean hasSpokenAnswer(AssistantResponse plan) {
        String text = plan.answer();
        return !text.isBlank() && !text.contains("Home Assistant") && plan.actions().stream()
                .noneMatch(action -> text.contains(action.entityId()) || text.contains(action.actionCode()));
    }

    private String describe(ActionExecutionResult result) {
        var action = result.payload();
        return switch (result.status()) {
            case VERIFIED -> switch (action.actionCode()) {
                case "turn_on" -> "Включила.";
                case "turn_off" -> "Выключила.";
                case "toggle" -> "Переключила.";
                case "set_color" -> "Поменяла цвет.";
                case "set_brightness" -> "Выставила яркость на " + action.parameters().get("brightness_pct") + "%.";
                default -> "Готово.";
            };
            case ACCEPTED -> action.entityId().startsWith("scene.")
                    ? "Отправила команду на запуск сцены." : "Команду отправила, но проверить не успела.";
            case UNCONFIRMED -> switch (action.actionCode()) {
                case "set_brightness" -> "Попросила выставить яркость на " + action.parameters().get("brightness_pct")
                        + "%, но пока не вижу, получилось ли.";
                case "turn_off" -> "Попробовала выключить, но пока не вижу, получилось ли.";
                case "turn_on" -> "Попробовала включить, но пока не вижу, получилось ли.";
                default -> "Команду отправила, но пока не вижу результата.";
            };
            case UNKNOWN -> "Не знаю, дошла ли команда. На всякий случай не повторяла.";
            case REJECTED -> "Не смогла выполнить просьбу. " + result.error();
        };
    }

    private String describeGroup(List<ActionExecutionResult> results, long verified) {
        int total = results.size();
        if (verified == total) {
            return "Всё сделала.";
        }
        if (total == 2 && verified == 1 && results.stream().allMatch(result ->
                result.payload().entityId().startsWith("light.") && result.payload().actionCode().equals("turn_off"))) {
            var other = results.stream().filter(result -> result.status() != VERIFIED).findFirst().orElseThrow();
            return "Один светильник погас. " + switch (other.status()) {
                case UNKNOWN -> "Не знаю, дошла ли команда до второго.";
                case REJECTED -> "Второй выключить не смогла.";
                default -> "А вот за второй пока не поручусь.";
            };
        }
        long rejected = results.stream().filter(result -> result.status() == REJECTED).count();
        long unknown = results.stream().filter(result -> result.status() == UNKNOWN).count();
        long pending = total - verified - rejected - unknown;
        if (pending == total) {
            return "Отправила команды, но пока не вижу, всё ли сработало.";
        }
        if (unknown == total) {
            return "Не знаю, дошли ли команды. На всякий случай не повторяла.";
        }
        if (rejected == total) {
            return "Не смогла выполнить ни одной команды.";
        }
        String answer = verified > 0 ? "Точно сработало %d из %d.".formatted(verified, total) : "";
        if (rejected > 0) {
            answer += " Не смогла выполнить %d из %d.".formatted(rejected, total);
        }
        if (unknown > 0) {
            answer += " Не знаю, все ли команды дошли.";
        } else if (pending > 0) {
            answer += " За остальное пока не поручусь.";
        }
        return answer.strip();
    }
}
