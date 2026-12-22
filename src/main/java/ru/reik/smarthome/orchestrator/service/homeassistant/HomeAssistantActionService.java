package ru.reik.smarthome.orchestrator.service.homeassistant;

import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;
import ru.reik.smarthome.orchestrator.client.HomeAssistantClient;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeAction;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeEntity;
import ru.reik.smarthome.orchestrator.service.CatalogService;

import java.util.HashMap;
import java.util.Map;

@Service
public class HomeAssistantActionService {
    private final HomeAssistantClient homeAssistantClient;
    private final CatalogService catalogService;
    private final HomeAssistantActionValidator actionValidator;

    public HomeAssistantActionService(
            HomeAssistantClient homeAssistantClient,
            CatalogService catalogService,
            HomeAssistantActionValidator actionValidator
    ) {
        this.homeAssistantClient = homeAssistantClient;
        this.catalogService = catalogService;
        this.actionValidator = actionValidator;
    }

    public void execute(HomeAssistantActionPayload payload) {
        SmartHomeEntity entity = catalogService.getEntities().stream()
                .filter(item -> item.entityId().equals(payload.entityId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Устройство отсутствует в каталоге."));

        if ("sensor".equals(entity.domain())) {
            throw new IllegalArgumentException("Датчики доступны только для чтения.");
        }

        SmartHomeAction action = entity.actions().stream()
                .filter(item -> item.code().equals(payload.actionCode()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Действие '%s' недоступно для %s".formatted(payload.actionCode(), payload.entityId())));

        actionValidator.validate(action, payload.parameters());
        checkCurrentState(payload);
        Map<String, Object> requestBody = new HashMap<>();

        if (action.defaultPayload() != null) {
            requestBody.putAll(action.defaultPayload());
        }

        requestBody.putAll(payload.parameters());

        // Устанавливаем последним, чтобы вызывающий код
        // не мог подменить целевую сущность через parameters.
        requestBody.put("entity_id", entity.entityId());

        homeAssistantClient.callService(
                action.haDomain(),
                action.haService(),
                requestBody
        );
    }

    private void checkCurrentState(HomeAssistantActionPayload payload) {
        HomeAssistantState state;
        try {
            state = homeAssistantClient.getState(payload.entityId()).orElseThrow(
                    () -> new IllegalArgumentException("Устройство отсутствует в Home Assistant."));
        } catch (RestClientException exception) {
            throw new IllegalStateException("Не удалось проверить состояние устройства в Home Assistant.", exception);
        }

        String reason = state.actionUnavailableReason();
        if (reason != null) {
            throw new IllegalArgumentException(reason);
        }
        if (payload.brightnessDirection() != 0) {
            Integer current = state.attributes() == null ? null : state.attributes().brightnessPercent();
            Number requested = (Number) payload.parameters().get("brightness_pct");
            if (!"on".equals(state.state()) || current == null
                    || Double.compare(requested.doubleValue(), current) != payload.brightnessDirection()) {
                throw new IllegalArgumentException("Яркость устройства изменилась во время подготовки команды.");
            }
        }
    }
}
