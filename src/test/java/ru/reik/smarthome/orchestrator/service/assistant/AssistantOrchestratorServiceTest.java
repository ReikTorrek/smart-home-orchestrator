package ru.reik.smarthome.orchestrator.service.assistant;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import ru.reik.smarthome.orchestrator.dto.assistant.*;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.service.assistant.client.AssistantRequestHandler;
import ru.reik.smarthome.orchestrator.service.assistant.client.AssistantRequestHandlerRegistry;
import ru.reik.smarthome.orchestrator.service.homeassistant.HomeAssistantActionService;
import ru.reik.smarthome.orchestrator.service.llm.LlmExecutionResultMapper;
import ru.reik.smarthome.orchestrator.service.llm.context.InMemoryLlmConversationStore;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AssistantOrchestratorServiceTest {
    private final AssistantRequestHandler handler = mock(AssistantRequestHandler.class);
    private final HomeAssistantActionService actions = mock(HomeAssistantActionService.class);
    private final InMemoryLlmConversationStore history = mock(InMemoryLlmConversationStore.class);
    private final AssistantRequest request = new AssistantRequest(AssistantClientType.AUDIO, "test", "Выключи свет", null);
    private final HomeAssistantActionPayload first = new HomeAssistantActionPayload("light.first", "turn_off", Map.of());
    private final HomeAssistantActionPayload second = new HomeAssistantActionPayload("light.second", "turn_off", Map.of());

    @Test
    void returnsAnAnswerWhenContextCannotBeLoaded() {
        when(handler.handle(request)).thenThrow(new ResourceAccessException("HA timeout"));

        assertThat(orchestrator().handle(request).answer()).contains("Home Assistant");
        verifyNoInteractions(actions, history);
    }

    @Test
    void keepsAcceptedAndUnconfirmedResultsWhenHistoryCannotBeSaved() {
        when(handler.handle(request)).thenReturn(AssistantHandlerResult.save(
                AssistantResponse.withActions("Всё выключено", List.of(first, second))));
        doThrow(new ResourceAccessException("Read timed out")).when(actions).execute(second);
        doThrow(new IllegalStateException("Cannot write history")).when(history).append(any(), any());

        assertThat(orchestrator().handle(request).answer())
                .contains("Home Assistant принял команд: 1", "Результат команды неизвестен", "light.second")
                .doesNotContain("Всё выключено");
        verify(actions).execute(first);
        verify(actions).execute(second);
    }

    private AssistantOrchestratorService orchestrator() {
        when(handler.clientType()).thenReturn(AssistantClientType.AUDIO);
        return new AssistantOrchestratorService(new AssistantActionExecutor(actions),
                new AssistantRequestHandlerRegistry(List.of(handler)),
                new LlmExecutionResultMapper(), history);
    }
}
