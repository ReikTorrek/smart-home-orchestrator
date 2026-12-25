package ru.reik.smarthome.orchestrator.config.assistant;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("assistant.memory")
public record MemoryBindings(String ownerId, String voiceToken, String aliceUserId) {
    public MemoryBindings {
        if ((ownerId == null || ownerId.isBlank()) && ((voiceToken != null && !voiceToken.isBlank())
                || (aliceUserId != null && !aliceUserId.isBlank()))) {
            throw new IllegalArgumentException("Owner memory bindings require an owner ID");
        }
    }

    public String aliceOwner(String userId) {
        return aliceUserId != null && !aliceUserId.isBlank() && aliceUserId.equals(userId) ? ownerId : null;
    }
}
