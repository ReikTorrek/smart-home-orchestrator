package ru.reik.smarthome.orchestrator.dto.llm;

import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;

public record LlmConversationTurn(
        String userMessage,
        AssistantResponse assistantResponse,
        LlmExecutionResult executionResult
) {
}
