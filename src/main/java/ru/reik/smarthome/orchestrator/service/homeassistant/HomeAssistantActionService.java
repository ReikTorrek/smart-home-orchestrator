package ru.reik.smarthome.orchestrator.service.homeassistant;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import ru.reik.smarthome.orchestrator.client.HomeAssistantClient;
import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionResult.Status;
import ru.reik.smarthome.orchestrator.dto.assistant.ActionExecutionResult;
import ru.reik.smarthome.orchestrator.dto.homeassistant.DeviceSnapshot;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeAction;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeEntity;
import ru.reik.smarthome.orchestrator.service.CatalogService;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@Service
public class HomeAssistantActionService {
    private final HomeAssistantClient homeAssistantClient;
    private final CatalogService catalogService;
    private final HomeAssistantActionValidator actionValidator;
    private final MeterRegistry metrics;
    private final LiveStates liveStates;

    public HomeAssistantActionService(
            HomeAssistantClient homeAssistantClient,
            CatalogService catalogService,
            HomeAssistantActionValidator actionValidator,
            MeterRegistry metrics,
            LiveStates liveStates
    ) {
        this.homeAssistantClient = homeAssistantClient;
        this.catalogService = catalogService;
        this.actionValidator = actionValidator;
        this.metrics = metrics;
        this.liveStates = liveStates;
    }

    public ActionExecutionResult execute(HomeAssistantActionPayload payload, Instant deadline) {
        checkDeadline(deadline);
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
        HomeAssistantState before = checkCurrentState(payload);
        Map<String, Object> requestBody = new HashMap<>(action.defaultPayload());
        requestBody.putAll(payload.parameters());

        // Устанавливаем последним, чтобы вызывающий код
        // не мог подменить целевую сущность через parameters.
        requestBody.put("entity_id", entity.entityId());

        DeviceSnapshot initial = "scene".equals(entity.domain()) ? null : DeviceSnapshot.from(before);
        checkDeadline(deadline);
        try {
            homeAssistantClient.callService(action.haDomain(), action.haService(), requestBody);
        } catch (HttpClientErrorException exception) {
            return new ActionExecutionResult(payload, Status.REJECTED, "Команду отклонили.", initial, null);
        } catch (RestClientException exception) {
            return new ActionExecutionResult(payload, Status.UNKNOWN,
                    "Результат команды неизвестен. Home Assistant не подтвердил приём.", initial, null);
        }
        if (initial == null || !Instant.now().isBefore(deadline)) {
            return new ActionExecutionResult(payload, Status.ACCEPTED, null, initial, null);
        }
        return metrics.timer("assistant.stage", "stage", "verification").record(() -> verify(payload, initial));
    }

    private void checkDeadline(Instant deadline) {
        if (!Instant.now().isBefore(deadline)) {
            throw new IllegalStateException("Время запроса истекло. Команда не отправлена.");
        }
    }

    private ActionExecutionResult verify(HomeAssistantActionPayload payload, DeviceSnapshot before) {
        try {
            HomeAssistantState after = homeAssistantClient.getState(payload.entityId()).orElse(null);
            if (after == null || after.actionUnavailableReason() != null
                    || (before.lastUpdated() != null && after.lastUpdated() != null
                    && after.lastUpdated().isBefore(before.lastUpdated()))) {
                return new ActionExecutionResult(payload, Status.UNCONFIRMED, null, before, null);
            }
            Status status = matches(payload, before, after) ? Status.VERIFIED : Status.UNCONFIRMED;
            return new ActionExecutionResult(payload, status, null, before, DeviceSnapshot.from(after));
        } catch (RuntimeException exception) {
            // HA already acknowledged the write. A failed read must never trigger a retry.
            return new ActionExecutionResult(payload, Status.UNCONFIRMED, null, before, null);
        }
    }

    public ActionExecutionResult confirmFromEvents(ActionExecutionResult result, Instant until) {
        if (result.after() == null || result.after().lastUpdated() == null) {
            return result;
        }
        return liveStates.await(result.payload().entityId(), until, state ->
                        state.lastUpdated() != null && state.lastUpdated().isAfter(result.after().lastUpdated())
                                && state.actionUnavailableReason() == null && matches(result.payload(), result.before(), state))
                .map(state -> new ActionExecutionResult(result.payload(), Status.VERIFIED, null,
                        result.before(), DeviceSnapshot.from(state)))
                .orElse(result);
    }

    private boolean matches(HomeAssistantActionPayload payload, DeviceSnapshot before, HomeAssistantState after) {
        boolean on = "on".equals(after.state());
        boolean off = "off".equals(after.state());
        var attributes = after.attributes();
        var parameters = payload.parameters();
        Number brightness = (Number) parameters.get("brightness_pct");
        boolean brightnessMatches = brightness != null && attributes != null && attributes.brightnessPercent() != null
                && Math.round(brightness.doubleValue()) == attributes.brightnessPercent();
        return switch (payload.actionCode()) {
            case "turn_on" -> on;
            case "turn_off" -> off;
            case "toggle" -> on && "off".equals(before.state()) || off && "on".equals(before.state());
            case "set_brightness" -> brightness.doubleValue() == 0 ? off : on && brightnessMatches;
            case "set_color" -> on && attributes != null && parameters.get("rgb_color").equals(attributes.rgbColor())
                    && (brightness == null || brightnessMatches);
            case "set_effect" -> on && attributes != null && parameters.get("effect").equals(attributes.effect());
            default -> false;
        };
    }

    private HomeAssistantState checkCurrentState(HomeAssistantActionPayload payload) {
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
        return state;
    }
}
