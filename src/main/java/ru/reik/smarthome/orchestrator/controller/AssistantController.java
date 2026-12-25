package ru.reik.smarthome.orchestrator.controller;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantClientType;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;
import ru.reik.smarthome.orchestrator.dto.voice.VoiceCommandRequest;
import ru.reik.smarthome.orchestrator.dto.voice.VoiceCommandResponse;
import ru.reik.smarthome.orchestrator.service.assistant.AssistantOrchestratorService;
import ru.reik.smarthome.orchestrator.security.AssistantApiTokenFilter;

import java.time.Instant;

@RestController
@RequestMapping("/api/v1/assistant")
public class AssistantController {
    private final AssistantOrchestratorService assistantOrchestratorService;

    public AssistantController(AssistantOrchestratorService assistantOrchestratorService) {
        this.assistantOrchestratorService = assistantOrchestratorService;
    }

    @PostMapping
    public VoiceCommandResponse handle(@Valid @RequestBody VoiceCommandRequest request,
            @RequestAttribute(name = AssistantApiTokenFilter.MEMORY_USER, required = false) String userId,
            @RequestHeader(name = "Idempotency-Key", required = false)
            @Pattern(regexp = "[A-Za-z0-9._:-]{1,128}") String key) {
        AssistantRequest assistantRequest = new AssistantRequest(
                AssistantClientType.AUDIO,
                request.conversationId(),
                request.text(),
                request.clientId(),
                key == null ? null : "voice:" + key,
                Instant.MAX, userId
        );

        AssistantResponse response = assistantOrchestratorService.handle(assistantRequest);

        return new VoiceCommandResponse(response.answer());
    }
}
