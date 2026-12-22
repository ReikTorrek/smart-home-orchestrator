package ru.reik.smarthome.orchestrator.dto.homeassistant;

import java.util.Map;

public record HomeAssistantRoomMetadata(Map<String, String> rooms, Map<String, Entity> entities) {
    public HomeAssistantRoomMetadata {
        rooms = rooms == null ? Map.of() : Map.copyOf(rooms);
        entities = entities == null ? Map.of() : Map.copyOf(entities);
    }

    public record Entity(String roomId, String deviceName) {}
}
