package ru.reik.smarthome.orchestrator.dto.assistant;

import ru.reik.smarthome.orchestrator.dto.homeassistant.HomeAssistantActionPayload;

import java.util.List;

public record AssistantResponse(
        PlanType type,
        String answer,
        List<HomeAssistantActionPayload> actions
) {
    public AssistantResponse {
        answer = answer == null ? "" : answer;
        actions = actions == null ? List.of() : List.copyOf(actions);
        boolean hasActions = !actions.isEmpty();
        if (type == null || hasActions != (type == PlanType.ACTION)) {
            throw new IllegalArgumentException("Plan type does not match actions");
        }
    }

    public static AssistantResponse text(String answer) {
        return new AssistantResponse(PlanType.READ, answer, List.of());
    }

    public static AssistantResponse clarification(String question) {
        return new AssistantResponse(PlanType.CLARIFICATION, question, List.of());
    }

    public static AssistantResponse withAction(String answer, HomeAssistantActionPayload action) {
        return withActions(answer, List.of(action));
    }

    public static AssistantResponse withActions(String answer, List<HomeAssistantActionPayload> actions) {
        return new AssistantResponse(PlanType.ACTION, answer, actions);
    }
}
