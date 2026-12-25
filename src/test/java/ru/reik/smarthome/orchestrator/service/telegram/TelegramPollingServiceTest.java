package ru.reik.smarthome.orchestrator.service.telegram;

import org.junit.jupiter.api.Test;
import ru.reik.smarthome.orchestrator.client.TelegramClient;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;
import ru.reik.smarthome.orchestrator.service.assistant.AssistantOrchestratorService;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class TelegramPollingServiceTest {
    @Test
    void slowVoiceKeepsChatOrderWithoutBlockingOtherChatsOrReprocessingUpdates() throws Exception {
        var client = mock(TelegramClient.class);
        var assistant = mock(AssistantOrchestratorService.class);
        var access = mock(TelegramAccessService.class);
        var voice = mock(TelegramVoiceService.class);
        var polling = new TelegramPollingService(client, assistant, access, voice, new TelegramTextService());
        var transcribing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(access.isOwner(anyString(), anyString())).thenReturn(true);
        when(voice.handleMessage(anyMap())).thenAnswer(call -> {
            transcribing.countDown();
            release.await(5, TimeUnit.SECONDS);
            return "first";
        });
        when(assistant.handle(any())).thenAnswer(call -> AssistantResponse.text(call.<AssistantRequest>getArgument(0).text()));
        var second = update(2, 1, "second");
        when(client.getUpdates(0)).thenReturn(List.of(update(1, 1, null)));
        when(client.getUpdates(2)).thenReturn(List.of(second, second, update(3, 2, "independent")));
        var thread = Thread.startVirtualThread(() -> {
            polling.poll();
            polling.poll();
        });
        try {
            assertThat(transcribing.await(2, TimeUnit.SECONDS)).isTrue();
            verify(client, timeout(1500)).sendMessage(2L, "independent");
            verify(client, never()).sendMessage(1L, "second");
        } finally {
            release.countDown();
            thread.join();
            polling.drain();
        }
        var order = inOrder(client);
        order.verify(client).sendMessage(1L, "first");
        order.verify(client).sendMessage(1L, "second");
        verify(assistant, times(3)).handle(any());
    }

    private Map<String, Object> update(int id, int chat, String text) {
        return Map.of("update_id", id, "message", Map.of("chat", Map.of("id", chat), "from", Map.of("id", 1),
                text == null ? "voice" : "text", text == null ? Map.of() : text));
    }
}
