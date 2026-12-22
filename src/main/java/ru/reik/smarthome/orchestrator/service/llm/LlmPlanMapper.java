package ru.reik.smarthome.orchestrator.service.llm;

import org.springframework.stereotype.Component;
import ru.reik.smarthome.orchestrator.dto.assistant.AssistantResponse;
import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;
import ru.reik.smarthome.orchestrator.dto.llm.LlmEntityContext;
import ru.reik.smarthome.orchestrator.dto.llm.LlmPlan;
import ru.reik.smarthome.orchestrator.dto.smarthome.SmartHomeAction;
import ru.reik.smarthome.orchestrator.service.homeassistant.HomeAssistantActionValidator;

import java.util.List;

@Component
public class LlmPlanMapper {
    private static final int MAX_ACTIONS = 10;

    private final HomeAssistantActionValidator actionValidator;

    public LlmPlanMapper(HomeAssistantActionValidator actionValidator) {
        this.actionValidator = actionValidator;
    }

    public AssistantResponse map(LlmPlan plan, List<LlmEntityContext> entities) {
        if (plan == null) {
            throw new IllegalArgumentException("Llm plan is null");
        }

        if (plan.actions().size() > MAX_ACTIONS) {
            throw new IllegalArgumentException("Llm plan actions are larger than " + MAX_ACTIONS);
        }

        List<HomeAssistantActionPayload> actions = plan.actions().stream()
                .map(action -> mapAction(action, entities))
                .toList();

        return AssistantResponse.withActions(
                normalizeAnswer(plan.answer(), actions.isEmpty()),
                actions
        );
    }

    private HomeAssistantActionPayload mapAction(LlmPlan.Action planAction, List<LlmEntityContext> entities) {
        LlmEntityContext entity = entities.stream()
                .filter(item -> item.entityId().equals(planAction.entityId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Entity is outside the request context"));
        SmartHomeAction action = findAction(entity, planAction.actionCode());
        actionValidator.validate(action, planAction.parameters());

        return new HomeAssistantActionPayload(
                entity.entityId(),
                action.code(),
                planAction.parameters()
        );
    }

    private SmartHomeAction findAction(LlmEntityContext entity, String actionCode) {
        return entity.actions().stream()
                .filter(action -> action.code().equals(actionCode))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("No action with code " + actionCode));
    }

    private String normalizeAnswer(String answer, boolean noActions) {
        if (answer == null || answer.isBlank()) {
            if (noActions) {
                throw new IllegalArgumentException("Empty plan has no answer");
            }
            return "";
        }

        return answer.trim();
    }
}
