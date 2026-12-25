package ru.reik.smarthome.orchestrator.service.llm.context;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

@Component
@Profile("postgres")
public record UserFactStore(JdbcTemplate jdbc) {
    public enum Kind { ALIAS, PREFERENCE }

    public record Facts(Map<String, String> aliases, Map<String, String> preferences) {
        public static final Facts EMPTY = new Facts(Map.of(), Map.of());
    }

    public Facts get(String userId) {
        Map<String, String> aliases = new LinkedHashMap<>();
        Map<String, String> preferences = new LinkedHashMap<>();
        jdbc.query("SELECT kind, name, value FROM rin_memory.user_fact WHERE user_id = ? ORDER BY name",
                row -> {
                    var target = Kind.valueOf(row.getString("kind")) == Kind.ALIAS ? aliases : preferences;
                    target.put(row.getString("name"), row.getString("value"));
                }, userId);
        return new Facts(aliases, preferences);
    }

    public void put(String userId, Kind kind, String name, String value) {
        jdbc.update("""
                INSERT INTO rin_memory.user_fact (user_id, kind, name, value) VALUES (?, ?, ?, ?)
                ON CONFLICT (user_id, kind, name) DO UPDATE SET value = excluded.value
                """, userId, kind.name(), name, value);
    }

    public boolean delete(String userId, Kind kind, String name) {
        return jdbc.update("DELETE FROM rin_memory.user_fact WHERE user_id = ? AND kind = ? AND name = ?",
                userId, kind.name(), name) > 0;
    }
}
