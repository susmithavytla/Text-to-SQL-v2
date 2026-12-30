package com.example.texttosql.dto;

import java.util.List;
import java.util.Map;

public record QuestionResponse(
        String requestId,
        String status,
        int httpStatus,
        String code,
        String message,
        String model,
        String domainId,
        Integer version,
        String originalQuestion,
        String normalizedQuestion,
        Interpretation interpretation,
        String sql,
        Map<String, Object> parameters,
        List<String> tablesUsed,
        List<String> relationshipsUsed,
        List<String> businessDefinitionsApplied,
        QueryResult result,
        Explanation explanation,
        Score confidence,
        Score relevance,
        List<String> warnings,
        Execution execution,
        String conversationId,
        List<String> followUpExamples) {

    public record Interpretation(
            List<String> metrics,
            List<String> dimensions,
            List<String> filters,
            String period,
            List<String> assumptions) {}

    public record Explanation(
            String queryRationale, String resultSummary, List<String> limitations) {}

    public record Score(
            double score,
            String level,
            Map<String, Double> factors,
            List<String> reasonCodes,
            String explanation) {}

    public record Execution(
            long durationMs,
            int returnedRows,
            boolean truncated,
            boolean executed,
            boolean sqlValidated,
            int modelCalls,
            boolean cacheHit,
            String cacheType,
            int embeddingCalls) {}
}
