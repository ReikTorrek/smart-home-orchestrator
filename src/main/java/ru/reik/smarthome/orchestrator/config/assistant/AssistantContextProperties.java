package ru.reik.smarthome.orchestrator.config.assistant;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.time.ZoneId;
import java.util.List;
import java.util.Map;

@Validated
@ConfigurationProperties(prefix = "assistant.context")
public record AssistantContextProperties(
        String timeZone,
        Map<String, String> clientRooms,
        Map<String, EntityOverride> entityOverrides
) {
    public AssistantContextProperties {
        if (timeZone == null || timeZone.isBlank()) {
            throw new IllegalArgumentException("assistant.context.time-zone must not be blank");
        }

        /*
         * Сразу проверяем корректность значения.
         * При ошибке приложение не должно тихо использовать
         * случайный часовой пояс сервера.
         */
        ZoneId.of(timeZone);
        clientRooms = clientRooms == null ? Map.of() : Map.copyOf(clientRooms);
        entityOverrides = entityOverrides == null ? Map.of() : Map.copyOf(entityOverrides);
    }

    public record EntityOverride(String room, List<String> aliases) {
        public EntityOverride {
            aliases = aliases == null ? List.of() : aliases.stream().map(String::strip)
                    .filter(alias -> !alias.isEmpty()).toList();
        }
    }
}
