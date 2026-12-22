package ru.reik.smarthome.orchestrator.service.llm;

import org.springframework.stereotype.Component;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantContextProperties;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationTurn;
import ru.reik.smarthome.orchestrator.dto.llm.LlmEntityContext;
import ru.reik.smarthome.orchestrator.dto.llm.LlmExecutionResult;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Component
public class LlmCandidateSelector {
    private static final Pattern WORD_SEPARATOR = Pattern.compile("[^\\p{L}\\p{N}]+");
    // shortcut: common Russian endings cover household names, use configured aliases for irregular forms.
    private static final Pattern CASE_ENDING = Pattern.compile(
            "^([а-я]{3,}?)(?:иями|ями|ами|ого|его|ему|ому|ыми|ими|ую|юю|ая|яя|ое|ее|ые|ие|ий|ый|ой|ей|ом|ем|ах|ях|ов|ев|ам|ям|им|ым|а|я|у|ю|е|ы|и|о|й)$");
    // shortcut: recognize common locative endings, and use HA room names for exact identification.
    private static final Pattern LOCATION_SUFFIX = Pattern.compile("(?:^| )(?:в|на) ((?:[а-я]+ ){0,2}[а-я]{2,}(?:е|ой|ей|у))$");
    private static final String SET_BRIGHTNESS = "set_brightness";
    private static final String BRIGHTNESS_PERCENT = "brightness_pct";

    private final AssistantContextProperties settings;

    public LlmCandidateSelector(AssistantContextProperties settings) {
        this.settings = settings;
    }

    public Selection select(AssistantRequest request, List<LlmConversationTurn> history,
                            List<LlmEntityContext> entities, Map<String, String> rooms) {
        String command = words(request.text()).replaceFirst(" и (?:все|больше ничего)$", "");
        String isolatedBrightness = command.replaceFirst(" (?:и )?не (?:меняй|трогай) (?:цвет|цвета)$", "");
        if (brightnessDirection(isolatedBrightness) != 0) {
            command = isolatedBrightness;
        }
        String search = inflected(command);
        boolean group = containsAny(command, "весь", "вся", "все", "всю", "всех", "оба", "обе");
        boolean wholeHouse = containsAny(command, "по всему дому", "во всем доме", "во всех комнатах",
                "по всем комнатам", "по всей квартире", "во всей квартире", "везде")
                || group && containsAny(command, "в доме", "в квартире");
        boolean compound = containsAny(command, "и", "затем", "потом", "кроме");
        List<String> explicitRooms = wholeHouse ? List.of() : explicitRooms(search, entities, rooms, compound);
        if (!wholeHouse && explicitRooms.isEmpty() && hasUnresolvedLocation(command, entities)) {
            return Selection.reply("Не нашла указанное место. Как называется комната или устройство?");
        }
        String terminalRoom = request.clientId() == null ? null : settings.clientRooms().get(request.clientId());
        if (terminalRoom != null) {
            terminalRoom = rooms.getOrDefault(terminalRoom, terminalRoom);
        }
        List<LlmEntityContext> scoped = explicitRooms.isEmpty() ? entities : entities.stream()
                .filter(entity -> explicitRooms.stream().anyMatch(room -> inRoom(entity, room)))
                .toList();
        if (scoped.isEmpty()) {
            return Selection.reply(explicitRooms.isEmpty() ? "В каталоге пока нет устройств умного дома."
                    : "Не нашла устройств в указанной комнате.");
        }
        String roomHint = wholeHouse ? null : explicitRooms.isEmpty() ? terminalRoom : String.join(", ", explicitRooms);
        boolean answeringQuestion = answersPreviousQuestion(command, history);
        if (compound) {
            return new Selection(scoped, roomHint, null, 0, answeringQuestion || refersToPrevious(command));
        }

        int brightnessDirection = brightnessDirection(command);
        List<LlmEntityContext> named = strongestMatches(search, scoped);
        if (answeringQuestion && !explicitRooms.isEmpty() && named.isEmpty()) {
            search = inflected(history.getLast().userMessage());
            named = strongestMatches(search, scoped);
        }
        boolean continuation = refersToPrevious(command) || brightnessDirection != 0 && named.isEmpty();
        if (!wholeHouse && explicitRooms.isEmpty()) {
            boolean resolvedReference = false;
            if (continuation && !answeringQuestion && (named.isEmpty() || brightnessDirection != 0 && named.size() > 1)) {
                boolean pronoun = containsAny(command, "ее", "его", "их", "ей", "ему");
                List<String> previous = previousTargets(history, entities, brightnessDirection != 0, pronoun);
                List<LlmEntityContext> linked = (named.isEmpty() ? entities : named).stream()
                        .filter(entity -> previous.contains(entity.entityId())).toList();
                if (named.isEmpty() && linked.isEmpty()) {
                    return Selection.reply(previous.isEmpty() ? "Какое устройство ты имеешь в виду?"
                            : "Устройство из предыдущей команды больше отсутствует в каталоге.");
                }
                if (named.isEmpty() && previous.size() > linked.size()) {
                    return Selection.reply("Какое устройство из предыдущей команды ты имеешь в виду?");
                }
                if (!linked.isEmpty()) {
                    named = linked;
                    roomHint = null;
                    resolvedReference = true;
                }
            }
            if (!resolvedReference && terminalRoom != null) {
                String preferredRoom = terminalRoom;
                List<LlmEntityContext> nearby = named.stream().filter(entity -> inRoom(entity, preferredRoom)).toList();
                if (!nearby.isEmpty()) {
                    named = nearby;
                }
            }
        }
        if (named.isEmpty() && !explicitRooms.isEmpty() && !strongestMatches(search, entities).isEmpty()) {
            return Selection.reply("Не нашла подходящего устройства в указанной комнате.");
        }
        if (!group && !wholeHouse && named.size() > 1) {
            return Selection.reply(clarifyingQuestion(named));
        }
        if (named.size() == 1) {
            String reason = unavailableReason(named.getFirst());
            if (reason != null) {
                return Selection.reply(reason);
            }
        }
        List<LlmEntityContext> candidates = named.isEmpty() ? scoped : named;
        if (brightnessDirection != 0) {
            candidates = candidates.stream().map(this::brightnessOnly).toList();
            if (candidates.stream().allMatch(entity -> entity.actions().isEmpty())) {
                return Selection.reply("Не удалось определить текущую яркость подходящего устройства.");
            }
        }
        return new Selection(candidates, roomHint, null, brightnessDirection, answeringQuestion || continuation);
    }

