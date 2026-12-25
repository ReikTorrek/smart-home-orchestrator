package ru.reik.smarthome.orchestrator.controller;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.reik.smarthome.orchestrator.dto.UserCommandRequest;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/command")
public class CommandController {
    @PostMapping
    public Map<String, Object> handle(@Valid @RequestBody UserCommandRequest request) {
        return Map.of("answer", "text", "actions", List.of());
    }
}
