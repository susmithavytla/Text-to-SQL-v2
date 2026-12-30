package com.example.texttosql.controller;

import com.example.texttosql.dto.QuestionContext;
import com.example.texttosql.dto.QuestionRequest;
import com.example.texttosql.exception.ApiErrors;
import com.example.texttosql.security.QuestionUsers;
import com.example.texttosql.service.question.QuestionService;
import com.example.texttosql.web.RequestTrace;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;

@RestController
@RequestMapping("/api/questions")
public class QuestionController {
    private final QuestionService service;
    private final QuestionUsers users;
    private final JsonMapper json;

    public QuestionController(QuestionService service, QuestionUsers users, JsonMapper json) {
        this.service = service;
        this.users = users;
        this.json = json;
    }

    @GetMapping("/context")
    public QuestionContext context(Authentication actor) {
        return service.context(users.resolve(actor));
    }

    @PostMapping(consumes = "application/json")
    public ResponseEntity<?> ask(HttpServletRequest request, Authentication actor)
            throws IOException {
        byte[] body = request.getInputStream().readNBytes(8193);
        if (body.length > 8192)
            return ApiErrors.error(413, "TOO_LARGE", "body", "Question payload exceeds 8 KiB.");
        QuestionRequest q;
        try {
            q = json.readValue(body, QuestionRequest.class);
        } catch (JacksonException bad) {
            return ApiErrors.error(
                    400,
                    "INVALID_JSON",
                    "body",
                    "Send domainId, question and an optional conversationId as strings.");
        }
        if (q == null || q.domainId() == null || q.domainId().isBlank() || q.question() == null)
            return ApiErrors.error(
                    400, "MISSING_FIELDS", "body", "Provide a domainId and question.");
        var session = request.getSession(false);
        var response =
                service.ask(
                        users.resolve(actor),
                        q.domainId(),
                        q.question(),
                        RequestTrace.id(),
                        q.conversationId(),
                        session == null ? null : session.getId());
        return ResponseEntity.status(response.httpStatus()).body(response);
    }
}
