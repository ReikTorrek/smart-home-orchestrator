package ru.reik.smarthome.orchestrator.service.assistant;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClientException;
import ru.reik.smarthome.orchestrator.client.HomeAssistantClient;
import ru.reik.smarthome.orchestrator.client.TelegramClient;
import ru.reik.smarthome.orchestrator.client.llm.LlmClient;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantApiProperties;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantContextProperties;
import ru.reik.smarthome.orchestrator.config.homeassistant.HomeAssistantDiscoveryProperties;
import ru.reik.smarthome.orchestrator.controller.AssistantController;
import ru.reik.smarthome.orchestrator.controller.AliceWebhookController;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantClientType;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantRoomMetadata;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;
import ru.reik.smarthome.orchestrator.dto.llm.LlmMessage;
import ru.reik.smarthome.orchestrator.security.AssistantApiTokenFilter;
import ru.reik.smarthome.orchestrator.service.CatalogService;
import ru.reik.smarthome.orchestrator.service.assistant.client.*;
import ru.reik.smarthome.orchestrator.service.homeassistant.*;
import ru.reik.smarthome.orchestrator.service.llm.*;
import ru.reik.smarthome.orchestrator.service.llm.context.InMemoryLlmConversationStore;
import ru.reik.smarthome.orchestrator.service.telegram.CommandService;
import ru.reik.smarthome.orchestrator.service.telegram.TelegramAccessService;
import ru.reik.smarthome.orchestrator.service.telegram.TelegramPollingService;
import ru.reik.smarthome.orchestrator.service.telegram.TelegramTextService;
import ru.reik.smarthome.orchestrator.service.telegram.TelegramVoiceService;
import ru.reik.smarthome.orchestrator.service.voice.VoiceService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AssistantRoomContextTest {
    private static final String BED = "light.one";
    private static final String KITCHEN = "light.two";
    private static final String KITCHEN_CEILING = "light.three";
    private static final String VOICE_URL = "/api/v1/assistant";

    private final JsonMapper json = JsonMapper.builder().build();
    private final HomeAssistantClient ha = mock(HomeAssistantClient.class);
    private final LlmClient llm = mock(LlmClient.class);
    private final AssistantContextProperties settings = new Binder(new MapConfigurationPropertySource(Map.of(
            "assistant.context.time-zone", "Europe/Moscow",
            "assistant.context.client-rooms[bed-terminal]", "bedroom",
            "assistant.context.entity-overrides[light.one].aliases[0]", "лента за монитором",
            "assistant.context.entity-overrides[light.three].room", "Кухня",
            "assistant.context.entity-overrides[light.three].aliases[0]", "верхний свет"
    ))).bind("assistant.context", AssistantContextProperties.class).get();
    private final HomeAssistantState bedroom = state(BED, "on", "Подсветка", 102);
    private final HomeAssistantState kitchen = state(KITCHEN, "on", "Лента", 51);
    private CatalogService catalog;
    private AssistantOrchestratorService orchestrator;
    private MockMvc voice;

    @BeforeEach
    void setUp() throws Exception {
        var yaml = new YamlPropertySourceLoader().load("test", new ClassPathResource("application.yaml"));
        var discovery = new Binder(ConfigurationPropertySources.from(yaml))
                .bind("home-assistant-discovery", HomeAssistantDiscoveryProperties.class).get();
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen));
        when(ha.getState(BED)).thenReturn(Optional.of(bedroom));
        when(ha.getState(KITCHEN)).thenReturn(Optional.of(kitchen));
        when(ha.getRoomMetadata()).thenReturn(new HomeAssistantRoomMetadata(
                Map.of("bedroom", "Спальня", "kitchen", "Кухня"),
                Map.of(BED, new HomeAssistantRoomMetadata.Entity("bedroom", "Лента"),
                        KITCHEN, new HomeAssistantRoomMetadata.Entity("kitchen", "Светильник"))));
        catalog = new CatalogService(ha, new HomeAssistantEntityMapper(discovery,
                new HomeAssistantCapabilityResolver(), new HomeAssistantAttributeValueResolver()), discovery, settings);
        catalog.refresh();
        var history = new InMemoryLlmConversationStore();
        var validator = new HomeAssistantActionValidator();
        var planner = new LlmPlanningService(llm, new LlmPromptFactory(json), new LlmPlanMapper(validator), json,
                new LlmContextService(catalog, ha, new LlmCandidateSelector(settings)),
                new LlmEnvironmentContextService(settings), history);
        orchestrator = new AssistantOrchestratorService(
                new AssistantActionExecutor(new HomeAssistantActionService(ha, catalog, validator)),
                new AssistantRequestHandlerRegistry(List.of(new VoiceAssistantRequestHandler(new VoiceService(planner)),
                        new TelegramAssistantRequestHandler(new CommandService(catalog, json, planner)))),
                new LlmExecutionResultMapper(), history);
        voice = MockMvcBuilders.standaloneSetup(new AssistantController(orchestrator),
                        new AliceWebhookController(orchestrator, "test-secret", "test-skill"))
                .addFilters(new AssistantApiTokenFilter(new AssistantApiProperties("test-token"))).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Включи ленту", "Включи ленту и всё", "Включи ленту на кухне", "Включи ленту за монитором"})
    void picksTheRoomAndKeepsTheVoiceHttpContract(String command) throws Exception {
        String target = command.contains("кухне") ? KITCHEN : BED;
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            JsonNode candidates = candidates(call.getArgument(0));
            assertThat(ids(candidates)).containsExactly(target);
            assertThat(candidates.get(0).path("room").asString()).isEqualTo(target.equals(BED) ? "Спальня" : "Кухня");
            return plan(step(target, "turn_on", "{}"));
        });

        voice.perform(post(VOICE_URL).header("Authorization", "Bearer test-token")
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                                Map.of("text", command, "conversationId", "dialog", "clientId", "bed-terminal"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.text").value("Home Assistant принял команду."));
        verify(ha).callService("light", "turn_on", Map.of("entity_id", target));
        verify(ha, times(1)).callService(anyString(), anyString(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"сделай её чуть темнее", "сделай её чуть темнее, не меняй цвет", "сделай ленту ещё чуть темнее"})
    void followUpUsesFreshBrightnessOnTheLastTargetAndLeavesColorAlone(String followUp) {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(KITCHEN, "turn_on", "{}")));
        handle("Включи ленту на кухне", "bed-terminal");
        HomeAssistantState brighterKitchen = state(KITCHEN, "on", "Лента", 153);
        when(ha.getStates()).thenReturn(List.of(bedroom, brighterKitchen));
        when(ha.getState(KITCHEN)).thenReturn(Optional.of(brighterKitchen));
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            JsonNode candidates = candidates(call.getArgument(0));
            assertThat(ids(candidates)).containsExactly(KITCHEN);
            assertThat(candidates.get(0).path("currentValues").path("brightness_pct").asInt()).isEqualTo(60);
            assertThat(candidates.get(0).path("actions").valueStream().map(n -> n.path("code").asString()).toList())
                    .containsExactly("set_brightness");
            return plan(step(KITCHEN, "set_brightness", "{\"brightness_pct\":52}"));
        });

        handle(followUp, "bed-terminal");

        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN, "brightness_pct", 52));
        verify(ha, times(2)).callService(anyString(), anyString(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Выключи свет по всему дому", "Выключи весь свет в доме"})
    void wholeHouseIncludesBothRooms(String command) {
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            assertThat(ids(candidates(call.getArgument(0)))).containsExactly(BED, KITCHEN);
            return plan(step(BED, "turn_off", "{}") + "," + step(KITCHEN, "turn_off", "{}"));
        });
        assertThat(handle(command, "bed-terminal")).contains("Home Assistant принял команд: 2");
        verify(ha).callService("light", "turn_off", Map.of("entity_id", BED));
        verify(ha).callService("light", "turn_off", Map.of("entity_id", KITCHEN));
    }

    @Test
    void equalTargetsAskOneQuestionThenUseTheNamedRoom() {
        HomeAssistantState ceiling = state(KITCHEN_CEILING, "on", "Потолочный", 179);
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen, ceiling));
        catalog.refresh();
        assertThat(catalog.getEntities().getLast().room()).isEqualTo("Кухня");
        assertThat(handle("Включи ленту", "unknown-terminal")).contains("Спальня", "Кухня").endsWith("?");
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());

        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            assertThat(ids(candidates(call.getArgument(0)))).containsExactly(KITCHEN);
            return plan(step(KITCHEN, "turn_on", "{}"));
        });
        handle("На кухне", "unknown-terminal");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN));
    }

    @Test
    void anUnrecognizedExplicitRoomDoesNotFallBackToTheTerminal() {
        assertThat(handle("Включи ленту в гараже", "bed-terminal")).endsWith("?");
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void doesNotBrightenWhenFreshStateHasChangedDuringPlanning() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(KITCHEN, "turn_on", "{}")));
        handle("Включи ленту на кухне", "bed-terminal");
        when(ha.getStates()).thenReturn(List.of(bedroom, state(KITCHEN, "on", "Лента", 153)));
        when(ha.getState(KITCHEN)).thenReturn(Optional.of(state(KITCHEN, "on", "Лента", 76)));
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(KITCHEN, "set_brightness", "{\"brightness_pct\":52}")));

        assertThat(handle("Сделай её чуть темнее", "bed-terminal")).contains("Яркость устройства изменилась");
        verify(ha, times(1)).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void unavailableMetadataLeavesBasicCatalogUsableForUnknownTerminal() {
        when(ha.getRoomMetadata()).thenThrow(new RestClientException("Metadata unavailable"));
        catalog.refresh();
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            assertThat(ids(candidates(call.getArgument(0)))).containsExactly(BED);
            assertThat(candidates(call.getArgument(0)).get(0).path("room").isString()).isFalse();
            return plan(step(BED, "turn_on", "{}"));
        });
        assertThat(handle("Включи ленту за монитором", "unknown-terminal")).isEqualTo("Home Assistant принял команду.");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", BED));
    }

    @Test
    void rejectsAnyPlanTargetOutsideTheCurrentCandidateList() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "turn_on", "{}") + "," + step(KITCHEN, "turn_on", "{}")));
        assertThat(handle("Включи ленту", "bed-terminal")).contains("некорректный план");
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"unavailable", "unknown", "missing"})
    void neverSubstitutesAnotherRoomForAnUnusableDevice(String state) {
        when(ha.getStates()).thenReturn(state.equals("missing") ? List.of(kitchen)
                : List.of(state(BED, state, "Подсветка", 102), kitchen));
        String expected = switch (state) {
            case "unavailable" -> "недоступно";
            case "unknown" -> "неизвестно";
            default -> "отсутствует";
        };
        assertThat(handle("Включи ленту в спальне", "bed-terminal")).contains(expected);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void directTelegramCommandUsesCatalogAndChecksStateBeforeSending() {
        when(ha.getState(BED)).thenReturn(Optional.empty());
        var reply = orchestrator.handle(new AssistantRequest(AssistantClientType.TELEGRAM, "chat", "/ha_do light.one turn_on", null));
        assertThat(reply.answer()).contains("Устройство отсутствует в Home Assistant");
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ha", "model", "json"})
    void planningErrorIsReportedInEachChannel(String failure) throws Exception {
        String expected = switch (failure) {
            case "ha" -> {
                when(ha.getStates()).thenThrow(new RestClientException("Unavailable"));
                yield "Не удалось получить данные из Home Assistant.";
            }
            case "model" -> {
                when(llm.chat(anyList(), eq(0))).thenThrow(new IllegalStateException("Unavailable"));
                yield "Не удалось получить ответ от модели.";
            }
            default -> {
                when(llm.chat(anyList(), eq(0))).thenReturn("{\"answer\":\"Всё выключено\"}");
                yield "Модель вернула некорректный план.";
            }
        };
        String command = "Включи ленту на кухне";
        voice.perform(post(VOICE_URL).header("Authorization", "Bearer test-token")
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(
                                Map.of("text", command, "conversationId", "dialog", "clientId", "bed-terminal"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.text").value(expected));
        voice.perform(post("/api/v1/alice-webhook/test-secret").contentType(MediaType.APPLICATION_JSON).content("""
                {"version":"1.0", "session":{"session_id":"fixture", "skill_id":"test-skill", "message_id":0},
                 "request":{"type":"SimpleUtterance", "command":"%s"}}
                """.formatted(command)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.response.text").value(expected));
        TelegramClient telegram = pollTelegram(Map.of("text", command));
        verify(telegram).sendMessage(1L, expected);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void emptyTelegramTranscriptionDoesNotStartPlanning() {
        TelegramClient telegram = pollTelegram(Map.of("voice", Map.of()));
        verify(telegram).sendMessage(1L, "Не удалось распознать речь в голосовом сообщении.");
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    private TelegramClient pollTelegram(Map<String, Object> input) {
        var telegram = mock(TelegramClient.class);
        var access = mock(TelegramAccessService.class);
        var stt = mock(TelegramVoiceService.class);
        when(access.isOwner("1", "1")).thenReturn(true);
        var message = new java.util.HashMap<>(input);
        message.put("chat", Map.of("id", 1));
        message.put("from", Map.of("id", 1));
        when(telegram.getUpdates(0)).thenReturn(List.of(Map.of("update_id", 1, "message", message)));
        when(stt.handleMessage(anyMap())).thenReturn("");
        new TelegramPollingService(telegram, orchestrator, access, stt, new TelegramTextService()).poll();
        return telegram;
    }

    private String handle(String command, String clientId) {
        return orchestrator.handle(new AssistantRequest(AssistantClientType.AUDIO, "dialog", command, clientId)).answer();
    }

    private HomeAssistantState state(String id, String state, String name, int brightness) {
        return json.readValue("""
                {"entity_id":"%s","state":"%s","attributes":{"friendly_name":"%s",
                 "brightness":%d,"supported_color_modes":["rgb"],"rgb_color":[128,50,12]}}
                """.formatted(id, state, name, brightness), HomeAssistantState.class);
    }

    private JsonNode candidates(List<LlmMessage> messages) {
        return json.readTree(messages.getLast().content()).path("entities");
    }

    private List<String> ids(JsonNode candidates) {
        return candidates.valueStream().map(node -> node.path("entityId").asString()).toList();
    }

    private String plan(String actions) {
        return "{\"answer\":\"Готово\",\"actions\":[" + actions + "]}";
    }

    private String step(String entity, String action, String parameters) {
        return "{\"entityId\":\"%s\",\"actionCode\":\"%s\",\"parameters\":%s}".formatted(entity, action, parameters);
    }
}
