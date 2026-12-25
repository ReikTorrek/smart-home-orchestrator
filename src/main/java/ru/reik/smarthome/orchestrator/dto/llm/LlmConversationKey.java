package ru.reik.smarthome.orchestrator.dto.llm;

import ru.reik.smarthome.orchestrator.dto.assistant.AssistantClientType;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;

public record LlmConversationKey(
        AssistantClientType clientType,
        String conversationId,
        String userId
) {
    public LlmConversationKey(AssistantClientType clientType, String conversationId) {
        this(clientType, conversationId, null);
    }

    public static LlmConversationKey from(AssistantRequest request) {
        return new LlmConversationKey(request.clientType(), request.conversationId(), request.userId());
    }

    public LlmConversationKey {
        if (clientType == null) {
            throw new IllegalArgumentException("clientType cannot be null");
        }

        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("conversationId cannot be blank");
        }
    }
}
