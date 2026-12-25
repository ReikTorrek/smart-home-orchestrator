package ru.reik.smarthome.orchestrator.dto.homeassistant;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.OffsetDateTime;
import java.util.List;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record DeviceSnapshot(String state, OffsetDateTime lastUpdated, Integer brightnessPct, String colorMode,
                             List<Integer> rgbColor, Integer colorTempKelvin, String effect) {
    public static DeviceSnapshot from(HomeAssistantState state) {
        var attributes = state.attributes();
        if (attributes == null || !state.entityId().startsWith("light.")) {
            return new DeviceSnapshot(state.state(), state.lastUpdated(), null, null, null, null, null);
        }
        return new DeviceSnapshot(state.state(), state.lastUpdated(), attributes.brightnessPercent(),
                attributes.colorMode(), attributes.rgbColor(), attributes.colorTempKelvin(), attributes.effect());
    }
}
