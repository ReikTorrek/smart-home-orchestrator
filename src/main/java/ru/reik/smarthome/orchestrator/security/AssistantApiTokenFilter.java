package ru.reik.smarthome.orchestrator.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NonNull;
import org.springframework.web.filter.OncePerRequestFilter;
import ru.reik.smarthome.orchestrator.config.assistant.AssistantApiProperties;
import ru.reik.smarthome.orchestrator.config.assistant.MemoryBindings;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

public class AssistantApiTokenFilter extends OncePerRequestFilter
{
    private static final String BEARER_PREFIX = "Bearer ";
    public static final String MEMORY_USER = "assistant.memory.user";

    private final AssistantApiProperties properties;
    private final MemoryBindings bindings;

    public AssistantApiTokenFilter(AssistantApiProperties properties, MemoryBindings bindings) {
        if (properties.authToken().equals(bindings.voiceToken())) {
            throw new IllegalArgumentException("Owner and shared tokens must differ");
        }
        this.properties = properties;
        this.bindings = bindings;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull FilterChain filterChain
    ) throws ServletException, IOException {

        String authorization = request.getHeader("Authorization");

        if (authorization == null || !authorization.startsWith(BEARER_PREFIX)) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }

        String token = authorization.substring(BEARER_PREFIX.length());

        if (bindings.voiceToken() != null && !bindings.voiceToken().isBlank()
                && MessageDigest.isEqual(bindings.voiceToken().getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8))) {
            request.setAttribute(MEMORY_USER, bindings.ownerId());
        } else if (!properties.authToken().equals(token)) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }

        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) throws ServletException {
        return !request.getRequestURI().startsWith("/api/v1/assistant");
    }
}
