package ru.reik.smarthome.orchestrator.service.assistant;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
import org.springframework.web.client.ResourceAccessException;
import ru.reik.smarthome.orchestrator.client.HomeAssistantClient;
import ru.reik.smarthome.orchestrator.client.TelegramClient;
import ru.reik.smarthome.orchestrator.client.llm.LlmClient;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantApiProperties;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantContextProperties;
import ru.reik.smarthome.orchestrator.config.assistant.MemoryBindings;
import ru.reik.smarthome.orchestrator.config.homeassistant.HomeAssistantDiscoveryProperties;
import ru.reik.smarthome.orchestrator.controller.AssistantController;
import ru.reik.smarthome.orchestrator.controller.AliceWebhookController;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantClientType;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantRoomMetadata;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantState;
import ru.reik.smarthome.orchestrator.dto.llm.LlmMessage;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationKey;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationTurn;
import ru.reik.smarthome.orchestrator.security.AssistantApiTokenFilter;
import ru.reik.smarthome.orchestrator.service.CatalogService;
import ru.reik.smarthome.orchestrator.service.assistant.client.*;
import ru.reik.smarthome.orchestrator.service.homeassistant.*;
import ru.reik.smarthome.orchestrator.service.llm.*;
import ru.reik.smarthome.orchestrator.service.llm.context.InMemoryLlmConversationStore;
import ru.reik.smarthome.orchestrator.service.llm.context.UserFactStore;
import ru.reik.smarthome.orchestrator.service.telegram.CommandService;
import ru.reik.smarthome.orchestrator.service.telegram.TelegramAccessService;
import ru.reik.smarthome.orchestrator.service.telegram.TelegramPollingService;
import ru.reik.smarthome.orchestrator.service.telegram.TelegramTextService;
import ru.reik.smarthome.orchestrator.service.telegram.TelegramVoiceService;
import ru.reik.smarthome.orchestrator.service.voice.VoiceService;
import ru.reik.smarthome.orchestrator.service.homeassistant.LiveStates;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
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
    private final UserFactStore memory = mock(UserFactStore.class);
    private final InMemoryLlmConversationStore history = new InMemoryLlmConversationStore();
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final LiveStates liveStates = new LiveStates();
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

    @ParameterizedTest
    @ValueSource(strings = {"/rule confirm 1", "Включай ленту каждый день в 08:15",
            "Когда включат свет на кухне, включи ленту в спальне",
            "Включи ленту, когда дверь откроется", "Включи свет через пять минут",
            "Включай свет в 7 утра", "Выключи свет завтра вечером"})
    void automationRequestsNeverBecomeImmediateVoiceActions(String command) {
        assertThat(handle(command, "bed-terminal")).contains("Telegram");
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @BeforeEach
    void setUp() throws Exception {
        when(memory.get(anyString())).thenReturn(UserFactStore.Facts.EMPTY);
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
        var validator = new HomeAssistantActionValidator();
        var planner = new LlmPlanningService(llm, new LlmPromptFactory(json), new LlmPlanMapper(validator), json,
                new LlmContextService(catalog, ha, new LlmCandidateSelector(settings), liveStates),
                new LlmEnvironmentContextService(settings), history, metrics, Optional.of(memory), Optional.empty());
        orchestrator = new AssistantOrchestratorService(
                new AssistantActionExecutor(new HomeAssistantActionService(ha, catalog, validator, metrics, liveStates)),
                new AssistantRequestHandlerRegistry(List.of(new VoiceAssistantRequestHandler(new VoiceService(planner)),
                        new TelegramAssistantRequestHandler(new CommandService(catalog, json, planner, Optional.of(memory))))),
                new LlmExecutionResultMapper(), history, metrics);
        var bindings = new MemoryBindings("1", "owner-token", "bound");
        voice = MockMvcBuilders.standaloneSetup(new AssistantController(orchestrator),
                        new AliceWebhookController(orchestrator, "test-secret", "test-skill", bindings))
                .addFilters(new AssistantApiTokenFilter(new AssistantApiProperties("test-token"), bindings)).build();
    }

    @Test
    void planningUsesLiveChangesAndFallsBackToRestAfterDisconnect() {
        liveStates.initialize(new HomeAssistantState[]{bedroom, kitchen});
        var now = java.time.OffsetDateTime.now();
        liveStates.update(KITCHEN, new HomeAssistantState(KITCHEN, "off", kitchen.attributes(), now, now));
        liveStates.update(KITCHEN, new HomeAssistantState(KITCHEN, "on", kitchen.attributes(), now, now.minusSeconds(1)));
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            var candidate = candidates(call.getArgument(0)).get(0);
            return "{\"type\":\"READ\",\"answer\":\"" + candidate.path("state").asString() + "\",\"actions\":[]}";
        });
        clearInvocations(ha);
        assertThat(handle("Включи ленту на кухне", "bed-terminal")).isEqualTo("off");
        verify(ha, never()).getStates();
        liveStates.update(KITCHEN, null);
        assertThat(liveStates.current().orElseThrow()).doesNotContainKey(KITCHEN);
        liveStates.reset();
        assertThat(handle("Включи ленту на кухне", "bed-terminal")).isEqualTo("on");
        verify(ha).getStates();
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
                .andExpect(status().isOk()).andExpect(jsonPath("$.text").value("Готово"));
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
            List<LlmMessage> messages = call.getArgument(0);
            assertThat(previousCommands(messages)).containsExactly("Включи ленту на кухне");
            var target = candidates(messages).valueStream().filter(n -> KITCHEN.equals(n.path("entityId").asString()))
                    .findFirst().orElseThrow();
            assertThat(target.path("currentValues").path("brightness_pct").asInt()).isEqualTo(60);
            assertThat(target.path("actions").valueStream().map(n -> n.path("code").asString()).toList())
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
        assertThat(handle(command, "bed-terminal")).contains("пока не вижу").doesNotContain("Готово");
        verify(ha).callService("light", "turn_off", Map.of("entity_id", BED));
        verify(ha).callService("light", "turn_off", Map.of("entity_id", KITCHEN));
    }

    @Test
    void telegramKeepsRinsReplyOnlyWhenTheLightingReallyMatches() {
        String reply = "Свет приглушила. А теперь и ты сбавь обороты.";
        when(llm.chat(anyList(), eq(0))).thenReturn(
                plan(step(BED, "set_brightness", "{\"brightness_pct\":20}")).replace("Готово", reply));
        when(ha.getState(BED)).thenReturn(Optional.of(bedroom))
                .thenReturn(Optional.of(state(BED, "on", "Подсветка", 51)));

        assertThat(privateCommand("Включи свет для отдыха")).isEqualTo(reply);
        assertThat(history.get(new LlmConversationKey(AssistantClientType.TELEGRAM, "1", "1"))
                .getLast().assistantResponse().answer()).isEqualTo(reply);
        verify(llm).chat(anyList(), eq(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Другой тоже", "Тогда пусть и у дивана будет темно"})
    void telegramUnderstandsAnotherLightInTheContextOfTheLastOperation(String followUp) {
        var first = state(KITCHEN, "off", "Торшер", 0);
        var second = state(KITCHEN_CEILING, "off", "Лента у телевизора", 0);
        var firstDim = state(KITCHEN, "on", "Торшер", 51);
        var secondDim = state(KITCHEN_CEILING, "on", "Лента у телевизора", 51);
        when(ha.getStates()).thenReturn(List.of(bedroom, first, second));
        catalog.refresh();
        when(ha.getState(KITCHEN)).thenReturn(Optional.of(first)).thenReturn(Optional.of(firstDim))
                .thenReturn(Optional.of(firstDim)).thenReturn(Optional.of(first));
        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(second)).thenReturn(Optional.of(secondDim))
                .thenReturn(Optional.of(secondDim)).thenReturn(Optional.of(second));
        when(llm.chat(anyList(), eq(0)))
                .thenReturn(plan(step(KITCHEN, "set_brightness", "{\"brightness_pct\":20}")))
                .thenAnswer(call -> {
                    List<LlmMessage> messages = call.getArgument(0);
                    assertThat(previousCommands(messages)).contains("Включи свет для отдыха");
                    assertThat(ids(candidates(messages))).contains(KITCHEN_CEILING);
                    return plan(step(KITCHEN_CEILING, "set_brightness", "{\"brightness_pct\":20}"));
                }).thenAnswer(call -> {
                    List<LlmMessage> messages = call.getArgument(0);
                    assertThat(followUp).isEqualTo("Тогда пусть и у дивана будет темно");
                    assertThat(previousCommands(messages)).containsExactly("Включи свет для отдыха",
                            "Добавь ещё какой-нибудь тихий свет", "Выключи свет");
                    var last = json.readTree(messages.getLast().content()).at("/history/2");
                    assertThat(last.at("/executionResult/actions/0/actionCode").asString()).isEqualTo("turn_off");
                    assertThat(last.at("/executionResult/actions/0/entityId").asString()).isEqualTo(KITCHEN_CEILING);
                    assertThat(ids(candidates(messages))).contains(KITCHEN, KITCHEN_CEILING, BED);
                    return plan(step(KITCHEN, "turn_off", "{}")).replace("Готово", "Торшер тоже погасила.");
                });
        privateCommand("Включи свет для отдыха");
        when(ha.getStates()).thenReturn(List.of(bedroom, firstDim, second));
        privateCommand("Добавь ещё какой-нибудь тихий свет");
        when(ha.getStates()).thenReturn(List.of(bedroom, firstDim, secondDim));
        assertThat(privateCommand("Выключи свет")).contains("Погасила").doesNotContain("Лента у телевизора");
        when(ha.getStates()).thenReturn(List.of(bedroom, firstDim, second));
        assertThat(privateCommand(followUp)).containsIgnoringCase("погасила").doesNotContain("?");
        var order = inOrder(ha);
        order.verify(ha).callService("light", "turn_off", Map.of("entity_id", KITCHEN_CEILING));
        order.verify(ha).callService("light", "turn_off", Map.of("entity_id", KITCHEN));
        verify(ha, times(4)).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void carryingOverSwitchOffCannotChangeBrightnessOrTouchAnUnrelatedLamp() {
        var spots = state(KITCHEN_CEILING, "on", "Споты", 51);
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen, spots));
        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(spots))
                .thenReturn(Optional.of(state(KITCHEN_CEILING, "off", "Споты", 0)));
        catalog.refresh();
        when(llm.chat(anyList(), eq(0)))
                .thenReturn(plan(step(KITCHEN, "turn_on", "{}")))
                .thenReturn(plan(step(KITCHEN_CEILING, "turn_off", "{}")))
                .thenReturn(plan(step(KITCHEN, "set_brightness", "{\"brightness_pct\":30}")))
                .thenReturn(plan(step(BED, "turn_off", "{}")));
        privateCommand("Включи ленту на кухне");
        privateCommand("Погаси споты");
        assertThat(privateCommand("Другой тоже")).contains("Ничего не меняла");
        assertThat(privateCommand("А вторую тоже")).contains("Ничего не меняла");
        verify(ha, times(2)).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void theOnlyOtherLitLampCanBeIdentifiedEvenIfRinDidNotTurnItOn() {
        when(llm.chat(anyList(), eq(0)))
                .thenReturn(plan(step(KITCHEN, "turn_off", "{}")))
                .thenReturn(plan(step(BED, "turn_off", "{}")));
        var off = state(KITCHEN, "off", "Лента", 0);
        when(ha.getState(KITCHEN)).thenReturn(Optional.of(kitchen)).thenReturn(Optional.of(off));
        privateCommand("Погаси ленту на кухне");
        when(ha.getStates()).thenReturn(List.of(bedroom, off));
        privateCommand("И другую тоже");
        verify(ha).callService("light", "turn_off", Map.of("entity_id", BED));
    }

    @Test
    void aCorrectionReachesTheModelWithTheCurrentLightsAndPreviousAction() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "set_brightness", "{\"brightness_pct\":40}")))
                .thenAnswer(call -> {
                    List<LlmMessage> messages = call.getArgument(0);
                    assertThat(previousCommands(messages)).contains("Приглуши подсветку в спальне");
                    assertThat(ids(candidates(messages))).containsExactly(BED, KITCHEN);
                    assertThat(candidates(messages).get(1).at("/currentValues/brightness_pct").asInt()).isEqualTo(20);
                    return "{\"type\":\"CLARIFICATION\",\"answer\":\"Ты про ленту на кухне?\",\"actions\":[]}";
                });
        privateCommand("Приглуши подсветку в спальне");
        assertThat(privateCommand("Нет, ты не приглушила другой свет")).isEqualTo("Ты про ленту на кухне?");
        verify(ha, times(1)).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void aPlaceToReadIsNotRequiredToBeAnExactRoomOrLampName() {
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen, state(KITCHEN_CEILING, "off", "Торшер у дивана", 0)));
        catalog.refresh();
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            assertThat(ids(candidates(call.getArgument(0)))).contains(KITCHEN_CEILING);
            return plan(step(KITCHEN_CEILING, "set_brightness", "{\"brightness_pct\":35}"));
        });
        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(state(KITCHEN_CEILING, "off", "Торшер у дивана", 0)));

        privateCommand("Хочу почитать на диване");

        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN_CEILING, "brightness_pct", 35));
    }

    @Test
    void aNamedLightMayBeAnExceptionOrSomethingToReplace() {
        var spots = state(KITCHEN_CEILING, "on", "Верхний свет", 255);
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen, spots));
        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(spots));
        catalog.refresh();
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            assertThat(ids(candidates(call.getArgument(0)))).contains(KITCHEN_CEILING, KITCHEN);
            return plan(step(KITCHEN_CEILING, "turn_off", "{}") + ","
                    + step(KITCHEN, "set_brightness", "{\"brightness_pct\":15}"));
        });

        privateCommand("Давай без верхнего света, оставь что-нибудь мягкое");

        verify(ha).callService("light", "turn_off", Map.of("entity_id", KITCHEN_CEILING));
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN, "brightness_pct", 15));
        verify(ha, times(2)).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void askingForSomethingInsteadOfThePreviousLightKeepsAlternatives() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "turn_on", "{}")))
                .thenAnswer(call -> {
                    List<LlmMessage> messages = call.getArgument(0);
                    assertThat(previousCommands(messages)).contains("Сделай уютно");
                    assertThat(ids(candidates(messages))).contains(BED, KITCHEN);
                    return plan(step(BED, "turn_off", "{}") + "," + step(KITCHEN, "turn_on", "{}"));
                });
        privateCommand("Сделай уютно");
        privateCommand("Она бьёт в глаза, замени её чем-нибудь помягче");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN));
    }

    @Test
    void modelCanRequestAnExplicitBrightnessWhileTurningOnADimmableLight() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(KITCHEN, "turn_on", "{\"brightness_pct\":20}")));
        privateCommand("Сделай мягкое освещение для отдыха");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN, "brightness_pct", 20));
        var result = history.get(new LlmConversationKey(AssistantClientType.TELEGRAM, "1", "1")).getLast().executionResult();
        assertThat(result.actions().getFirst().actionCode()).isEqualTo("set_brightness");
    }

    @Test
    void invalidBrightnessOrUnsupportedTargetCannotBeSmuggledIntoTurnOn() {
        var socket = state("switch.socket", "off", "Розетка", 0);
        when(ha.getStates()).thenReturn(List.of(kitchen, socket));
        catalog.refresh();
        when(llm.chat(anyList(), eq(0))).thenReturn(
                plan(step(KITCHEN, "turn_on", "{\"brightness_pct\":101}")),
                plan(step(KITCHEN, "turn_on", "{\"brightness_pct\":0}")),
                plan(step(KITCHEN, "turn_on", "{\"brightness_pct\":20,\"extra\":1}")),
                plan(step(socket.entityId(), "turn_on", "{\"brightness_pct\":20}")));
        for (int i = 0; i < 4; i++) {
            assertThat(privateCommand("Сделай поуютнее")).contains("Ничего не меняла");
        }
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void aShortConversationDoesNotEraseWhichLightRinJustChose() {
        when(llm.chat(anyList(), eq(0))).thenReturn(
                plan(step(KITCHEN, "set_brightness", "{\"brightness_pct\":20}")),
                "{\"type\":\"READ\",\"answer\":\"Пожалуйста.\",\"actions\":[]}");
        privateCommand("Сделай поуютнее");
        privateCommand("Спасибо");
        privateCommand("Выключи свет");
        verify(ha).callService("light", "turn_off", Map.of("entity_id", KITCHEN));
        verify(ha, never()).callService("light", "turn_off", Map.of("entity_id", BED));
    }

    @Test
    void onlyOneLightIsOnSoThereIsNoNeedToAskWhichOne() {
        when(ha.getStates()).thenReturn(List.of(bedroom, state(KITCHEN, "off", "Лента", 0)));
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            assertThat(ids(candidates(call.getArgument(0)))).containsExactly(BED);
            return plan(step(BED, "turn_off", "{}"));
        });
        privateCommand("Выключи свет");
        verify(ha).callService("light", "turn_off", Map.of("entity_id", BED));
    }

    @Test
    void aLightingRequestCanDescribeTheDesiredResultWithoutKeywords() {
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            assertThat(ids(candidates(call.getArgument(0)))).containsExactly(BED, KITCHEN);
            return plan(step(BED, "set_brightness", "{\"brightness_pct\":40}"));
        });
        privateCommand("Свет слишком резкий, сделай помягче");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", BED, "brightness_pct", 40));
    }

    @Test
    void telegramTurnsOffOnlyTheLightRinJustChoseEvenIfConfirmationWasLate() {
        var spots = state(KITCHEN_CEILING, "off", "Споты", 0);
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen, spots, state("light.four", "off", "Бра", 0)));
        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(spots));
        catalog.refresh();
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(KITCHEN_CEILING, "set_brightness", "{\"brightness_pct\":20}")));
        String first = privateCommand("Включи свет для отдыха");

        var lit = state(KITCHEN_CEILING, "on", "Споты", 51);
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen, lit));
        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(lit)).thenReturn(Optional.of(spots));
        assertThat(privateCommand("Выключи свет")).contains("Погасила").doesNotContain("?", "light.", "turn_off");
        assertThat(first).contains("20%", "пока").doesNotContain("Готово", "Home Assistant", "light.", "set_brightness");
        verify(ha).callService("light", "turn_off", Map.of("entity_id", KITCHEN_CEILING));
        verify(ha, times(2)).callService(anyString(), anyString(), anyMap());
        verify(llm).chat(anyList(), eq(0));
    }

    @Test
    void ambiguousSwitchOffAsksAndKeepsTheWholeLightAnswer() {
        when(ha.getState(BED)).thenReturn(Optional.of(bedroom))
                .thenReturn(Optional.of(state(BED, "off", "Подсветка", 0)));
        assertThat(privateCommand("Выключи свет")).isEqualTo("Какой свет погасить?");
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            List<LlmMessage> messages = call.getArgument(0);
            assertThat(previousCommands(messages)).contains("Выключи свет");
            assertThat(ids(candidates(messages))).containsExactly(BED, KITCHEN);
            return plan(step(BED, "turn_off", "{}") + "," + step(KITCHEN, "turn_off", "{}"))
                    .replace("Готово", "Всё погасила.");
        });
        assertThat(privateCommand("Весь свет")).contains("Один светильник погас", "второй")
                .doesNotContain("Всё погасила", "Home Assistant", "light.", "turn_off");
        verify(ha, times(2)).callService(eq("light"), eq("turn_off"), anyMap());
    }

    @Test
    void newerLightingEventConfirmsAChangeWhenTheFirstReadStillHasTheOldBrightness() {
        var time = java.time.OffsetDateTime.now();
        var old = new HomeAssistantState(BED, "on", bedroom.attributes(), time, time);
        var dimmed = state(BED, "on", "Подсветка", 51);
        liveStates.initialize(new HomeAssistantState[]{old, kitchen});
        when(ha.getState(BED)).thenReturn(Optional.of(old)).thenAnswer(call -> {
            liveStates.update(BED, new HomeAssistantState(BED, "on", dimmed.attributes(), time, time.plusSeconds(1)));
            return Optional.of(old);
        });
        when(llm.chat(anyList(), eq(0))).thenReturn(
                plan(step(BED, "set_brightness", "{\"brightness_pct\":20}")).replace("Готово", "Приглушила. Отдыхай."));
        assertThat(privateCommand("Включи свет для отдыха")).isEqualTo("Приглушила. Отдыхай.");
        var turn = history.get(new LlmConversationKey(AssistantClientType.TELEGRAM, "1", "1")).getLast();
        assertThat(turn.executionResult().actions().getFirst().after().brightnessPct()).isEqualTo(20);
        verify(ha, times(2)).getState(BED);
        verify(ha, times(1)).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void staleLightingEventCannotConfirmTheNewCommand() {
        var time = java.time.OffsetDateTime.now();
        var current = new HomeAssistantState(BED, "on", bedroom.attributes(), time, time);
        var old = state(BED, "on", "Подсветка", 51);
        liveStates.initialize(new HomeAssistantState[]{new HomeAssistantState(BED, "on", old.attributes(),
                time.minusMinutes(1), time.minusMinutes(1)), kitchen});
        when(ha.getState(BED)).thenReturn(Optional.of(current));
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "set_brightness", "{\"brightness_pct\":20}")));
        assertThat(privateCommand("Включи свет для отдыха")).contains("пока не вижу").doesNotContain("Готово");
        verify(ha, times(1)).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void oldHistoryDoesNotAuthorizeAnImplicitSwitchOff() {
        var key = new LlmConversationKey(AssistantClientType.TELEGRAM, "1", "1");
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "turn_on", "{}")));
        privateCommand("Включи свет для отдыха");
        var turn = history.get(key).getLast();
        var legacy = json.valueToTree(turn).asObject();
        legacy.remove("completedAt");
        for (var stale : List.of(json.treeToValue(legacy, LlmConversationTurn.class),
                new LlmConversationTurn(turn.userMessage(), turn.assistantResponse(), turn.executionResult(), Instant.EPOCH))) {
            history.append(key, stale);
            assertThat(privateCommand("Выключи свет")).endsWith("?");
        }
        verify(ha, never()).callService(anyString(), eq("turn_off"), anyMap());
        verify(llm).chat(anyList(), eq(0));
    }

    @Test
    void explicitRoomAndWholeHouseOverrideTheLastSelectedLighting() {
        when(llm.chat(anyList(), eq(0))).thenReturn(
                plan(step(BED, "turn_on", "{}")),
                plan(step(KITCHEN, "turn_off", "{}")),
                plan(step(BED, "turn_on", "{}")),
                plan(step(KITCHEN, "turn_off", "{}") + "," + step(BED, "turn_off", "{}")));
        privateCommand("Включи свет для отдыха");
        privateCommand("Выключи свет на кухне");
        privateCommand("Включи свет для отдыха");
        privateCommand("Выключи весь свет");
        verify(ha, times(2)).callService("light", "turn_off", Map.of("entity_id", KITCHEN));
        verify(ha, times(1)).callService("light", "turn_off", Map.of("entity_id", BED));
    }

    @Test
    void switchOffKeepsTheWholeRecentGroupButNeverAnUnrelatedLamp() {
        var spots = state(KITCHEN_CEILING, "on", "Споты", 51);
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen, spots));
        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(spots));
        catalog.refresh();
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(KITCHEN, "turn_on", "{}")
                + "," + step(KITCHEN_CEILING, "set_brightness", "{\"brightness_pct\":20}")));
        privateCommand("Включи свет для отдыха на кухне");
        privateCommand("Рин, погаси свет, пожалуйста.");

        verify(ha).callService("light", "turn_off", Map.of("entity_id", KITCHEN));
        verify(ha).callService("light", "turn_off", Map.of("entity_id", KITCHEN_CEILING));
        verify(ha, times(2)).callService(anyString(), eq("turn_off"), anyMap());
        verify(llm).chat(anyList(), eq(0));
    }

    @Test
    void verifiedActionDoesNotEchoTechnicalPlanText() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "turn_on", "{}"))
                .replace("Готово", BED + " → turn_on"));
        assertThat(privateCommand("Включи ленту в спальне")).isEqualTo("Включила.");
    }

    @Test
    void anUncertainWriteIsNotAnImplicitSwitchOffTarget() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "turn_on", "{}")));
        doThrow(new ResourceAccessException("timeout")).when(ha).callService(anyString(), anyString(), anyMap());
        privateCommand("Включи свет для отдыха");
        assertThat(privateCommand("Погаси свет")).endsWith("?");
        verify(ha, times(1)).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void telegramLetsThePlannerChooseLightingForAnActivity() {
        HomeAssistantState spots = state(KITCHEN_CEILING, "off", "Споты", 0);
        when(ha.getStates()).thenReturn(List.of(kitchen, spots, state("switch.socket", "off", "Розетка", 0)));
        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(spots));
        catalog.refresh();
        String command = "Включи свет для работы";
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            List<LlmMessage> messages = call.getArgument(0);
            assertThat(json.readTree(messages.getLast().content()).path("command").asString()).isEqualTo(command);
            assertThat(ids(candidates(messages))).containsExactly(KITCHEN, KITCHEN_CEILING);
            return plan(step(KITCHEN_CEILING, "set_brightness", "{\"brightness_pct\":80}"));
        });

        TelegramClient telegram = pollTelegram(Map.of("text", command));

        verify(telegram).sendMessage(eq(1L), contains("80%"));
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN_CEILING, "brightness_pct", 80));
        verify(ha, times(1)).callService(anyString(), anyString(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Да какое - нибудь подходящее", "Какой-нибудь", "Споты, стена гардеро", "Споты и стена у гардероба"})
    void lightingAnswerKeepsTheOriginalRequestAndRoom(String answer) {
        HomeAssistantState wall = state(KITCHEN, "off", "Стена гардероб (L1)", 0);
        HomeAssistantState spots = state(KITCHEN_CEILING, "off", "Споты", 0);
        when(ha.getStates()).thenReturn(List.of(bedroom, wall, spots));
        when(ha.getState(KITCHEN)).thenReturn(Optional.of(wall));
        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(spots));
        catalog.refresh();
        String command = "Включи свет на кухне для работы";
        String question = "Какой свет выбрать?";
        when(llm.chat(anyList(), eq(0)))
                .thenReturn("{\"type\":\"CLARIFICATION\",\"answer\":\"" + question + "\",\"actions\":[]}")
                .thenAnswer(call -> {
                    List<LlmMessage> messages = call.getArgument(0);
                    assertThat(previousCommands(messages)).contains(command);
                    assertThat(json.readTree(messages.getLast().content()).at("/history/0/assistantResponse/answer").asString())
                            .isEqualTo(question);
                    assertThat(ids(candidates(messages))).containsExactly(KITCHEN, KITCHEN_CEILING);
                    String actions = step(KITCHEN_CEILING, "turn_on", "{}");
                    if (answer.startsWith("Споты")) {
                        actions += "," + step(KITCHEN, "turn_on", "{}");
                    }
                    return plan(actions);
                });

        assertThat(handle(command, "bed-terminal")).isEqualTo(question);
        assertThat(handle(answer, "bed-terminal")).contains("пока не вижу").doesNotContain("Готово");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN_CEILING));
        verify(ha, times(answer.startsWith("Споты") ? 1 : 0)).callService("light", "turn_on", Map.of("entity_id", KITCHEN));
    }

    @Test
    void aVagueRequestDoesNotReadOutTheLightingCatalog() {
        when(ha.getStates()).thenReturn(List.of(kitchen, state(KITCHEN_CEILING, "off", "Споты", 0),
                state("light.four", "off", "Люстра", 0), state("light.five", "off", "Бра", 0)));
        catalog.refresh();

        when(ha.getState(KITCHEN_CEILING)).thenReturn(Optional.of(state(KITCHEN_CEILING, "off", "Споты", 0)))
                .thenReturn(Optional.of(state(KITCHEN_CEILING, "on", "Споты", 51)));
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            List<LlmMessage> messages = call.getArgument(0);
            assertThat(ids(candidates(messages))).hasSize(4);
            assertThat(messages.getLast().content()).doesNotContain("haService", "haDomain", "defaultPayload");
            return plan(step(KITCHEN_CEILING, "set_brightness", "{\"brightness_pct\":20}"))
                    .replace("Готово", "Добавила немного света.");
        });

        assertThat(handle("Включи свет", "unknown-terminal")).isEqualTo("Добавила немного света.");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN_CEILING, "brightness_pct", 20));
    }

    @Test
    void aNewPoliteCommandDoesNotAnswerThePreviousLightingQuestion() {
        HomeAssistantState socket = state("switch.socket", "off", "Розетка", 0);
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen, socket));
        when(ha.getState(socket.entityId())).thenReturn(Optional.of(socket));
        catalog.refresh();
        when(llm.chat(anyList(), eq(0))).thenReturn(
                "{\"type\":\"CLARIFICATION\",\"answer\":\"В какой комнате?\",\"actions\":[]}");
        assertThat(handle("Включи свет", "unknown-terminal")).endsWith("?");
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            List<LlmMessage> messages = call.getArgument(0);
            assertThat(previousCommands(messages)).contains("Включи свет");
            assertThat(ids(candidates(messages))).containsExactly(socket.entityId());
            return plan(step(socket.entityId(), "turn_on", "{}"));
        });

        assertThat(handle("Рин, пожалуйста, включи розетку", "unknown-terminal")).contains("пока не вижу").doesNotContain("Готово");
        verify(ha).callService("switch", "turn_on", Map.of("entity_id", socket.entityId()));
    }

    @Test
    void delegatedChoiceDoesNotAuthorizeAnotherRoom() {
        when(llm.chat(anyList(), eq(0)))
                .thenReturn("{\"type\":\"CLARIFICATION\",\"answer\":\"Какой свет выбрать?\",\"actions\":[]}")
                .thenReturn(plan(step(KITCHEN, "turn_on", "{}") + "," + step(BED, "turn_on", "{}")));

        assertThat(handle("Включи свет на кухне для чтения", "bed-terminal")).endsWith("?");
        assertThat(handle("Выбери сама", "bed-terminal")).contains("не уверена", "Ничего не меняла");
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void equalTargetsAskOneQuestionThenUseTheNamedRoom() {
        HomeAssistantState ceiling = state(KITCHEN_CEILING, "on", "Потолочный", 179);
        when(ha.getStates()).thenReturn(List.of(bedroom, kitchen, ceiling));
        catalog.refresh();
        assertThat(catalog.getEntities().getLast().room()).isEqualTo("Кухня");
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            assertThat(ids(candidates(call.getArgument(0)))).containsExactly(BED, KITCHEN);
            return "{\"type\":\"CLARIFICATION\",\"answer\":\"В какой комнате?\",\"actions\":[]}";
        }).thenAnswer(call -> {
            List<LlmMessage> messages = call.getArgument(0);
            assertThat(previousCommands(messages)).containsExactly("Включи ленту");
            assertThat(ids(candidates(messages))).containsExactly(KITCHEN, KITCHEN_CEILING);
            return plan(step(KITCHEN, "turn_on", "{}"));
        });
        assertThat(handle("Включи ленту", "unknown-terminal")).isEqualTo("В какой комнате?");
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
        handle("На кухне", "unknown-terminal");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN));
    }

    @Test
    void delegatedLightingChoiceStillNeedsARecognizedRoom() {
        assertThat(handle("Включи свет в гараже", "bed-terminal")).endsWith("?");
        assertThat(handle("Выбери сама", "bed-terminal")).endsWith("?");
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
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
        assertThat(handle("Включи ленту за монитором", "unknown-terminal")).isEqualTo("Готово");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", BED));
    }

    @Test
    void typedClarificationNeedsNoQuestionMarkToKeepTheContext() {
        when(llm.chat(anyList(), eq(0)))
                .thenReturn("{\"type\":\"CLARIFICATION\",\"answer\":\"Уточни комнату.\",\"actions\":[]}")
                .thenAnswer(call -> {
                    List<LlmMessage> messages = call.getArgument(0);
                    assertThat(previousCommands(messages)).contains("Включи свет для работы");
                    assertThat(json.readTree(messages.getLast().content()).at("/history/0/assistantResponse/type").asString())
                            .isEqualTo("CLARIFICATION");
                    return plan(step(KITCHEN, "turn_on", "{}"));
                });
        assertThat(handle("Включи свет для работы", "unknown-terminal")).isEqualTo("Уточни комнату.");
        handle("На кухне", "unknown-terminal");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN));
    }

    @ParameterizedTest
    @ValueSource(strings = {"READ", "CLARIFICATION", "DRAFT", "BAD_TYPE"})
    void onlyAnActionPlanCanSendCommands(String type) {
        when(llm.chat(anyList(), eq(0))).thenReturn("""
                {"type":"%s","answer":"Включаю","actions":[%s]}
                """.formatted(type, step(KITCHEN, "turn_on", "{}")));
        assertThat(handle("Включи ленту на кухне", "bed-terminal")).contains("не уверена", "Ничего не меняла");
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void readsAndDraftsNeverExecuteAndEmptyActionPlansAreRejected() {
        when(llm.chat(anyList(), eq(0))).thenReturn(
                "{\"type\":\"READ\",\"answer\":\"Свет включён.\",\"actions\":[]}",
                "{\"type\":\"DRAFT\",\"answer\":\"Выключать свет вечером.\",\"actions\":[]}",
                "{\"type\":\"ACTION\",\"answer\":\"Всё выключено.\",\"actions\":[]}");
        assertThat(handle("Свет включён?", "bed-terminal")).isEqualTo("Свет включён.");
        assertThat(handle("Предложи правило", "bed-terminal")).contains("Черновик", "Выключать свет вечером");
        assertThat(handle("Выключи свет", "bed-terminal")).contains("не уверена", "Ничего не меняла");
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void duplicateStepsAndMalformedPlanEnvelopesAreRejectedBeforeExecution() {
        String action = step(BED, "toggle", "{}");
        String valid = plan(action);
        for (String invalid : List.of(plan(action + "," + action), valid + " {}",
                valid.replace("\"type\":\"ACTION\",", ""), valid.replace("\"ACTION\"", "1"),
                valid.replace("\"type\"", "\"type\":\"READ\",\"type\""),
                valid.replace("\"type\"", "\"extra\":true,\"type\""))) {
            when(llm.chat(anyList(), eq(0))).thenReturn(invalid);
            assertThat(handle("Переключи ленту", "bed-terminal")).as(invalid).contains("не уверена", "Ничего не меняла");
        }
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void rejectsAnyPlanTargetOutsideTheCurrentCandidateList() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "turn_on", "{}") + "," + step(KITCHEN, "turn_on", "{}")));
        assertThat(handle("Включи ленту", "bed-terminal")).contains("не уверена", "Ничего не меняла");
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
    void largeMemoryListingsFitInTelegramMessagesWithoutLosingEntries() {
        var preferences = new java.util.LinkedHashMap<String, String>();
        for (int i = 1; i <= 20; i++) {
            preferences.put("пункт " + i, "а".repeat(250));
        }
        when(memory.get("1")).thenReturn(new UserFactStore.Facts(Map.of(), preferences));
        var telegram = pollTelegram(Map.of("text", "/memory", "chat", Map.of("type", "private", "id", 1)));
        var chunks = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(telegram, times(2)).sendMessage(eq(1L), chunks.capture());
        assertThat(chunks.getAllValues()).allSatisfy(text -> assertThat(text.length()).isBetween(1, 4096));
        String output = String.join("\n", chunks.getAllValues());
        preferences.forEach((key, value) -> assertThat(output).contains(key + " = " + value));
    }

    @Test
    void privateOwnerMayManageMemoryWithoutCallingTheModelOrChangingAnyDevices() {
        var telegram = pollTelegram(Map.of("text", "/memory alias Рабочий свет = " + KITCHEN,
                "chat", Map.of("type", "private", "id", 1)));
        verify(telegram).sendMessage(1L, "Запомнила.");
        verify(memory).put("1", UserFactStore.Kind.ALIAS, "рабочий свет", KITCHEN);
        assertThat(privateCommand("/memory preference работа = 60%")).isEqualTo("Запомнила.");
        verify(memory).put("1", UserFactStore.Kind.PREFERENCE, "работа", "60%");
        assertThat(privateCommand("/memory alias Стол = light.unknown")).contains("отсутствует");
        when(memory.get("1")).thenReturn(new UserFactStore.Facts(Map.of("рабочий свет", KITCHEN), Map.of("работа", "60%")));
        assertThat(privateCommand("/memory")).contains("рабочий свет = " + KITCHEN, "работа = 60%");
        when(memory.delete("1", UserFactStore.Kind.ALIAS, "рабочий свет")).thenReturn(true);
        assertThat(privateCommand("/memory forget alias рабочий свет")).contains("Удалила");
        assertThat(history.get(new LlmConversationKey(AssistantClientType.TELEGRAM, "1", "1"))).isEmpty();
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    private String privateCommand(String text) {
        return orchestrator.handle(new AssistantRequest(AssistantClientType.TELEGRAM, "1", text, null,
                null, Instant.MAX, "1")).answer();
    }

    @Test
    void aliasesAndPreferencesAreAppliedPerOwnerWithoutModifyingTheSharedCatalog() {
        when(memory.get("1")).thenReturn(new UserFactStore.Facts(Map.of("рабочий свет", KITCHEN), Map.of("работа", "60%")));
        when(llm.chat(anyList(), eq(0))).thenAnswer(call -> {
            List<LlmMessage> messages = call.getArgument(0);
            JsonNode prompt = json.readTree(messages.getLast().content());
            assertThat(ids(candidates(messages))).containsExactly(KITCHEN);
            assertThat(prompt.path("preferences").path("работа").asString()).isEqualTo("60%");
            return plan(step(KITCHEN, "turn_on", "{}"));
        });
        var request = new AssistantRequest(AssistantClientType.AUDIO, "dialog", "Включи рабочий свет",
                "bed-terminal", null, Instant.MAX, "1");
        assertThat(orchestrator.handle(request).answer()).isEqualTo("Готово");
        verify(ha).callService("light", "turn_on", Map.of("entity_id", KITCHEN));
        assertThat(catalog.getEntities().getLast().aliases()).doesNotContain("рабочий свет");
    }

    @Test
    void aRemovedPersonalAliasTargetCannotBeReplacedByALightInAnotherRoom() {
        when(memory.get("1")).thenReturn(new UserFactStore.Facts(Map.of("рабочий свет", "light.removed"), Map.of()));
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "turn_on", "{}")));
        assertThat(privateCommand("Включи рабочий свет")).contains("отсутствует");
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/memory alias рабочий свет = light.two", "/memory\npreference работа = 60%",
            "/rule", "/rule\nconfirm 5", "/rule disable 5", "/rule history 5"})
    void aGroupCannotReadOrChangePersonalMemoryOrRules(String command) {
        var telegram = pollTelegram(Map.of("text", command));
        verify(telegram).sendMessage(eq(1L), contains("личном чате"));
        verifyNoInteractions(llm);
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void aSharedTokenCannotReplayAnOwnerAnswerEvenWithTheSameTerminalAndRequestId() throws Exception {
        when(llm.chat(anyList(), eq(0))).thenReturn(
                "{\"type\":\"READ\",\"answer\":\"Личная настройка\",\"actions\":[]}",
                "{\"type\":\"READ\",\"answer\":\"Общий ответ\",\"actions\":[]}");
        for (String token : List.of("owner-token", "test-token")) {
            voice.perform(post(VOICE_URL).header("Authorization", "Bearer " + token)
                            .header("Idempotency-Key", "same")
                            .contentType(MediaType.APPLICATION_JSON).content("""
                            {"text":"Что выбрано?", "conversationId":"dialog", "clientId":"bed-terminal"}
                            """))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.text").value(token.equals("owner-token") ? "Личная настройка" : "Общий ответ"));
        }
        assertThat(history.get(new LlmConversationKey(AssistantClientType.AUDIO, "dialog", "1"))).hasSize(1);
        assertThat(history.get(new LlmConversationKey(AssistantClientType.AUDIO, "dialog"))).hasSize(1);
    }

    @Test
    void expiredRequestsCannotWriteToHomeAssistant() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(KITCHEN, "turn_on", "{}")));
        var late = new AssistantRequest(AssistantClientType.AUDIO, "alice:session", "Включи ленту на кухне",
                "alice", "alice:2", Instant.EPOCH);
        assertThat(orchestrator.handle(late).answer()).contains("Время");
        verify(ha, never()).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void theSameKeyWithDifferentTextCannotTriggerAnotherAction() throws Exception {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "toggle", "{}")));
        for (String text : List.of("Переключи ленту", "Погаси ленту")) {
            voice.perform(post(VOICE_URL).header("Authorization", "Bearer test-token")
                            .header("Idempotency-Key", "same").contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(Map.of("text", text, "clientId", "bed-terminal",
                                    "conversationId", "dialog"))))
                    .andExpect(status().isOk());
        }
        verify(ha).callService(anyString(), anyString(), anyMap());
        verify(llm).chat(anyList(), eq(0));
    }

    @Test
    void voiceRetryReturnsTheFirstResultButAnIndependentCommandStillRuns() throws Exception {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "toggle", "{}")));
        String body = json.writeValueAsString(Map.of("text", "Переключи ленту", "clientId", "bed-terminal",
                "conversationId", "dialog"));
        for (String key : List.of("one", "one", "two")) {
            voice.perform(post(VOICE_URL).header("Authorization", "Bearer test-token")
                            .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.text").isNotEmpty());
        }
        verify(ha, times(2)).callService("light", "toggle", Map.of("entity_id", BED));
        verify(llm, times(2)).chat(anyList(), eq(0));
        assertThat(history.get(new LlmConversationKey(AssistantClientType.AUDIO, "dialog"))).hasSize(2);
    }

    @Test
    void aliceRetryDoesNotRepeatAnUncertainWrite() throws Exception {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(KITCHEN, "toggle", "{}")));
        doThrow(new ResourceAccessException("timeout")).when(ha).callService(anyString(), anyString(), anyMap());
        for (int i = 0; i < 2; i++) {
            voice.perform(post("/api/v1/alice-webhook/test-secret").contentType(MediaType.APPLICATION_JSON).content("""
                    {"version":"1.0", "session":{"session_id":"fixture", "skill_id":"test-skill", "message_id":1},
                     "request":{"type":"SimpleUtterance", "command":"Переключи ленту на кухне"}}
                    """)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.response.text").value(org.hamcrest.Matchers.containsString("Не знаю, дошла ли команда")));
        }
        verify(ha).callService(anyString(), anyString(), anyMap());
        verify(llm).chat(anyList(), eq(0));
    }

    @Test
    void measuresOnlyReachedStagesIncludingFailedValidation() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "turn_off", "{}")), "{}");
        handle("Выключи ленту", "bed-terminal");
        handle("Включи ленту", "bed-terminal");
        for (String stage : List.of("total", "context", "model", "validation", "execution", "verification")) {
            long calls = stage.equals("execution") || stage.equals("verification") ? 1 : 2;
            var timer = metrics.get("assistant.stage").tag("stage", stage).timer();
            assertThat(timer.count()).as(stage).isEqualTo(calls);
            assertThat(timer.getId().getTags()).hasSize(1);
        }
    }

    @Test
    void checksBrightnessAfterSendingAndRecordsTheObservedOutcome() {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "set_brightness", "{\"brightness_pct\":60}")));
        when(ha.getState(BED)).thenReturn(Optional.of(bedroom))
                .thenReturn(Optional.of(state(BED, "on", "Лента", 153)));

        assertThat(handle("Установи яркость ленты 60", "bed-terminal")).isEqualTo("Готово");
        var calls = inOrder(ha);
        calls.verify(ha).getState(BED);
        calls.verify(ha).callService("light", "turn_on", Map.of("entity_id", BED, "brightness_pct", 60));
        calls.verify(ha).getState(BED);
        var result = history.get(new LlmConversationKey(AssistantClientType.AUDIO, "dialog")).getLast().executionResult();
        assertThat(json.valueToTree(result).path("actions").get(0).path("status").asString()).isEqualTo("VERIFIED");
        var saved = json.valueToTree(result).path("actions").get(0);
        assertThat(saved.path("before").path("brightnessPct").asInt()).isEqualTo(40);
        assertThat(saved.path("after").path("brightnessPct").asInt()).isEqualTo(60);
    }

    @ParameterizedTest
    @ValueSource(strings = {"wrongBrightness", "readTimeout", "missing", "unknown"})
    void anUnconfirmedStateDoesNotUndoOrRepeatAnAcceptedCommand(String outcome) {
        when(llm.chat(anyList(), eq(0))).thenReturn(plan(step(BED, "set_brightness", "{\"brightness_pct\":60}")));
        when(ha.getState(BED)).thenReturn(Optional.of(bedroom)).thenAnswer(call -> switch (outcome) {
            case "readTimeout" -> throw new ResourceAccessException("timeout");
            case "missing" -> Optional.empty();
            case "unknown" -> Optional.of(state(BED, "unknown", "Лента", 153));
            default -> Optional.of(bedroom);
        });
        assertThat(handle("Установи яркость ленты 60", "bed-terminal"))
                .contains("60%", "пока не вижу").doesNotContain("Готово");
        var result = history.get(new LlmConversationKey(AssistantClientType.AUDIO, "dialog")).getLast().executionResult();
        var saved = json.valueToTree(result).path("actions").get(0);
        assertThat(saved.path("before").path("brightnessPct").asInt()).isEqualTo(40);
        if (outcome.equals("wrongBrightness")) {
            assertThat(saved.path("after").path("brightnessPct").asInt()).isEqualTo(40);
        } else {
            assertThat(saved.hasNonNull("after")).isFalse();
        }
        verify(ha, times(1)).callService(anyString(), anyString(), anyMap());
    }

    @Test
    void aTimeoutDuringDispatchIsUnknownAndNeverRetried() {
        doThrow(new ResourceAccessException("timeout")).when(ha).callService(anyString(), anyString(), anyMap());
        var request = new AssistantRequest(AssistantClientType.TELEGRAM, "chat", "/ha_do light.one toggle", null);
        assertThat(orchestrator.handle(request).answer()).contains("Не знаю, дошла ли команда");
        var result = history.get(new LlmConversationKey(AssistantClientType.TELEGRAM, "chat")).getLast().executionResult();
        assertThat(json.valueToTree(result).path("actions").get(0).path("status").asString()).isEqualTo("UNKNOWN");
        var saved = json.valueToTree(result).path("actions").get(0);
        assertThat(saved.path("before").path("state").asString()).isEqualTo("on");
        assertThat(saved.hasNonNull("after")).isFalse();
        verify(ha).callService(anyString(), anyString(), anyMap());
        verify(ha).getState(BED);
    }

    @Test
    void sceneActivationOnlyConfirmsAcceptance() {
        var scene = state("scene.test", "unknown", "Вечер", 0);
        when(ha.getStates()).thenReturn(List.of(scene));
        when(ha.getState("scene.test")).thenReturn(Optional.of(scene));
        catalog.refresh();
        var request = new AssistantRequest(AssistantClientType.TELEGRAM, "chat", "/ha_do scene.test activate", null);
        assertThat(orchestrator.handle(request).answer()).contains("Отправила команду на запуск сцены").doesNotContain("Запустила");
        verify(ha).getState("scene.test");
        verify(ha).callService("scene", "turn_on", Map.of("entity_id", "scene.test"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "toggle | off | Переключила.",
            "toggle | on | пока не вижу результата",
            "set_brightness {\"brightness_pct\":0} | off | Выставила яркость на 0%.",
            "set_color {\"rgb_color\":[128,50,12],\"brightness_pct\":40} | on | Поменяла цвет.",
            "set_color {\"rgb_color\":[128,50,12],\"brightness_pct\":70} | on | пока не вижу результата",
            "set_color {\"rgb_color\":[0,50,12]} | on | пока не вижу результата"
    })
    void directCommandsCheckTheRequestedState(String command, String after, String expected) {
        when(ha.getState(BED)).thenReturn(Optional.of(bedroom))
                .thenReturn(Optional.of(state(BED, after, "Лента", 102)));
        var request = new AssistantRequest(AssistantClientType.TELEGRAM, "chat", "/ha_do light.one " + command, null);
        assertThat(orchestrator.handle(request).answer()).contains(expected);
        verify(ha).callService(anyString(), anyString(), anyMap());
        verifyNoInteractions(llm);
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
                yield "Не смогла узнать, что сейчас с устройствами. Ничего не меняла.";
            }
            case "model" -> {
                when(llm.chat(anyList(), eq(0))).thenThrow(new IllegalStateException("Unavailable"));
                yield "Не смогла обработать просьбу. Попробуем чуть позже?";
            }
            default -> {
                when(llm.chat(anyList(), eq(0))).thenReturn("{\"answer\":\"Всё выключено\"}");
                yield "Я не уверена, что правильно тебя поняла. Ничего не меняла.";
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
        when(access.isOwnedUser("1")).thenReturn(true);
        message.putIfAbsent("chat", Map.of("id", 1, "type", "group"));
        message.put("from", Map.of("id", 1));
        when(telegram.getUpdates(0)).thenReturn(List.of(Map.of("update_id", 1, "message", message)));
        when(stt.handleMessage(anyMap())).thenReturn("");
        var polling = new TelegramPollingService(telegram, orchestrator, access, stt, new TelegramTextService());
        polling.poll();
        polling.drain();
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

    private List<String> previousCommands(List<LlmMessage> messages) {
        return json.readTree(messages.getLast().content()).path("history").valueStream()
                .map(turn -> turn.path("userMessage").asString()).toList();
    }

    private JsonNode candidates(List<LlmMessage> messages) {
        return json.readTree(messages.getLast().content()).path("entities");
    }

    private List<String> ids(JsonNode candidates) {
        return candidates.valueStream().map(node -> node.path("entityId").asString()).toList();
    }

    private String plan(String actions) {
        return "{\"type\":\"ACTION\",\"answer\":\"Готово\",\"actions\":[" + actions + "]}";
    }

    private String step(String entity, String action, String parameters) {
        return "{\"entityId\":\"%s\",\"actionCode\":\"%s\",\"parameters\":%s}".formatted(entity, action, parameters);
    }
}
