package ru.reik.smarthome.orchestrator.service.homeassistant;

import org.springframework.stereotype.Component;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

@Component
public final class LiveStates {
    private final Map<String, HomeAssistantState> states = new HashMap<>();
    private boolean ready;
    private long heartbeat;

    public synchronized void reset() {
        ready = false;
        states.clear();
        notifyAll();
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
        notifyAll();
    }

    public synchronized Optional<Map<String, HomeAssistantState>> current() {
        return isFresh() ? Optional.of(Map.copyOf(states)) : Optional.empty();
    }

    synchronized Optional<HomeAssistantState> await(String id, Instant until, Predicate<HomeAssistantState> matches) {
        while (isFresh()) {
            var state = states.get(id);
            if (state != null && matches.test(state)) {
                return Optional.of(state);
            }
            long remaining = Duration.between(Instant.now(), until).toMillis();
            if (remaining <= 0) {
                break;
            }
            try {
                wait(remaining);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return Optional.empty();
    }

    private boolean isFresh() {
        return ready && System.nanoTime() - heartbeat < Duration.ofSeconds(30).toNanos();
    }
}
