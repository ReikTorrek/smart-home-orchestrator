package ru.reik.smarthome.orchestrator.service.llm;

import org.springframework.stereotype.Component;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantContextProperties;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.assistant.PlanType;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationTurn;
import ru.reik.smarthome.orchestrator.dto.llm.LlmEntityContext;
import ru.reik.smarthome.orchestrator.dto.llm.LlmExecutionResult;
import ru.reik.smarthome.orchestrator.dto.llm.LlmPlan;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Component
public class LlmCandidateSelector {
    private static final Pattern WORD_SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}]+");
    // shortcut: common Russian endings cover household names, use configured aliases for irregular forms.
    private static final Pattern CASE_ENDING = Pattern.compile(
            "^([а-я]{3,}?)(?:иями|ями|ами|ого|его|ему|ому|ыми|ими|ую|юю|ая|яя|ое|ее|ые|ие|ий|ый|ой|ей|ом|ем|ах|ях|ов|ев|ам|ям|им|ым|а|я|у|ю|е|ы|и|о|й)$");
    private static final Pattern DIRECT = Pattern.compile(
            "^(?:(?:рин|пожалуйста) )*(включи|выключи|зажги|погаси|переключи) (.+?)(?: пожалуйста)?$");
    private static final Pattern LOCATION_SUFFIX = Pattern.compile("^([^ ]+) (?:в|на) ([а-я]{2,}(?:е|ой|ей|у))$");
    private static final String SET_BRIGHTNESS = "set_brightness";
    private static final String BRIGHTNESS_PERCENT = "brightness_pct";
    private static final Duration LIGHT_FOLLOW_UP = Duration.ofMinutes(5);

    private final AssistantContextProperties settings;

    public LlmCandidateSelector(AssistantContextProperties settings) {
        this.settings = settings;
    }

    public Selection select(AssistantRequest request, List<LlmConversationTurn> history,
                            List<LlmEntityContext> entities, Map<String, String> rooms, Map<String, String> personalAliases) {
        String command = words(request.text()).replaceFirst(" и (?:все|больше ничего)$", "");
        String search = inflected(command);
        boolean wholeHouse = containsAny(command, "по всему дому", "во всем доме", "во всех комнатах",
                "по всем комнатам", "по всей квартире", "во всей квартире", "везде")
                || containsAny(command, "весь", "вся", "все", "всю") && containsAny(command, "в доме", "в квартире");
        var direct = DIRECT.matcher(command);
        String target = direct.matches() ? inflected(direct.group(2)) : "";
        List<String> requestedRooms = wholeHouse ? List.of() : explicitRooms(search, entities, rooms);
        boolean followUp = !wholeHouse && requestedRooms.isEmpty() && answersPreviousQuestion(command, history);
        String previous = followUp ? words(history.getLast().userMessage()) : "";
        var explicitRooms = followUp ? explicitRooms(inflected(previous), entities, rooms) : requestedRooms;
        if (!wholeHouse && explicitRooms.isEmpty() && (hasUnresolvedLocation(command, entities)
                || followUp && hasUnresolvedLocation(previous, entities))) {
            return Selection.question("Не нашла такую комнату. Где именно?");
        }
        String terminal = request.clientId() == null ? null : settings.clientRooms().get(request.clientId());
        String terminalRoom = terminal == null ? null : rooms.getOrDefault(terminal, terminal);
        String roomHint = wholeHouse ? null : explicitRooms.isEmpty() ? terminalRoom : String.join(", ", explicitRooms);
        List<LlmEntityContext> scoped = explicitRooms.isEmpty() ? entities : entities.stream()
                .filter(entity -> explicitRooms.stream().anyMatch(room -> inRoom(entity, room))).toList();
        if (scoped.isEmpty()) {
            return Selection.reply(explicitRooms.isEmpty() ? "В каталоге пока нет устройств умного дома."
                    : "Не нашла устройств в указанной комнате.");
        }

        // A mention can describe an exception or a light to replace. Only bind exact direct requests.
        List<String> aliases = personalAliases.entrySet().stream()
                .filter(entry -> inflected(entry.getKey()).equals(target))
                .map(Map.Entry::getValue).toList();
        boolean light = "свет".equals(target) || target.startsWith("свет ")
                && !request.text().contains(",") && !containsAny(command, "и", "потом", "затем", "кроме");
        boolean switchOff = aliases.isEmpty() && "свет".equals(target)
                && ("выключи".equals(direct.group(1)) || "погаси".equals(direct.group(1)));

        if (!aliases.isEmpty()) {
            scoped = scoped.stream().filter(entity -> aliases.contains(entity.entityId())).toList();
            if (scoped.isEmpty()) {
                return Selection.reply("Устройство из личного алиаса отсутствует в выбранной области. Проверь /memory.");
            }
        } else if (!target.isEmpty()) {
            var named = scoped.stream().filter(entity -> light ? "light".equals(entity.domain())
                    : names(entity).anyMatch(name -> inflected(name).equals(target))).toList();
            if (switchOff && explicitRooms.isEmpty()) {
                var selection = turnOffRecentLights(history, named);
                if (selection != null) {
                    return selection;
                }
            }
            if (!named.isEmpty() && explicitRooms.isEmpty() && terminalRoom != null && !wholeHouse
                    && (!light || "свет".equals(target))) {
                var nearby = named.stream().filter(entity -> inRoom(entity, terminalRoom)).toList();
                if (!nearby.isEmpty()) {
                    named = nearby;
                }
            }
            if (!named.isEmpty()) {
                scoped = named;
            } else if (light) {
                return Selection.reply("Не вижу доступного освещения.");
            }
        }
        if (switchOff) {
            var on = scoped.stream().filter(entity -> "on".equals(entity.state())).toList();
            if (on.size() > 1) {
                return Selection.question("Какой свет погасить?");
            }
            if (!on.isEmpty()) {
                return new Selection(on.stream().map(this::offOnly).toList(), roomHint, null, 0);
            }
            return Selection.reply(scoped.stream().allMatch(entity -> "off".equals(entity.state()))
                    ? "Свет уже погашен." : "Не вижу, горит ли сейчас свет.");
        }
        if (explicitRooms.isEmpty() && !history.isEmpty() && recentSuccess(history.getLast())
                && search.matches("(?:(?:а|и) )?(?:друг|втор)(?: свет| ламп| светильник)? тож")) {
            var last = history.getLast().executionResult().actions();
            if (!last.isEmpty() && last.stream().allMatch(action ->
                    action.entityId().startsWith("light.") && "turn_off".equals(action.actionCode()))) {
                return remainingLights(history, scoped);
            }
        }
        if (scoped.size() == 1 && !target.isEmpty()) {
            String reason = unavailableReason(scoped.getFirst());
            if (reason != null) {
                return Selection.reply(reason);
            }
        }
        String brightness = command.replaceFirst(" (?:и )?не (?:меняй|трогай) (?:цвет|цвета)$", "");
        int direction = brightnessDirection(brightness);
        if (direction != 0 && !containsAny(brightness, "и", "затем", "потом", "кроме")) {
            return new Selection(scoped.stream().map(this::brightnessOnly).toList(), roomHint, null, direction);
        }
        return new Selection(scoped, roomHint, null, 0);
    }

    private static boolean recentSuccess(LlmConversationTurn turn) {
        return turn.completedAt() != null && !turn.completedAt().isBefore(Instant.now().minus(LIGHT_FOLLOW_UP))
                && turn.executionResult() != null && turn.executionResult().status() == LlmExecutionResult.Status.SUCCESS;
    }

    private Selection remainingLights(List<LlmConversationTurn> history, List<LlmEntityContext> entities) {
        var justOff = history.getLast().executionResult().actions().stream()
                .map(LlmExecutionResult.ActionResult::entityId).toList();
        var discussed = history.stream().filter(LlmCandidateSelector::recentSuccess)
                .flatMap(turn -> turn.executionResult().actions().stream())
                .filter(action -> !"turn_off".equals(action.actionCode()))
                .map(LlmExecutionResult.ActionResult::entityId)
                .filter(id -> id.startsWith("light.")).distinct().toList();
        var others = discussed.stream().filter(id -> !justOff.contains(id)).toList();
        var lights = entities.stream().filter(entity -> "light".equals(entity.domain())).toList();
        var remaining = lights.stream()
                .filter(light -> !justOff.contains(light.entityId()) && "on".equals(light.state()))
                .filter(light -> others.isEmpty() || others.contains(light.entityId()))
                .map(this::offOnly)
                .toList();
        boolean pair = discussed.size() == 2 && justOff.size() == 1 && discussed.contains(justOff.getFirst());
        if (pair && remaining.size() == 1 && !remaining.getFirst().actions().isEmpty()
                && lights.stream().anyMatch(light -> justOff.contains(light.entityId()) && "off".equals(light.state()))) {
            return turnOff(remaining, "Тоже погасила.");
        }
        if (remaining.isEmpty() || others.isEmpty() && remaining.size() > 1) {
            remaining = lights.stream().map(light -> light.withActions(List.of())).toList();
        }
        return new Selection(remaining, null, null, 0);
    }

    private LlmEntityContext offOnly(LlmEntityContext light) {
        return light.withActions(light.actions().stream().filter(action -> "turn_off".equals(action.code())).toList());
    }

    private Selection turnOffRecentLights(List<LlmConversationTurn> history, List<LlmEntityContext> entities) {
        var turn = history.reversed().stream().dropWhile(item -> item.assistantResponse().type() == PlanType.READ)
                .findFirst().orElse(null);
        if (turn == null || !recentSuccess(turn)) {
            return null;
        }
        var ids = turn.assistantResponse().actions().stream()
                .filter(action -> action.entityId().startsWith("light."))
                .filter(action -> switch (action.actionCode()) {
                    case "turn_on", "set_color", "set_effect" -> true;
                    case SET_BRIGHTNESS -> action.parameters().get(BRIGHTNESS_PERCENT) instanceof Number pct
                            && pct.doubleValue() > 0;
                    default -> false;
                })
                .map(HomeAssistantActionPayload::entityId).distinct().toList();
        if (ids.isEmpty()) {
            return null;
        }
        var lights = entities.stream().filter(entity -> ids.contains(entity.entityId())).toList();
        if (lights.size() != ids.size() || lights.stream().anyMatch(light -> !List.of("on", "off").contains(light.state()))) {
            return Selection.question("Не вижу, что сейчас с тем светом. Что именно погасить?");
        }
        var on = lights.stream().filter(light -> "on".equals(light.state())).toList();
        if (on.isEmpty()) {
            return Selection.reply("Тот свет уже погашен.");
        }
        return turnOff(on, "Погасила.");
    }

    private Selection turnOff(List<LlmEntityContext> lights, String answer) {
        var actions = lights.stream().map(light -> new LlmPlan.Action(light.entityId(), "turn_off", Map.of())).toList();
        return new Selection(lights, null, new LlmPlan(PlanType.ACTION, answer, actions), 0);
    }

    private boolean hasUnresolvedLocation(String command, List<LlmEntityContext> entities) {
        var direct = DIRECT.matcher(command);
        if (!direct.matches()) {
            return false;
        }
        var location = LOCATION_SUFFIX.matcher(direct.group(2));
        if (!location.matches()) {
            return false;
        }
        String place = inflected(location.group(2));
        return entities.stream().flatMap(this::names).noneMatch(name -> containsAny(inflected(name), place));
    }

    private static boolean answersPreviousQuestion(String command, List<LlmConversationTurn> history) {
        return !history.isEmpty() && history.getLast().assistantResponse().type() == PlanType.CLARIFICATION
                && !command.matches("^(?:(?:рин|пожалуйста) )*(?:включи|выключи|сделай|зажги|погаси|как"
                        + "|(?:какая|какой|что)(?! нибудь))(?: .*|$)");
    }

    private List<String> explicitRooms(String search, List<LlmEntityContext> entities, Map<String, String> rooms) {
        Map<String, String> names = new LinkedHashMap<>(rooms);
        Stream.concat(rooms.values().stream(), Stream.concat(settings.clientRooms().values().stream(),
                        entities.stream().map(LlmEntityContext::room)))
                .filter(Objects::nonNull).filter(name -> !name.isBlank())
                .forEach(name -> names.putIfAbsent(name, name));
        Map<String, Integer> matches = new LinkedHashMap<>();
        names.forEach((name, room) -> {
            int score = phraseScore(search, inflected(name));
            if (score > 0) {
                matches.merge(room, score, Math::max);
            }
        });
        int best = matches.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        return matches.entrySet().stream().filter(entry -> entry.getValue() == best)
                .map(Map.Entry::getKey).toList();
    }

    private Stream<String> names(LlmEntityContext entity) {
        return Stream.concat(Stream.of(entity.name()), entity.aliases().stream());
    }

    private LlmEntityContext brightnessOnly(LlmEntityContext entity) {
        return entity.withActions("on".equals(entity.state()) && entity.currentValues().containsKey(BRIGHTNESS_PERCENT)
                ? entity.actions().stream().filter(action -> SET_BRIGHTNESS.equals(action.code())).toList()
                : List.of());
    }

    private static int brightnessDirection(String command) {
        String text = command.replaceFirst("^(?:(?:рин|пожалуйста) )+", "");
        if (!text.matches("^(сделай|сделайте|чуть|немного|ярче|темнее|убавь|прибавь)(?: .*|$)")) {
            return 0;
        }
        if (containsAny(text, "темнее")) {
            return -1;
        }
        return containsAny(text, "ярче") ? 1 : 0;
    }

    private static String unavailableReason(LlmEntityContext entity) {
        if (entity.actions().isEmpty()) {
            return switch (entity.state()) {
                case "missing" -> "Устройство отсутствует в Home Assistant.";
                case "unavailable" -> "Устройство недоступно.";
                case "unknown" -> "Состояние устройства неизвестно.";
                default -> null;
            };
        }
        return null;
    }

    private static boolean inRoom(LlmEntityContext entity, String room) {
        return entity.room() != null && inflected(entity.room()).equals(inflected(room));
    }

    private static int phraseScore(String text, String phrase) {
        return !phrase.isEmpty() && containsAny(text, phrase) ? phrase.split(" ").length : 0;
    }

    private static boolean containsAny(String text, String... phrases) {
        String whole = " " + text + " ";
        return Arrays.stream(phrases).anyMatch(phrase -> whole.contains(" " + phrase + " "));
    }

    private static String words(String text) {
        return WORD_SEPARATOR.matcher(text.toLowerCase(Locale.ROOT).replace('ё', 'е')).replaceAll(" ").strip();
    }

    private static String inflected(String text) {
        return Arrays.stream(words(text).split(" "))
                .map(word -> CASE_ENDING.matcher(word).replaceFirst("$1"))
                .collect(Collectors.joining(" "));
    }

    public record Selection(List<LlmEntityContext> entities, String roomHint, LlmPlan plan, int brightnessDirection) {
        private static Selection reply(String reply) {
            return new Selection(List.of(), null, new LlmPlan(PlanType.READ, reply, List.of()), 0);
        }

        private static Selection question(String question) {
            return new Selection(List.of(), null, new LlmPlan(PlanType.CLARIFICATION, question, List.of()), 0);
        }

        public boolean accepts(List<HomeAssistantActionPayload> actions) {
            if (brightnessDirection == 0) {
                return true;
            }
            return actions.stream().allMatch(action -> {
                var target = entities.stream().filter(entity -> entity.entityId().equals(action.entityId()))
                        .findFirst().orElseThrow();
                Number current = (Number) target.currentValues().get(BRIGHTNESS_PERCENT);
                Number requested = (Number) action.parameters().get(BRIGHTNESS_PERCENT);
                return requested.doubleValue() > 0
                        && Double.compare(requested.doubleValue(), current.doubleValue()) == brightnessDirection;
            });
        }
    }
}
