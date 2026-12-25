package ru.reik.smarthome.orchestrator.service.assistant;

import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationKey;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;

final class RecentRequests {
    private record Key(LlmConversationKey dialog, String client, String id) {}
    private record Entry(String text, long started, FutureTask<AssistantResponse> task) {}

    // shortcut: single-process protection, use persistent keys before running multiple replicas.
    private final Map<Key, Entry> entries = new HashMap<>();
    private static final long WINDOW = Duration.ofMinutes(10).toNanos();

    AssistantResponse run(AssistantRequest request, Supplier<AssistantResponse> process) {
        if (request.requestId() == null) {
            return process.get();
        }
        var key = new Key(LlmConversationKey.from(request), request.clientId(), request.requestId());
        Entry entry;
        synchronized (entries) {
            long now = System.nanoTime();
            entries.values().removeIf(item -> item.task().isDone() && now - item.started() >= WINDOW);
            entry = entries.get(key);
            if (entry == null) {
                if (entries.size() >= 1024) {
                    return AssistantResponse.text("Слишком много запросов. Попробуй позже.");
                }
                entry = new Entry(request.text(), now, new FutureTask<>(process::get));
                entries.put(key, entry);
            } else if (!entry.text().equals(request.text())) {
                return AssistantResponse.text("Этот идентификатор уже использован для другой команды.");
            }
        }
        // FutureTask runs the first request once. Concurrent deliveries wait outside the lock.
        entry.task().run();
        try {
            return entry.task().get();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return AssistantResponse.text("Не удалось подтвердить результат запроса.");
        } catch (ExecutionException exception) {
            throw new IllegalStateException("Assistant request failed", exception.getCause());
        }
    }
}
