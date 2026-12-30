package com.example.texttosql.dto;

public record ErrorBody(String code, String message, String path, String requestId) {}
