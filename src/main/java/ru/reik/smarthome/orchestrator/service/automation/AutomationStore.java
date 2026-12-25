package ru.reik.smarthome.orchestrator.service.automation;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.reik.smarthome.orchestrator.config.assistant.MemoryBindings;
import ru.reik.smarthome.orchestrator.dto.llm.LlmExecutionResult;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

@Component
@Profile("postgres")
public record AutomationStore(JdbcTemplate jdbc, ObjectMapper json, MemoryBindings owner) {
    record Entry(long id, String status, AutomationRule rule) {}

    long draft(AutomationRule rule, Long replaces) {
        // Editing retires the old confirmation number atomically.
        return jdbc.queryForObject("""
                WITH retired AS (
                    UPDATE rin_memory.automation SET status = 'DISABLED'
                    WHERE user_id = ? AND id = ? AND status = 'DRAFT' RETURNING id
                )
                INSERT INTO rin_memory.automation (user_id, rule)
                SELECT ?, ?::jsonb WHERE ?::bigint IS NULL OR EXISTS (SELECT FROM retired)
                RETURNING id
                """, Long.class, owner.ownerId(), replaces, owner.ownerId(), json.writeValueAsString(rule), replaces);
    }

    List<Entry> list() {
        return jdbc.query("""
                SELECT id, status, rule FROM rin_memory.automation
                WHERE user_id = ? AND status <> 'DISABLED' ORDER BY id
                """, (rs, i) -> new Entry(rs.getLong(1), rs.getString(2),
                json.readValue(rs.getString(3), AutomationRule.class)), owner.ownerId());
    }

    Optional<Entry> find(long id) {
        return list().stream().filter(entry -> entry.id() == id).findFirst();
    }

    boolean change(long id, boolean activate) {
        return jdbc.update("""
                UPDATE rin_memory.automation SET status = ?
                WHERE user_id = ? AND id = ? AND (status = 'DRAFT' OR (NOT ? AND status = 'ACTIVE'))
                """, activate ? "ACTIVE" : "DISABLED", owner.ownerId(), id, activate) == 1;
    }

    boolean claim(long id, String eventKey) {
        // Commit before calling HA. A crash or timeout leaves UNKNOWN and cannot replay the action.
        return jdbc.update("""
                INSERT INTO rin_memory.automation_run (rule_id, event_key)
                SELECT id, ? FROM rin_memory.automation WHERE user_id = ? AND id = ? AND status = 'ACTIVE'
                ON CONFLICT DO NOTHING
                """, eventKey, owner.ownerId(), id) == 1;
    }

    void finish(long id, String eventKey, String outcome, LlmExecutionResult result) {
        jdbc.update("""
                UPDATE rin_memory.automation_run SET outcome = ?, result = ?::jsonb
                WHERE rule_id = ? AND event_key = ?
                """, outcome, result == null ? null : json.writeValueAsString(result), id, eventKey);
    }

    List<String> history(long id, String zone) {
        return jdbc.query("""
                SELECT to_char(started_at AT TIME ZONE ?, 'DD.MM.YYYY HH24:MI:SS'), outcome, result
                FROM rin_memory.automation_run JOIN rin_memory.automation ON id = rule_id
                WHERE user_id = ? AND rule_id = ? ORDER BY started_at DESC LIMIT 10
                """, (rs, i) -> {
            String result = rs.getString(3);
            String details = result == null ? "" : "\n" + String.join("\n",
                    json.readValue(result, LlmExecutionResult.class).actions().stream()
                            .map(a -> a.entityId() + " → " + a.status()).toList());
            return rs.getString(1) + " " + rs.getString(2) + details;
        }, zone, owner.ownerId(), id);
    }
}
