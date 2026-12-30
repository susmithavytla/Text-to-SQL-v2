package com.example.texttosql.controller;

import com.example.texttosql.dto.SessionInfo;

import jakarta.servlet.http.HttpSession;

import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** The browser receives a CSRF token and the signed-in identity, never internal scope IDs. */
@RestController
public class SessionController {
    @GetMapping("/api/session")
    public SessionInfo current(Authentication user, CsrfToken csrf, HttpSession session) {
        if (user == null) {
            return new SessionInfo(false, "", "", "/login.html", csrf.getToken(), 0);
        }
        var role =
                user.getAuthorities().stream()
                        .map(authority -> authority.getAuthority())
                        .filter(name -> name.startsWith("ROLE_"))
                        .map(name -> name.substring("ROLE_".length()))
                        .findFirst()
                        .orElseThrow();
        return new SessionInfo(
                true,
                user.getName(),
                role,
                "ADMIN".equals(role) ? "/" : "/ask.html",
                csrf.getToken(),
                session.getMaxInactiveInterval());
    }
}
