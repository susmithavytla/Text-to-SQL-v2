package com.example.texttosql.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.example.texttosql.controller.SessionController;
import com.example.texttosql.security.IdentityDirectory;
import com.example.texttosql.security.LoginPasswords;
import com.example.texttosql.security.QuestionUsers;
import com.example.texttosql.security.SourcePolicy;
import com.example.texttosql.security.UserScope;

import jakarta.servlet.Filter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.method.annotation.CsrfTokenArgumentResolver;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import tools.jackson.databind.json.JsonMapper;

import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/** Run the real browser and Basic security chains against a failing identity directory. */
@SpringJUnitWebConfig(AuthenticationFailureTest.Wiring.class)
class AuthenticationFailureTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebSecurity
    @Import({SecurityConfig.class, LoginPasswords.class, QuestionUsers.class})
    static class Wiring {
        @Bean
        JsonMapper json() {
            return JsonMapper.builder().build();
        }

        @Bean
        IdentityDirectory directory() {
            return mock(IdentityDirectory.class);
        }

        @Bean
        SourcePolicy policy(JsonMapper json) {
            return new SourcePolicy(json, new ClassPathResource("approvals.json"));
        }
    }

    @Autowired
    @Qualifier("springSecurityFilterChain")
    Filter chain;

    @Autowired IdentityDirectory directory;
    @Autowired LoginPasswords passwords;
    @Autowired JsonMapper json;

    private final MockHttpSession session = new MockHttpSession();
    private final String password = UUID.randomUUID().toString();
    private final DataAccessResourceFailureException outage =
            new DataAccessResourceFailureException("private database detail");
    private MockMvc mvc;

    @BeforeEach
    void prepare() {
        reset(directory);
        mvc =
                MockMvcBuilders.standaloneSetup(new SessionController())
                        .setCustomArgumentResolvers(new CsrfTokenArgumentResolver())
                        .addFilters(chain)
                        .build();
    }

    @Test
    void formAndBasicDistinguishAnOutageFromBadCredentials() throws Exception {
        when(directory.findEnabled("employee")).thenThrow(outage);
        String header =
                Base64.getEncoder().encodeToString(("employee:" + password).getBytes(UTF_8));
        for (var request :
                java.util.List.of(
                        post("/login")
                                .session(session)
                                .header("X-CSRF-TOKEN", csrf())
                                .param("username", "employee")
                                .param("password", password),
                        get("/api/questions/context").header("Authorization", "Basic " + header))) {
            var response = mvc.perform(request).andReturn().getResponse();
            assertEquals(503, response.getStatus());
            String body = response.getContentAsString();
            assertEquals("DATABASE_UNAVAILABLE", json.readTree(body).path("code").asString());
            assertFalse(body.contains(password));
            assertFalse(body.contains(outage.getMessage()));
        }
    }

    @Test
    void logoutStillRequiresCsrfAndClearsTheSessionWhenDirectoryIsDown() throws Exception {
        var scope = new UserScope("admin", "ADMIN", 0, null, null, null, UUID.randomUUID());
        when(directory.findEnabled("admin"))
                .thenReturn(
                        Optional.of(
                                new IdentityDirectory.Login(scope, passwords.encode(password))));
        when(directory.current(scope)).thenReturn(true);
        var login =
                post("/login")
                        .session(session)
                        .header("X-CSRF-TOKEN", csrf())
                        .param("username", "admin")
                        .param("password", password);
        assertEquals(204, mvc.perform(login).andReturn().getResponse().getStatus());
        String token = csrf();
        when(directory.current(scope)).thenThrow(outage);
        assertEquals(
                503,
                mvc.perform(get("/api/session").session(session))
                        .andReturn()
                        .getResponse()
                        .getStatus());
        assertEquals(
                403,
                mvc.perform(post("/logout").session(session))
                        .andReturn()
                        .getResponse()
                        .getStatus());
        assertFalse(session.isInvalid());
        var loggedOut =
                mvc.perform(post("/logout").session(session).header("X-CSRF-TOKEN", token))
                        .andReturn()
                        .getResponse();
        assertEquals(204, loggedOut.getStatus());
        assertTrue(session.isInvalid());
        assertEquals(0, loggedOut.getCookie("TEXTSQLSESSION").getMaxAge());
    }

    private String csrf() throws Exception {
        var response = mvc.perform(get("/api/session").session(session)).andReturn().getResponse();
        assertEquals(200, response.getStatus());
        return json.readTree(response.getContentAsString()).path("csrfToken").asString();
    }
}
