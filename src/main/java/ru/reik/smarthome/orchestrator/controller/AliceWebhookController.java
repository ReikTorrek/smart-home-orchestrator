package ru.reik.smarthome.orchestrator.controller;

import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import ru.reik.smarthome.orchestrator.dto.alice.AliceRequestDto;
import ru.reik.smarthome.orchestrator.config.assistant.MemoryBindings;
import ru.reik.smarthome.orchestrator.dto.alice.AliceResponseDto;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantClientType;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;
import ru.reik.smarthome.orchestrator.service.assistant.AssistantOrchestratorService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@RestController
@RequestMapping("/api/v1/alice-webhook")
public class AliceWebhookController {
    private static final Logger log = LoggerFactory.getLogger(AliceWebhookController.class);
    private static final int BUDGET_SECONDS = 4;

    private final AssistantOrchestratorService assistantOrchestratorService;
    private final String webhookSecret;
    private final String skillId;
    private final MemoryBindings bindings;

    public AliceWebhookController(
            AssistantOrchestratorService assistantOrchestratorService,
            @Value("${alice.webhook-secret}") String webhookSecret,
            @Value("${alice.skill-id}") String skillId,
            MemoryBindings bindings
    ) {
        this.assistantOrchestratorService = assistantOrchestratorService;
        this.webhookSecret = webhookSecret;
        this.skillId = skillId;
        this.bindings = bindings;
    }

    @PostMapping("/{secret}")
    public AliceResponseDto handle(@PathVariable String secret, @Valid @RequestBody AliceRequestDto request) {
        if (!MessageDigest.isEqual(webhookSecret.getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8))) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }

        if (!skillId.equals(request.session().skillId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }

        String command = request.request().command();

        if (command.isBlank()) {
            return AliceResponseDto.speak("Привет. Я Рин. Слушаю тебя.", false);
        }

        AssistantRequest assistantRequest = new AssistantRequest(
                AssistantClientType.ALICE,
                "alice:" + request.session().sessionId(),
                command,
                "alice",
                "alice:" + request.session().messageId(),
                Instant.now().plusSeconds(BUDGET_SECONDS),
                request.session().user() == null ? null : bindings.aliceOwner(request.session().user().userId())
        );

        try {
            AssistantResponse response = CompletableFuture
                    .supplyAsync(() -> assistantOrchestratorService.handle(assistantRequest), Thread::startVirtualThread)
                    .get(BUDGET_SECONDS, TimeUnit.SECONDS);
            return AliceResponseDto.speak(response.answer(), false);
        } catch (TimeoutException exception) {
            return AliceResponseDto.speak("Не успела подтвердить результат. Проверь состояние устройства.", false);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return AliceResponseDto.speak("Не удалось подтвердить результат запроса.", false);
        } catch (ExecutionException | RuntimeException exception) {
            log.error("Alice request processing failed", exception);
            return AliceResponseDto.speak("Не удалось подтвердить результат запроса.", false);
        }
    }
}
