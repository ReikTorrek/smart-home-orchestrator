package ru.reik.smarthome.orchestrator.service.assistant;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.ResourceAccessException;
import ru.reik.smarthome.orchestrator.dto.assistant.*;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.service.assistant.client.AssistantRequestHandler;
import ru.reik.smarthome.orchestrator.service.assistant.client.AssistantRequestHandlerRegistry;
import ru.reik.smarthome.orchestrator.service.homeassistant.HomeAssistantActionService;
import ru.reik.smarthome.orchestrator.service.llm.LlmExecutionResultMapper;
import ru.reik.smarthome.orchestrator.service.llm.context.InMemoryLlmConversationStore;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
    void concurrentDeliveriesShareOneExecutionAndOneHistoryEntry() throws Exception {
        var service = orchestrator();
        var keyed = new AssistantRequest(AssistantClientType.AUDIO, "test", "Выключи свет", "client", "voice:1", Instant.MAX);
        var dispatching = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(handler.handle(keyed)).thenReturn(AssistantHandlerResult.save(AssistantResponse.withAction("", first)));
        when(actions.execute(first, Instant.MAX)).thenAnswer(call -> {
            dispatching.countDown();
            release.await(3, TimeUnit.SECONDS);
            return new ActionExecutionResult(first, ActionExecutionResult.Status.VERIFIED, null, null, null);
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var original = workers.submit(() -> service.handle(keyed));
            assertThat(dispatching.await(2, TimeUnit.SECONDS)).isTrue();
            var retry = workers.submit(() -> service.handle(keyed));
            release.countDown();
            assertThat(retry.get()).isEqualTo(original.get());
        }
        verify(actions).execute(first, Instant.MAX);
        verify(history).append(any(), any());
    }

    @Test
    void returnsAnAnswerWhenContextCannotBeLoaded() {
        when(handler.handle(request)).thenThrow(new ResourceAccessException("HA timeout"));

        assertThat(orchestrator().handle(request).answer()).contains("Не смогла узнать", "Ничего не меняла");
        verifyNoInteractions(actions, history);
    }

    @Test
    void keepsAcceptedAndUnconfirmedResultsWhenHistoryCannotBeSaved() {
        when(handler.handle(request)).thenReturn(AssistantHandlerResult.save(
                AssistantResponse.withActions("Всё выключено", List.of(first, second))));
        when(actions.execute(first, Instant.MAX)).thenReturn(
                new ActionExecutionResult(first, ActionExecutionResult.Status.VERIFIED, null, null, null));
        when(actions.execute(second, Instant.MAX)).thenThrow(new ResourceAccessException("Read timed out"));
        doThrow(new IllegalStateException("Cannot write history")).when(history).append(any(), any());

        assertThat(orchestrator().handle(request).answer())
                .contains("Один светильник погас", "Не знаю, дошла ли команда до второго")
                .doesNotContain("Всё выключено", "light.", "turn_off");
        verify(actions).execute(first, Instant.MAX);
        verify(actions).execute(second, Instant.MAX);
    }

    private AssistantOrchestratorService orchestrator() {
        when(handler.clientType()).thenReturn(AssistantClientType.AUDIO);
        return new AssistantOrchestratorService(new AssistantActionExecutor(actions),
                new AssistantRequestHandlerRegistry(List.of(handler)),
                new LlmExecutionResultMapper(), history, new SimpleMeterRegistry());
    }
}
