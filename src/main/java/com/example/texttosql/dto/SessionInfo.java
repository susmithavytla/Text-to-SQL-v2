package com.example.texttosql.dto;

public record SessionInfo(
        boolean authenticated,
        String username,
        String role,
        String home,
        String csrfToken,
        int idleSeconds) {}
