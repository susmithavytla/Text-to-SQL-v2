package com.example.texttosql.dto;

import java.util.List;

public record QueryResult(
        List<String> columns, List<List<Object>> rows, int rowCount, boolean truncated) {}
