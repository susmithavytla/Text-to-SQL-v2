package com.example.texttosql.dto;

import java.util.Map;

public record Overview(
        String domainId,
        String role,
        int version,
        Map<String, Object> reports,
        boolean truncated) {}