    private boolean hasUnresolvedLocation(String command, List<LlmEntityContext> entities) {
        var ending = LOCATION_SUFFIX.matcher(command.replaceFirst(" пожалуйста$", ""));
        if (!ending.find() || containsAny(command, "на рассвете", "на закате", "на восходе", "на паузу")) {
            return false;
        }
        String location = inflected(ending.group().strip());
        String search = inflected(command);
        return entities.stream().flatMap(this::names)
                .map(LlmCandidateSelector::inflected)
                .noneMatch(name -> containsAny(name, location) && phraseScore(search, name) > 0);
    }

    private static boolean refersToPrevious(String command) {
        return containsAny(command, "ее", "его", "их", "ей", "ему", "еще", "верни",
                "ту же", "тот же", "так же", "как раньше");
    }

    private static boolean answersPreviousQuestion(String command, List<LlmConversationTurn> history) {
        return !history.isEmpty() && history.getLast().assistantResponse().answer().strip().endsWith("?")
                && command.split(" ").length <= 4
                && !command.matches("^(включи|выключи|сделай|зажги|погаси|какая|какой|что|как)(?: .*|$)");
    }

    private List<String> explicitRooms(String search, List<LlmEntityContext> entities, Map<String, String> rooms,
                                       boolean compound) {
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
        return matches.entrySet().stream().filter(entry -> compound || entry.getValue() == best)
                .map(Map.Entry::getKey).toList();
    }

    private List<LlmEntityContext> strongestMatches(String search, List<LlmEntityContext> entities) {
        int best = 0;
        var matches = new ArrayList<LlmEntityContext>();
        for (LlmEntityContext entity : entities) {
            int score = nameScore(search, entity);
            if (score > best) {
                best = score;
                matches.clear();
            }
            if (score > 0 && score == best) {
                matches.add(entity);
            }
        }
        return matches;
    }

    private int nameScore(String search, LlmEntityContext entity) {
        int score = "light".equals(entity.domain()) && containsAny(search, "свет") ? 1 : 0;
        for (String name : names(entity).toList()) {
            String phrase = inflected(name);
            score = Math.max(score, phraseScore(search, phrase));
            if ((containsAny(search, "лент") && containsAny(phrase, "лент"))
                    || (containsAny(search, "ламп") && containsAny(phrase, "ламп"))) {
                score = Math.max(score, 1);
            }
        }
        return score;
    }

    private Stream<String> names(LlmEntityContext entity) {
        return Stream.concat(Stream.of(entity.name()), entity.aliases().stream());
    }

    private List<String> previousTargets(List<LlmConversationTurn> history, List<LlmEntityContext> entities,
                                         boolean brightness, boolean pronoun) {
        Map<String, LlmEntityContext> current = entities.stream()
                .collect(Collectors.toMap(LlmEntityContext::entityId, Function.identity()));
        for (LlmConversationTurn turn : history.reversed()) {
            if (turn.executionResult() == null) {
                continue;
            }
            List<String> ids = turn.executionResult().actions().stream()
                    .map(LlmExecutionResult.ActionResult::entityId)
                    .filter(id -> !brightness || canReferToBrightness(id, current.get(id)))
                    .distinct().toList();
            if (!ids.isEmpty() || pronoun && !turn.executionResult().actions().isEmpty()) {
                return ids;
            }
        }
        return List.of();
    }

    private boolean canReferToBrightness(String id, LlmEntityContext entity) {
        return id.startsWith("light.") && (entity == null || unavailableReason(entity) != null
                || entity.actions().stream().anyMatch(action -> SET_BRIGHTNESS.equals(action.code())));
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

    private static String clarifyingQuestion(List<LlmEntityContext> candidates) {
        List<String> rooms = candidates.stream().map(LlmEntityContext::room).filter(Objects::nonNull).distinct().toList();
        if (rooms.size() == candidates.size()) {
            return "В какой комнате: %s?".formatted(String.join(" или ", rooms));
        }
        List<String> names = candidates.stream().map(LlmEntityContext::name).distinct().toList();
        return names.size() == candidates.size() ? "Какое устройство: %s?".formatted(String.join(" или ", names))
                : "Уточни название устройства или комнату?";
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

    public record Selection(List<LlmEntityContext> entities, String roomHint, String reply, int brightnessDirection,
                            boolean useHistory) {
        private static Selection reply(String reply) {
            return new Selection(List.of(), null, reply, 0, false);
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
