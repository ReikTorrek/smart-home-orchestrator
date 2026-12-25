package ru.reik.smarthome.orchestrator.service.llm.context;

import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationKey;
import ru.reik.smarthome.orchestrator.dto.llm.LlmConversationTurn;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

@Component
@Primary
@Profile("postgres")
public record PostgresLlmConversationStore(JdbcTemplate jdbc, ObjectMapper json,
                                           InMemoryLlmConversationStore temporary) implements LlmConversationStore {
    @Override
    public List<LlmConversationTurn> get(LlmConversationKey key) {
        if (key.userId() == null) {
            return temporary.get(key);
        }
        var turns = jdbc.query("""
                SELECT turn FROM rin_memory.conversation_turn
                WHERE user_id = ? AND channel = ? AND conversation_id = ?
                ORDER BY id DESC LIMIT ?
                """, (row, index) -> json.readValue(row.getString(1), LlmConversationTurn.class),
                key.userId(), key.clientType().name(), key.conversationId(), MAX_TURNS);
        return List.copyOf(turns.reversed());
    }

    @Override
    public void append(LlmConversationKey key, LlmConversationTurn turn) {
        if (key.userId() == null) {
            temporary.append(key, turn);
            return;
        }
        jdbc.update("""
                INSERT INTO rin_memory.conversation_turn (user_id, channel, conversation_id, turn)
                VALUES (?, ?, ?, ?::jsonb)
                """, key.userId(), key.clientType().name(), key.conversationId(), json.writeValueAsString(turn));
    }

    @Override
    public void clear(LlmConversationKey key) {
        if (key.userId() == null) {
            temporary.clear(key);
            return;
        }
        jdbc.update("""
                DELETE FROM rin_memory.conversation_turn
                WHERE user_id = ? AND channel = ? AND conversation_id = ?
                """, key.userId(), key.clientType().name(), key.conversationId());
    }
}
