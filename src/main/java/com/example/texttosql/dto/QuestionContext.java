package com.example.texttosql.dto;

import java.util.List;

public record QuestionContext(
        String username,
        String role,
        String domainId,
        String model,
        Integer version,
        List<String> examples) {}
