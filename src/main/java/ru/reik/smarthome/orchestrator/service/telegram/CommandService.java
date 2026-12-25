package ru.reik.smarthome.orchestrator.service.telegram;

import org.springframework.stereotype.Service;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantHandlerResult;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantRequest;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.smarthome.CatalogRefreshResult;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeEntity;
import ru.reik.smarthome.orchestrator.service.CatalogService;
import ru.reik.smarthome.orchestrator.service.llm.LlmPlanningService;
import ru.reik.smarthome.orchestrator.service.llm.context.UserFactStore;
import ru.reik.smarthome.orchestrator.service.llm.context.UserFactStore.Kind;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
public class CommandService {

    private final CatalogService catalogService;
    private final ObjectMapper objectMapper;
    private final LlmPlanningService llmPlanningService;
    private final Optional<UserFactStore> memory;
    private static final String MEMORY_HELP = """
            /memory alias рабочий свет = light.example
            /memory preference работа = яркость 70%
            /memory forget alias рабочий свет
            /memory forget preference работа""";

    public CommandService(
            CatalogService catalogService,
            ObjectMapper objectMapper, LlmPlanningService llmPlanningService, Optional<UserFactStore> memory
    ) {
        this.catalogService = catalogService;
        this.objectMapper = objectMapper;
        this.llmPlanningService = llmPlanningService;
        this.memory = memory;
    }

    public AssistantHandlerResult handle(AssistantRequest request) {
        String text = request.text();

        if (text == null || text.isBlank()) {
            AssistantResponse response = AssistantResponse.text("Пустая команда.");

            return AssistantHandlerResult.skip(response);
        }

        String command = text.strip().split("\\s+", 2)[0];

        return switch (command) {
            case "/ha_entities"        -> handleHomeAssistantEntities();
            case "/ha_do"              -> handleHomeAssistantDo(text);
            case "/ha_refresh"         -> handleHomeAssistantRefresh();
            case "/clear_conversation" -> clearConversation(request);
            case "/memory"             -> AssistantHandlerResult.skip(AssistantResponse.text(memoryCommand(request)));
            default                    -> llmPlanningService.createPlan(request);
        };
    }

    private String memoryCommand(AssistantRequest request) {
        String user = request.userId();
        if (user == null) {
            return "Память доступна только владельцу в личном чате.";
        }
        if (memory.isEmpty()) {
            return "Долговременная память отключена. Нужен профиль postgres.";
        }
        var store = memory.get();
        String args = request.text().strip().substring("/memory".length()).strip();
        if (args.isEmpty()) {
            var facts = store.get(user);
            var result = new StringBuilder("Личная память\n");
            facts.aliases().forEach((name, value) -> result.append("alias ").append(name).append(" = ").append(value).append('\n'));
            facts.preferences().forEach((name, value) -> result.append("preference ").append(name).append(" = ").append(value).append('\n'));
            return result.append("\nПримеры команд\n").append(MEMORY_HELP).toString();
        }
        boolean forget = args.startsWith("forget ");
        String[] parts = args.replaceFirst("^forget ", "").strip().split("\\s+", 2);
        if (parts.length != 2 || !(parts[0].equals("alias") || parts[0].equals("preference"))) {
            return MEMORY_HELP;
        }
        Kind kind = parts[0].equals("alias") ? Kind.ALIAS : Kind.PREFERENCE;
        String[] entry = parts[1].split("=", 2);
        String name = entry[0].strip().toLowerCase(Locale.ROOT);
        if (!name.matches("[\\p{L}\\p{N}][\\p{L}\\p{N} ._-]{0,63}")) {
            return "Название должно содержать от 1 до 64 символов без специальных знаков.";
        }
        if (forget && entry.length == 1) {
            return store.delete(user, kind, name) ? "Удалила запись." : "Запись не найдена.";
        }
        if (forget || entry.length != 2) {
            return MEMORY_HELP;
        }
        String value = entry[1].strip();
        if (value.isBlank() || value.length() > 256 || value.chars().anyMatch(Character::isISOControl)) {
            return "Укажи значение одной строкой до 256 символов.";
        }
        if (kind == Kind.ALIAS && catalogService.getEntities().stream().noneMatch(e -> e.entityId().equals(value))) {
            return "Устройство отсутствует в каталоге. Проверь /ha_entities.";
        }
        store.put(user, kind, name, value);
        return "Запомнила.";
    }

    private AssistantHandlerResult clearConversation(AssistantRequest request) {
        llmPlanningService.clearConversation(request);

        return AssistantHandlerResult.skip(AssistantResponse.text("Разговор почищен"));
    }

    private AssistantHandlerResult handleHomeAssistantEntities() {
        List<SmartHomeEntity> entities = catalogService.getEntities();

        if (entities.isEmpty()) {
            AssistantResponse response = AssistantResponse.text("Каталог Home Assistant пока пуст. Попробуй чуть позже, или обновите каталог вручную");

            return AssistantHandlerResult.skip(response);
        }

        AssistantResponse response = AssistantResponse.text(entities.stream()
                .map(SmartHomeEntity::formatEntity)
                .collect(Collectors.joining("\n\n")));

        return AssistantHandlerResult.skip(response);
    }

    private AssistantHandlerResult handleHomeAssistantDo(String command) {
        String[] parts = command.trim().split("\\s+", 4);

        if (parts.length < 3) {
            AssistantResponse response = AssistantResponse.text("""
                Использование:
                /ha_do <entity_id> <action_code> [parameters_json]

                Примеры:
                /ha_do light.zb_5 turn_on
                /ha_do light.zb_5 set_brightness {"brightness_pct":35}
                """);

            return AssistantHandlerResult.skip(response);
        }

        try {
            Map<String, Object> parameters = Map.of();

            if (parts.length == 4) {
                parameters = objectMapper.readValue(
                        parts[3],
                        new TypeReference<>() {
                        }
                );
            }

            HomeAssistantActionPayload payload = new HomeAssistantActionPayload(parts[1], parts[2], parameters);
            AssistantResponse response = AssistantResponse.withAction(
                    "",
                    payload
            );

            return AssistantHandlerResult.save(response);
        } catch (RuntimeException exception) {
            return AssistantHandlerResult.skip(AssistantResponse.text("Не удалось разобрать параметры команды /ha_do."));
        }
    }

    private AssistantHandlerResult handleHomeAssistantRefresh() {
        CatalogRefreshResult refreshResult = catalogService.refresh();

        return AssistantHandlerResult.skip(AssistantResponse.text(refreshResult.formattedForTelegram()));
    }

}
