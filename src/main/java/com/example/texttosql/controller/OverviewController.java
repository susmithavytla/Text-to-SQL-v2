package com.example.texttosql.controller;

import com.example.texttosql.exception.ApiErrors;
import com.example.texttosql.security.QuestionUsers;
import com.example.texttosql.service.question.OverviewService;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class OverviewController {
    private final QuestionUsers users;
    private final OverviewService service;

    OverviewController(QuestionUsers users, OverviewService service) {
        this.users = users;
        this.service = service;
    }

    @GetMapping("/api/questions/overview")
    ResponseEntity<?> overview(HttpServletRequest request, Authentication actor) {
        if (request.getQueryString() != null
                || request.getContentLengthLong() > 0
                || request.getHeader("Transfer-Encoding") != null)
            return ApiErrors.error(
                    400, "INVALID_REQUEST", "request", "This view accepts no parameters.");
        var result = service.load(users.resolve(actor));
        return result.isEmpty()
                ? ResponseEntity.noContent().build()
                : ResponseEntity.ok(result.get());
    }
}
