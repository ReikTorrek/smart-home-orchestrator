package ru.reik.smarthome.orchestrator.service.telegram;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import ru.reik.smarthome.orchestrator.client.TelegramClient;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantClientType;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;
import ru.reik.smarthome.orchestrator.service.assistant.AssistantOrchestratorService;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;

@Service
public class TelegramPollingService {
    private static final Logger log = LoggerFactory.getLogger(TelegramPollingService.class);
    private static final int MESSAGE_LIMIT = 4096;

    private final TelegramClient telegramClient;
    private final AssistantOrchestratorService assistantOrchestratorService;
    private final TelegramAccessService telegramAccessService;
    private final TelegramVoiceService telegramVoiceService;
    private final TelegramTextService telegramTextService;

    private final Map<Long, CompletableFuture<Void>> chatQueues = new HashMap<>();
    private final Semaphore capacity = new Semaphore(100);
    private long offset = 0;

    public TelegramPollingService(
            TelegramClient telegramClient,
            AssistantOrchestratorService assistantOrchestratorService,
            TelegramAccessService telegramAccessService,
            TelegramVoiceService telegramVoiceService,
            TelegramTextService telegramTextService
    ) {
        this.telegramClient = telegramClient;
        this.assistantOrchestratorService = assistantOrchestratorService;
        this.telegramAccessService = telegramAccessService;
        this.telegramVoiceService = telegramVoiceService;
        this.telegramTextService = telegramTextService;
    }

    @PostConstruct
    public void init() {
        telegramClient.dropUpdates(0);
    }

    @Scheduled(fixedDelayString = "${telegram.polling-delay-ms:1500}")
    public synchronized void poll() {
        chatQueues.values().removeIf(CompletableFuture::isDone);
        for (Map<String, Object> update : getUpdatesWithRetry()) {
            if (!(update.get("update_id") instanceof Number id) || id.longValue() < offset) {
                continue;
            }
            if (update.get("message") instanceof Map<?, ?> message && message.get("chat") instanceof Map<?, ?> chat
                    && chat.get("id") instanceof Number chatId) {
                if (!capacity.tryAcquire()) {
                    break;
                }
                var previous = chatQueues.getOrDefault(chatId.longValue(), CompletableFuture.completedFuture(null));
                var next = previous.thenRunAsync(() -> processUpdate(update), Thread::startVirtualThread);
                chatQueues.put(chatId.longValue(), next.whenComplete((unused, failure) -> capacity.release()));
            }
            offset = id.longValue() + 1;
        }
    }

    @PreDestroy
    public synchronized void drain() {
        chatQueues.values().forEach(CompletableFuture::join);
    }

    @SuppressWarnings("unchecked")
    private void handleUpdate(Map<String, Object> update) {
        Map<String, Object> message = (Map<String, Object>) update.get("message");

        if (message == null) {
            return;
        }

        Map<String, Object> chat = (Map<String, Object>) message.get("chat");

        if (chat == null) {
            return;
        }

        Number chatId = (Number) chat.get("id");
        Map<String, Object> from = (Map<String, Object>) message.get("from");
        if (from == null) {
            log.warn("Telegram message has no sender");

            return;
        }

        String id = from.get("id").toString();
        if (!telegramAccessService.isOwner(id, String.valueOf(chatId))) {
            sendMessageWithRetry(chatId.longValue(), "Ты ничего не перепутал?");

            return;
        }

        String text = "";
        if (message.containsKey("voice")) {
            text = telegramVoiceService.handleMessage(message);
            if (text.isBlank()) {
                sendMessageWithRetry(chatId.longValue(), "Не удалось распознать речь в голосовом сообщении.");
                return;
            }
        } else if (message.containsKey("text")) {
            text = telegramTextService.handleMessage(message);
        }

        boolean privateOwner = "private".equals(chat.get("type")) && id.equals(chatId.toString())
                && telegramAccessService.isOwnedUser(id);
        AssistantResponse assistantResponse = assistantOrchestratorService.handle(
                new AssistantRequest(AssistantClientType.TELEGRAM, chatId.toString(), text, null,
                        "telegram:" + update.get("update_id"), Instant.MAX, privateOwner ? id : null)
        );

        String answer = assistantResponse.answer();
        while (answer.length() > MESSAGE_LIMIT) {
            int end = answer.lastIndexOf('\n', MESSAGE_LIMIT);
            if (end <= 0) {
                end = Character.isHighSurrogate(answer.charAt(MESSAGE_LIMIT - 1)) ? MESSAGE_LIMIT - 1 : MESSAGE_LIMIT;
            }
            sendMessageWithRetry(chatId.longValue(), answer.substring(0, end));
            answer = answer.substring(answer.charAt(end) == '\n' ? end + 1 : end);
        }
        if (!answer.isEmpty()) {
            sendMessageWithRetry(chatId.longValue(), answer);
        }
    }

    private void processUpdate(Map<String, Object> update) {
        try {
            handleUpdate(update);
        } catch (Exception exception) {
            log.error("Telegram update processing failed, updateId={}", update.get("update_id"), exception);
            sendProcessingErrorSafely(update);
        }
    }

    private List<Map<String, Object>> getUpdatesWithRetry() {
        int maxAttempts = 3;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                log.debug("Polling Telegram updates. Current offset: {}", offset);

                return telegramClient.getUpdates(offset);
            } catch (Exception exception) {
                if (attempt == maxAttempts) {
                    log.error("Telegram polling failed after {} attempts", maxAttempts, exception);

                    return List.of();
                }

                log.warn("Telegram polling attempt {}/{} failed", attempt, maxAttempts, exception);

                if (sleepBeforeRetry()) {
                    return List.of();
                }
            }
        }

        return List.of();
    }

    private boolean sleepBeforeRetry() {
        try {
            Thread.sleep(2000);

            return false;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            log.warn("Telegram retry sleep interrupted", exception);

            return true;
        }
    }

    private void sendProcessingErrorSafely(Map<String, Object> update) {
        try {
            boolean isValidUpdate = telegramAccessService.isValidUpdate(update);
            if (!isValidUpdate) {
                return;
            }

            Number chatId = (Number) ((Map<?, ?>) ((Map<?, ?>) update.get("message")).get("chat")).get("id");

            sendMessageWithRetry(chatId.longValue(), "Не удалось обработать команду. Ошибка уже записана в журнал.");
        } catch (Exception exception) {
            log.error(
                    "Failed to send processing error "
                            + "to Telegram",
                    exception
            );
        }
    }

    private void sendMessageWithRetry(long chatId, String text) {
        int maxAttempts = 3;

        for (
                int attempt = 1;
                attempt <= maxAttempts;
                attempt++
        ) {
            try {
                telegramClient.sendMessage(chatId, text);

                return;
            } catch (Exception exception) {
                if (attempt == maxAttempts) {
                    log.error("Failed to send Telegram message after {} attempts, chatId={}", maxAttempts, chatId, exception);

                    return;
                }

                log.warn("Telegram send attempt {}/{} failed, chatId={}", attempt, maxAttempts, chatId, exception);

                if (sleepBeforeRetry()) {
                    return;
                }
            }
        }

    }
}
