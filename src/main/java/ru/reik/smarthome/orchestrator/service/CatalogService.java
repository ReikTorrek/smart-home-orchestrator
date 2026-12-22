package ru.reik.smarthome.orchestrator.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import ru.reik.smarthome.orchestrator.client.HomeAssistantClient;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantContextProperties;
import ru.reik.smarthome.orchestrator.config.homeassistant.HomeAssistantDiscoveryProperties;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantRoomMetadata;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;
import ru.reik.smarthome.orchestrator.dto.smarthome.CatalogRefreshResult;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeEntity;
import ru.reik.smarthome.orchestrator.service.homeassistant.HomeAssistantEntityMapper;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

@Service
public class CatalogService {
    private static final Logger log = LoggerFactory.getLogger(CatalogService.class);

    private final HomeAssistantClient homeAssistantClient;
    private final HomeAssistantEntityMapper homeAssistantEntityMapper;
    private final HomeAssistantDiscoveryProperties discoveryProperties;
    private final AssistantContextProperties contextProperties;

    private final AtomicReference<Snapshot> snapshot = new AtomicReference<>(new Snapshot(List.of(), Map.of()));

    public CatalogService(
            HomeAssistantClient homeAssistantClient,
            HomeAssistantEntityMapper homeAssistantEntityMapper,
            HomeAssistantDiscoveryProperties discoveryProperties,
            AssistantContextProperties contextProperties
    ) {
        this.homeAssistantClient = homeAssistantClient;
        this.homeAssistantEntityMapper = homeAssistantEntityMapper;
        this.discoveryProperties = discoveryProperties;
        this.contextProperties = contextProperties;
    }

    public List<SmartHomeEntity> getEntities() {
        return snapshot.get().entities();
    }

    public Snapshot getSnapshot() {
        return snapshot.get();
    }

    public CatalogRefreshResult refresh() {
        List<HomeAssistantState> states = homeAssistantClient.getStates();
        HomeAssistantRoomMetadata metadata = readRoomMetadata();

        List<SmartHomeEntity> entities = states.stream()
                .map(homeAssistantEntityMapper::map)
                .flatMap(Optional::stream)
                .filter(entity -> discoveryProperties.rules().get(entity.domain()).hasActions()
                        != entity.actionless())
                .map(entity -> attachLocation(entity, metadata))
                .toList();

        snapshot.set(new Snapshot(entities, metadata.rooms()));
        return new CatalogRefreshResult(entities.size(), Instant.now());
    }

    private HomeAssistantRoomMetadata readRoomMetadata() {
        try {
            return homeAssistantClient.getRoomMetadata();
        } catch (RuntimeException exception) {
            log.warn("Could not load Home Assistant room metadata. Using discovery and configured overrides.");
            log.debug("Home Assistant room metadata request failed", exception);
            return new HomeAssistantRoomMetadata(Map.of(), Map.of());
        }
    }

    private SmartHomeEntity attachLocation(SmartHomeEntity entity, HomeAssistantRoomMetadata metadata) {
        HomeAssistantRoomMetadata.Entity source = metadata.entities().get(entity.entityId());
        String room = source == null || source.roomId() == null ? null : metadata.rooms().get(source.roomId());
        var aliases = new LinkedHashSet<String>();
        if (source != null && source.deviceName() != null && !source.deviceName().isBlank()
                && !source.deviceName().equalsIgnoreCase(entity.name())) {
            aliases.add(source.deviceName());
        }
        var override = contextProperties.entityOverrides().get(entity.entityId());
        if (override != null) {
            if (override.room() != null && !override.room().isBlank()) {
                String configuredRoom = override.room().strip();
                room = metadata.rooms().getOrDefault(configuredRoom, configuredRoom);
            }
            aliases.addAll(override.aliases());
        }
        return entity.withLocation(room, List.copyOf(aliases));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void refreshOnStartUp() {
        try {
            refresh();
        } catch (Exception e) {
            log.warn("Error while refreshing catalog.", e);
        }
    }

    public record Snapshot(List<SmartHomeEntity> entities, Map<String, String> rooms) {}
}
