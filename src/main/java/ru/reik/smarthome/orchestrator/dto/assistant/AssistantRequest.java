package ru.reik.smarthome.orchestrator.dto.assistant;

import java.time.Instant;

public record AssistantRequest(
        AssistantClientType clientType,
        String conversationId,
        String text,
        String clientId,
        String requestId,
        Instant deadline,
        String userId
) {
    public AssistantRequest(AssistantClientType clientType, String conversationId, String text, String clientId,
                            String requestId, Instant deadline) {
        this(clientType, conversationId, text, clientId, requestId, deadline, null);
    }

    public AssistantRequest(AssistantClientType clientType, String conversationId, String text, String clientId) {
        this(clientType, conversationId, text, clientId, null, Instant.MAX);
    }

    public AssistantRequest {
        if (clientType == null) {
            throw new IllegalStateException("clientType is null");
        }

        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException(
                    "conversationId must not be blank"
            );
        }

        text = text == null ? "" : text;
        if (userId != null && userId.isBlank()) {
            throw new IllegalArgumentException("userId must not be blank");
        }
        if (deadline == null) {
            throw new IllegalArgumentException("deadline is required");
        }
    }
}
