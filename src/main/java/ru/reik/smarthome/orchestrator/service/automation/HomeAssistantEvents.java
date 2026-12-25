package ru.reik.smarthome.orchestrator.service.automation;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import ru.reik.smarthome.orchestrator.config.homeassistant.HomeAssistantProperties;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;
import ru.reik.smarthome.orchestrator.service.homeassistant.LiveStates;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@Profile("postgres")
public final class HomeAssistantEvents {
    private static final Logger log = LoggerFactory.getLogger(HomeAssistantEvents.class);
    private final HomeAssistantProperties ha;
    private final LiveStates states;
    private final AutomationRunner runner;
    private final ObjectMapper json;
    private enum Status {
        PENDING("ожидает подключения к HA"),
        ACTIVE("активно"),
        REJECTED("HA отклонил подписку. Проверь права и триггер."),
        WRONG_ZONE("приостановлено, часовые пояса Рин и HA различаются");

        final String label;

        Status(String label) {
            this.label = label;
        }
    }

    private final Map<Long, Status> statuses = new ConcurrentHashMap<>();
    private final AtomicBoolean reload = new AtomicBoolean();
    private final ExecutorService actions = Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());
    private Thread worker;

    public HomeAssistantEvents(HomeAssistantProperties ha, LiveStates states, AutomationRunner runner, ObjectMapper json) {
        this.ha = ha;
        this.states = states;
        this.runner = runner;
        this.json = json;
    }

    String status(long id) {
        return statuses.getOrDefault(id, Status.PENDING).label;
    }

    void reload() {
        reload.set(true);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        worker = Thread.ofVirtual().name("ha-events").start(this::listen);
    }

    @PreDestroy
    public void stop() {
        if (worker != null) {
            worker.interrupt();
        }
        actions.shutdownNow();
    }

    private void listen() {
        URI endpoint = URI.create(ha.baseUrl().replaceFirst("^http", "ws").replaceFirst("/$", "") + "/api/websocket");
        try (var client = HttpClient.newHttpClient()) {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    var session = new Session();
                    var socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                            .buildAsync(endpoint, session).get();
                    try {
                        session.read(socket);
                    } finally {
                        socket.abort();
                    }
                } catch (ExecutionException | RuntimeException ex) {
                    log.warn("HA event stream unavailable ({}), reconnecting", ex.getClass().getSimpleName());
                } finally {
                    states.reset();
                    statuses.clear();
                }
                Thread.sleep(5000);
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private final class Session implements WebSocket.Listener {
        private static final int CHANGES = 1, CONFIG = 2, SNAPSHOT = 3;
        private final StringBuilder buffer = new StringBuilder();
        private final BlockingQueue<String> frames = new ArrayBlockingQueue<>(2);
        private final Map<Integer, AutomationStore.Entry> subscriptions = new HashMap<>();
        private int sequence = SNAPSHOT;
        private String zone;
        private boolean initialized;
        private long lastPong = System.nanoTime();

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                frames.add(buffer.toString());
                buffer.setLength(0);
            } else {
                socket.request(1);
            }
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            frames.offer("");
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable error) {
            frames.offer("");
        }

        private void send(WebSocket socket, Map<String, ?> message) {
            socket.sendText(json.writeValueAsString(message), true).orTimeout(5, TimeUnit.SECONDS).join();
        }

        void read(WebSocket socket) throws InterruptedException {
            long lastPing = lastPong;
            while (!Thread.currentThread().isInterrupted()) {
                String frame = frames.poll(1, TimeUnit.SECONDS);
                if (frame != null) {
                    if (frame.isEmpty()) {
                        return;
                    }
                    var message = json.readTree(frame);
                    int id = message.path("id").asInt(-1);
                    switch (message.path("type").asString("")) {
                        case "auth_required" -> send(socket, Map.of("type", "auth", "access_token", ha.longLivedToken()));
                        case "auth_invalid" -> throw new IllegalStateException("HA authentication failed");
                        case "auth_ok" -> {
                            send(socket, Map.of("type", "subscribe_events", "event_type", "state_changed", "id", CHANGES));
                            send(socket, Map.of("type", "get_config", "id", CONFIG));
                        }
                        case "result" -> result(socket, id, message);
                        case "event" -> event(id, message.path("event"));
                        case "pong" -> {
                            lastPong = System.nanoTime();
                            states.heartbeat();
                        }
                    }
                    socket.request(1);
                }
                long now = System.nanoTime();
                if (now - lastPong > TimeUnit.SECONDS.toNanos(30)) {
                    return;
                }
                if (initialized && zone != null) {
                    if (reload.getAndSet(false)) {
                        subscribe(socket);
                    }
                    if (now - lastPing > TimeUnit.SECONDS.toNanos(10)) {
                        send(socket, Map.of("type", "ping", "id", ++sequence));
                        lastPing = now;
                    }
                }
            }
        }

        private void result(WebSocket socket, int id, JsonNode message) {
            boolean ok = message.path("success").asBoolean(false);
            if (id <= SNAPSHOT && !ok) {
                throw new IllegalStateException("HA initialization failed");
            }
            switch (id) {
                // Subscribe first so changes after the initial snapshot cannot be missed.
                case CHANGES -> send(socket, Map.of("type", "get_states", "id", SNAPSHOT));
                case CONFIG -> zone = message.at("/result/time_zone").asString("");
                case SNAPSHOT -> {
                    states.initialize(json.treeToValue(message.path("result"), HomeAssistantState[].class));
                    initialized = true;
                    reload();
                }
                default -> {
                    var entry = subscriptions.get(id);
                    if (entry != null) {
                        statuses.put(entry.id(), ok ? Status.ACTIVE : Status.REJECTED);
                    }
                }
            }
        }

        private void subscribe(WebSocket socket) {
            var active = runner.store().list().stream().filter(e -> e.status().equals("ACTIVE")).toList();
            var iterator = subscriptions.entrySet().iterator();
            while (iterator.hasNext()) {
                var old = iterator.next();
                if (active.stream().noneMatch(entry -> entry.id() == old.getValue().id())) {
                    send(socket, Map.of("type", "unsubscribe_events", "id", ++sequence, "subscription", old.getKey()));
                    statuses.remove(old.getValue().id());
                    iterator.remove();
                }
            }
            for (var entry : active) {
                if (subscriptions.values().stream().anyMatch(old -> old.id() == entry.id())) {
                    continue;
                }
                if (entry.rule().at() != null && !runner.settings().timeZone().equals(zone)) {
                    statuses.put(entry.id(), Status.WRONG_ZONE);
                    continue;
                }
                subscriptions.put(++sequence, entry);
                send(socket, Map.of("type", "subscribe_trigger", "trigger", entry.rule().trigger(), "id", sequence));
            }
        }

        private void event(int id, JsonNode event) {
            if (id == CHANGES) {
                var data = event.path("data");
                states.update(data.path("entity_id").asString(), json.treeToValue(data.path("new_state"), HomeAssistantState.class));
                return;
            }
            var entry = subscriptions.get(id);
            if (entry != null && statuses.get(entry.id()) == Status.ACTIVE) {
                actions.execute(() -> {
                    try {
                        runner.run(entry, event.at("/variables/trigger"));
                    } catch (RuntimeException ex) {
                        log.warn("Failed to process rule {} ({})", entry.id(), ex.getClass().getSimpleName());
                    }
                });
            }
        }
    }
}
