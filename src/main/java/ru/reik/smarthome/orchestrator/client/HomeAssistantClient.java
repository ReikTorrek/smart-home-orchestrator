package ru.reik.smarthome.orchestrator.client;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantRoomMetadata;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
public class HomeAssistantClient {
    private static final String ROOM_METADATA_TEMPLATE = """
            {"rooms": {
            {% for id in areas() %}
              {{ id | to_json }}: {{ area_name(id) | to_json }}{{ "," if not loop.last else "" }}
            {% endfor %}
            }, "entities": {
            {% for entity in states %}
              {% set id = entity.entity_id %}
              {{ id | to_json }}: {{ {
                "roomId": area_id(id),
                "deviceName": device_attr(id, "name_by_user") or device_attr(id, "name")
              } | to_json }}{{ "," if not loop.last else "" }}
            {% endfor %}
            }}
            """;

    private final RestClient restClient;
    private final RestClient templateRestClient;
    private final ObjectMapper objectMapper;

    public HomeAssistantClient(@Qualifier("homeAssistantClient") RestClient restClient,
                               @Qualifier("homeAssistantTemplateRestClient") RestClient templateRestClient,
                               ObjectMapper objectMapper) {
        this.restClient = restClient;
        this.templateRestClient = templateRestClient;
        this.objectMapper = objectMapper;
    }

    public List<HomeAssistantState> getStates() {
        List<HomeAssistantState> states = restClient.get()
                .uri(uriBuilder -> uriBuilder.path("/api/states").build())
                .retrieve()
                .body(new ParameterizedTypeReference<>() {
                });
        if (states == null) {
            throw new RestClientException("Home Assistant returned an empty states response");
        }
        return states;
    }

    public Optional<HomeAssistantState> getState(String entityId) {
        try {
            HomeAssistantState state = restClient.get()
                    .uri("/api/states/{entityId}", entityId)
                    .retrieve()
                    .body(HomeAssistantState.class);
            if (state == null || !entityId.equals(state.entityId())) {
                throw new RestClientException("Home Assistant returned an invalid state response");
            }
            return Optional.of(state);
        } catch (HttpClientErrorException.NotFound exception) {
            return Optional.empty();
        }
    }

    public HomeAssistantRoomMetadata getRoomMetadata() {
        String metadata = templateRestClient.post()
                .uri("/api/template")
                .body(Map.of("template", ROOM_METADATA_TEMPLATE))
                .retrieve()
                .body(String.class);
        if (metadata == null || metadata.isBlank()) {
            throw new RestClientException("Home Assistant returned empty room metadata");
        }
        HomeAssistantRoomMetadata result = objectMapper.readValue(metadata, HomeAssistantRoomMetadata.class);
        if (result == null) {
            throw new RestClientException("Home Assistant returned invalid room metadata");
        }
        return result;
    }

    public void callService(String domain, String service, Map<String, Object> body) {
        String path = "/api/services/%s/%s".formatted(domain, service);
        var response = restClient.post()
                .uri(uriBuilder -> uriBuilder.path(path).build())
                .body(body)
                .retrieve()
                .toBodilessEntity();
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw new RestClientException("Home Assistant did not acknowledge the service call");
        }
    }
}
