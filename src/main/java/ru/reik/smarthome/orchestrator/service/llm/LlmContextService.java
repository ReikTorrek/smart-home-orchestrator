package ru.reik.smarthome.orchestrator.service.llm;

import org.springframework.stereotype.Service;
import ru.reik.smarthome.orchestrator.client.HomeAssistantClient;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantStateAttributes;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationTurn;
import ru.reik.smarthome.orchestrator.dto.llm.LlmEntityContext;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeEntity;
import ru.reik.smarthome.orchestrator.service.CatalogService;
import ru.reik.smarthome.orchestrator.service.homeassistant.LiveStates;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
public class LlmContextService {
    private final CatalogService catalogService;
    private final HomeAssistantClient homeAssistantClient;
    private final LlmCandidateSelector candidateSelector;
    private final LiveStates liveStates;

    public LlmContextService(CatalogService catalogService, HomeAssistantClient homeAssistantClient,
                             LlmCandidateSelector candidateSelector, LiveStates liveStates) {
        this.catalogService = catalogService;
        this.homeAssistantClient = homeAssistantClient;
        this.candidateSelector = candidateSelector;
        this.liveStates = liveStates;
    }

    public LlmCandidateSelector.Selection resolve(AssistantRequest request, List<LlmConversationTurn> history,
                                                 Map<String, String> aliases) {
        CatalogService.Snapshot snapshot = catalogService.getSnapshot();

        var entities = entities(snapshot, liveStates.current().orElseGet(this::readStates), aliases);
        return candidateSelector.select(request, history, entities, snapshot.rooms(), aliases);
    }

    public record FreshSnapshot(List<LlmEntityContext> entities, Map<String, HomeAssistantState> states) {}

    public FreshSnapshot freshSnapshot(Map<String, String> aliases) {
        var current = readStates();
        return new FreshSnapshot(entities(catalogService.getSnapshot(), current, aliases), current);
    }

    private Map<String, HomeAssistantState> readStates() {
        return homeAssistantClient.getStates().stream()
                .collect(Collectors.toMap(HomeAssistantState::entityId, Function.identity()));
    }

    private List<LlmEntityContext> entities(CatalogService.Snapshot snapshot, Map<String, HomeAssistantState> currentStates,
                                            Map<String, String> aliases) {
        return snapshot.entities().stream()
                .map(entity -> mapEntity(entity, currentStates.get(entity.entityId()), aliases))
                .toList();
    }

    private LlmEntityContext mapEntity(
            SmartHomeEntity entity,
            HomeAssistantState currentState,
            Map<String, String> aliases
    ) {
        boolean available = currentState != null && currentState.actionUnavailableReason() == null;
        return new LlmEntityContext(
                entity.entityId(),
                entity.domain(),
                entity.name(),
                currentState == null ? "missing" : currentState.state() == null ? "unknown" : currentState.state(),
                entity.room(),
                aliases.isEmpty() ? entity.aliases() : Stream.concat(entity.aliases().stream(),
                        aliases.entrySet().stream().filter(entry -> entry.getValue().equals(entity.entityId()))
                                .map(Map.Entry::getKey)).distinct().toList(),
                available ? extractCurrentValues(entity.domain(), currentState.attributes()) : Map.of(),
                available && !"sensor".equals(entity.domain()) ? entity.actions() : List.of()
        );
    }

    private Map<String, Object> extractCurrentValues(
            String domain,
            HomeAssistantStateAttributes attributes
    ) {
        if (attributes == null) {
            return Map.of();
        }

        Map<String, Object> values =
                new LinkedHashMap<>();

        if ("light".equals(domain)) {
            addLightValues(values, attributes);
        }

        return Map.copyOf(values);
    }

    private void addLightValues(
            Map<String, Object> values,
            HomeAssistantStateAttributes attributes
    ) {
        if (attributes.brightness() != null) {
            values.put(
                    "brightness_pct",
                    attributes.brightnessPercent()
            );
        }

        if (attributes.colorMode() != null) {
            values.put(
                    "color_mode",
                    attributes.colorMode()
            );
        }

        if (attributes.colorTempKelvin() != null) {
            values.put(
                    "color_temp_kelvin",
                    attributes.colorTempKelvin()
            );
        }

        if (attributes.minColorTempKelvin() != null) {
            values.put(
                    "min_color_temp_kelvin",
                    attributes.minColorTempKelvin()
            );
        }

        if (attributes.maxColorTempKelvin() != null) {
            values.put(
                    "max_color_temp_kelvin",
                    attributes.maxColorTempKelvin()
            );
        }

        if (attributes.rgbColor() != null) {
            values.put(
                    "rgb_color",
                    attributes.rgbColor()
            );
        }

        if (attributes.xyColor() != null) {
            values.put(
                    "xy_color",
                    attributes.xyColor()
            );
        }

        if (attributes.hsColor() != null) {
            values.put(
                    "hs_color",
                    attributes.hsColor()
            );
        }

        if (attributes.effect() != null) {
            values.put(
                    "effect",
                    attributes.effect()
            );
        }
    }

}
