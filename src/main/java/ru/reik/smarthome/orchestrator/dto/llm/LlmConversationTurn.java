package ru.reik.smarthome.orchestrator.dto.llm;

import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;

import java.time.Instant;

public record LlmConversationTurn(
        String userMessage,
        AssistantResponse assistantResponse,
        LlmExecutionResult executionResult,
        Instant completedAt
) {
    public LlmConversationTurn(String userMessage, AssistantResponse assistantResponse, LlmExecutionResult executionResult) {
        this(userMessage, assistantResponse, executionResult, Instant.now());
    }
}
