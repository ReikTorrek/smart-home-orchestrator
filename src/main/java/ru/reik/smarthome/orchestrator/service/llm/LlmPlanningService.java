package ru.reik.smarthome.orchestrator.service.llm;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import ru.reik.smarthome.orchestrator.client.llm.LlmClient;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantHandlerResult;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantClientType;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.llm.*;
import ru.reik.smarthome.orchestrator.service.llm.context.LlmConversationStore;
import ru.reik.smarthome.orchestrator.service.llm.context.UserFactStore;
import ru.reik.smarthome.orchestrator.service.automation.AutomationCommands;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
public class LlmPlanningService {
    private static final Logger log = LoggerFactory.getLogger(LlmPlanningService.class);

    private final LlmClient llmClient;
    private final LlmPromptFactory promptFactory;
    private final LlmPlanMapper planMapper;
    private final ObjectMapper objectMapper;
    private final LlmContextService llmContextService;
    private final LlmEnvironmentContextService environmentContextService;
    private final LlmConversationStore conversationStore;
    private final MeterRegistry metrics;
    private final Optional<UserFactStore> memory;
    private final Optional<AutomationCommands> automations;

    public LlmPlanningService(
            LlmClient llmClient,
            LlmPromptFactory promptFactory,
            LlmPlanMapper planMapper,
            ObjectMapper objectMapper,
            LlmContextService llmContextService,
            LlmEnvironmentContextService environmentContextService,
            LlmConversationStore conversationStore,
            MeterRegistry metrics,
            Optional<UserFactStore> memory, Optional<AutomationCommands> automations
    ) {
        this.llmClient = llmClient;
        this.promptFactory = promptFactory;
        this.planMapper = planMapper;
        this.objectMapper = objectMapper;
        this.llmContextService = llmContextService;
        this.environmentContextService = environmentContextService;
        this.conversationStore = conversationStore;
        this.metrics = metrics;
        this.memory = memory;
        this.automations = automations;
    }

    public AssistantHandlerResult createPlan(AssistantRequest request) {
        String command = request.text();
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("Команда для модели не должна быть пустой");
        }

        if (AutomationCommands.matches(command)) {
            if (request.clientType() != AssistantClientType.TELEGRAM || request.userId() == null) {
                return AssistantHandlerResult.skip(AssistantResponse.text(
                        "Правила доступны владельцу в личном чате Telegram через /rule."));
            }
            return AssistantHandlerResult.skip(automations.map(service -> service.handle(request.userId(), command))
                    .orElseGet(() -> AssistantResponse.text("Для автоматизаций нужен профиль postgres.")));
        }
        List<LlmConversationTurn> history = conversationStore.get(LlmConversationKey.from(request));
        var facts = request.userId() == null ? UserFactStore.Facts.EMPTY
                : memory.map(store -> store.get(request.userId())).orElse(UserFactStore.Facts.EMPTY);
        LlmCandidateSelector.Selection selection = metrics.timer("assistant.stage", "stage", "context")
                .record(() -> llmContextService.resolve(request, history, facts.aliases()));
        if (selection.plan() != null) {
            return AssistantHandlerResult.save(metrics.timer("assistant.stage", "stage", "validation")
                    .record(() -> planMapper.map(selection.plan(), selection.entities())));
        }

        LlmEnvironmentContext envContext = environmentContextService.getCurrent();

        List<LlmMessage> messages = buildMessages(history, command, selection, envContext, facts.preferences());

        String responseJson;
        try {
            responseJson = metrics.timer("assistant.stage", "stage", "model").record(() -> llmClient.chat(messages, 0));
        } catch (RuntimeException exception) {
            log.warn("Could not get a response from the planning model", exception);
            return AssistantHandlerResult.skip(AssistantResponse.text("Не смогла обработать просьбу. Попробуем чуть позже?"));
        }
        try {
            AssistantResponse response = metrics.timer("assistant.stage", "stage", "validation")
                    .record(() -> validate(responseJson, selection));
            return AssistantHandlerResult.save(response);
        } catch (RuntimeException exception) {
            log.warn("Could not parse or validate the action plan", exception);
            return AssistantHandlerResult.skip(AssistantResponse.text("Я не уверена, что правильно тебя поняла. Ничего не меняла."));
        }
    }

    private AssistantResponse validate(String responseJson, LlmCandidateSelector.Selection selection) {
        LlmPlan plan = objectMapper.readerFor(LlmPlan.class)
                .with(EnumFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readValue(responseJson);
        AssistantResponse response = planMapper.map(plan, selection.entities());
        if (!selection.accepts(response.actions())) {
            throw new IllegalArgumentException("Brightness must change in the requested direction");
        }
        if (selection.brightnessDirection() == 0 || response.actions().isEmpty()) {
            return response;
        }
        return AssistantResponse.withActions(response.answer(), response.actions().stream()
                .map(action -> new HomeAssistantActionPayload(action.entityId(), action.actionCode(),
                        action.parameters(), selection.brightnessDirection()))
                .toList());
    }

    public void clearConversation(AssistantRequest request) {
        conversationStore.clear(LlmConversationKey.from(request));
    }

    private List<LlmMessage> buildMessages(
            List<LlmConversationTurn> history,
            String command,
            LlmCandidateSelector.Selection selection,
            LlmEnvironmentContext envContext,
            Map<String, String> preferences
    ) {
        List<LlmMessage> messages = new ArrayList<>();

        messages.add(LlmMessage.system(promptFactory.buildSystemPrompt()));

        for (LlmConversationTurn turn : history) {
            messages.add(LlmMessage.user(turn.userMessage()));
            messages.add(LlmMessage.assistant(buildAssistantHistoryContent(turn)));
        }

        String prompt = promptFactory.buildUserPrompt(command, selection.entities(), envContext, selection.roomHint(), preferences);
        LlmMessage message = LlmMessage.user(prompt);
        messages.add(message);

        return List.copyOf(messages);
    }

    private String buildAssistantHistoryContent(LlmConversationTurn turn) {
        try {
            ObjectNode historyNode = objectMapper.createObjectNode();

            historyNode.set("plan", objectMapper.valueToTree(turn.assistantResponse()));
            if (turn.completedAt() != null) {
                historyNode.put("completedAt", turn.completedAt().toString());
            }

            if (turn.executionResult() != null) {
                historyNode.set("executionResult", objectMapper.valueToTree(turn.executionResult()));
            }

            return objectMapper.writeValueAsString(historyNode);
        } catch (JacksonException exception) {
            throw new IllegalStateException(
                    "Не удалось сформировать историю для модели",
                    exception
            );
        }
    }
}
