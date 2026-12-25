package ru.reik.smarthome.orchestrator.service.homeassistant;

import org.springframework.stereotype.Component;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

@Component
public final class LiveStates {
    private final Map<String, HomeAssistantState> states = new HashMap<>();
    private boolean ready;
    private long heartbeat;

    public synchronized void reset() {
        ready = false;
        states.clear();
    }

    public synchronized void initialize(HomeAssistantState[] snapshot) {
        reset();
        for (var state : snapshot) {
            states.put(state.entityId(), state);
        }
        ready = true;
        heartbeat();
    }

    public synchronized void heartbeat() {
        heartbeat = System.nanoTime();
    }

    public synchronized void update(String id, HomeAssistantState next) {
        if (!ready) {
            return;
        }
        var previous = states.get(id);
        if (next == null) {
            states.remove(id);
        } else if (id.equals(next.entityId()) && (previous == null || previous.lastUpdated() == null
                || next.lastUpdated() != null && next.lastUpdated().isAfter(previous.lastUpdated()))) {
            states.put(id, next);
        }
    }

    public synchronized Optional<Map<String, HomeAssistantState>> current() {
        return ready && System.nanoTime() - heartbeat < Duration.ofSeconds(30).toNanos()
                ? Optional.of(Map.copyOf(states)) : Optional.empty();
    }
}
