package ru.reik.smarthome.orchestrator.service.llm;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import ru.reik.smarthome.orchestrator.client.llm.LlmClient;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantHandlerResult;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.llm.*;
import ru.reik.smarthome.orchestrator.service.llm.context.LlmConversationStore;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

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

    public LlmPlanningService(
            LlmClient llmClient,
            LlmPromptFactory promptFactory,
            LlmPlanMapper planMapper,
            ObjectMapper objectMapper,
            LlmContextService llmContextService,
            LlmEnvironmentContextService environmentContextService,
            LlmConversationStore conversationStore
    ) {
        this.llmClient = llmClient;
        this.promptFactory = promptFactory;
        this.planMapper = planMapper;
        this.objectMapper = objectMapper;
        this.llmContextService = llmContextService;
        this.environmentContextService = environmentContextService;
        this.conversationStore = conversationStore;
    }

    public AssistantHandlerResult createPlan(AssistantRequest request) {
        String command = request.text();
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException("Команда для модели не должна быть пустой");
        }

        LlmConversationKey conversationKey = new LlmConversationKey(
                request.clientType(),
                request.conversationId()
        );
        List<LlmConversationTurn> history = conversationStore.get(conversationKey);
        LlmCandidateSelector.Selection selection = llmContextService.resolve(request, history);
        if (selection.reply() != null) {
            return AssistantHandlerResult.save(AssistantResponse.text(selection.reply()));
        }

        LlmEnvironmentContext envContext = environmentContextService.getCurrent();

        List<LlmMessage> messages = buildMessages(selection.useHistory() ? history : List.of(), command, selection,
                envContext);

        String responseJson;
        try {
            responseJson = llmClient.chat(messages, 0);
        } catch (RuntimeException exception) {
            log.warn("Could not get a response from the planning model", exception);
            return AssistantHandlerResult.skip(AssistantResponse.text("Не удалось получить ответ от модели."));
        }
        try {
            LlmPlan plan = objectMapper.readValue(responseJson, LlmPlan.class);
            AssistantResponse response = planMapper.map(plan, selection.entities());
            if (!selection.accepts(response.actions())) {
                throw new IllegalArgumentException("Brightness must change in the requested direction");
            }
            if (selection.brightnessDirection() != 0) {
                response = AssistantResponse.withActions(response.answer(), response.actions().stream()
                        .map(action -> new HomeAssistantActionPayload(action.entityId(), action.actionCode(),
                                action.parameters(), selection.brightnessDirection()))
                        .toList());
            }
            return AssistantHandlerResult.save(response);
        } catch (RuntimeException exception) {
            log.warn("Could not parse or validate the action plan", exception);
            return AssistantHandlerResult.skip(AssistantResponse.text("Модель вернула некорректный план."));
        }
    }

    public void clearConversation(AssistantRequest request) {
        LlmConversationKey conversationKey = new LlmConversationKey(
                request.clientType(),
                request.conversationId()
        );

        conversationStore.clear(conversationKey);
    }

    private List<LlmMessage> buildMessages(
            List<LlmConversationTurn> history,
            String command,
            LlmCandidateSelector.Selection selection,
            LlmEnvironmentContext envContext
    ) {
        List<LlmMessage> messages = new ArrayList<>();

        messages.add(LlmMessage.system(promptFactory.buildSystemPrompt()));

        for (LlmConversationTurn turn : history) {
            messages.add(LlmMessage.user(turn.userMessage()));
            messages.add(LlmMessage.assistant(buildAssistantHistoryContent(turn)));
        }

        String prompt = promptFactory.buildUserPrompt(command, selection.entities(), envContext, selection.roomHint());
        LlmMessage message = LlmMessage.user(prompt);
        messages.add(message);

        return List.copyOf(messages);
    }

    private String buildAssistantHistoryContent(LlmConversationTurn turn) {
        try {
            ObjectNode historyNode = objectMapper.createObjectNode();

            historyNode.set("plan", objectMapper.valueToTree(turn.assistantResponse()));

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
