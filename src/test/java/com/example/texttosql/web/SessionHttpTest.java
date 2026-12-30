package com.example.texttosql.web;

import static org.junit.jupiter.api.Assertions.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.example.texttosql.DatabaseLogins;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.UUID;

/** Exercises actual session cookies, CSRF, redirects and role checks with PostgreSQL. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"app.model=offline", "app.demo-catalogs=false", "server.address=127.0.0.1"})
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "TEST_DB_URL", matches = ".+")
class SessionHttpTest {
    private static final String PASSWORD = DatabaseLogins.PASSWORD;
    private static final String BASIC_ADMIN =
            "Basic " + Base64.getEncoder().encodeToString(("admin:" + PASSWORD).getBytes(UTF_8));
    private final CookieManager cookies = new CookieManager();
    private final HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies).build();
    private final JsonMapper json = JsonMapper.builder().build();
    @LocalServerPort int port;

    @DynamicPropertySource
    static void settings(DynamicPropertyRegistry r) {
        DatabaseLogins.configure(r);
    }

    @Test
    void signedOutNavigationGoesToLoginAndFetchNeverOpensNativePasswordDialog() throws Exception {
        for (String path : new String[] {"/", "/ask.html", "/index.html"}) {
            var response = send(get(path).header("Accept", "text/html"));
            assertRedirect(response, "/login.html");
        }
        for (String path :
                new String[] {
                    "/login.html",
                    "/login.js",
                    "/login.css",
                    "/brand.svg",
                    "/landscape.svg",
                    "/session.css",
                    "/session.js"
                }) {
            assertEquals(200, send(get(path)).statusCode(), path);
        }
        var response = send(get("/api/questions/context").header("Sec-Fetch-Mode", "cors"));
        assertEquals(401, response.statusCode());
        assertTrue(response.headers().firstValue("WWW-Authenticate").isEmpty());
        assertEquals("UNAUTHENTICATED", json.readTree(response.body()).path("code").asString());
        assertFalse(session().path("authenticated").asBoolean());
    }

    @Test
    void basicScriptsRemainStatelessAndRequireTheCustomRequestHeader() throws Exception {
        var request = send(get("/").header("Authorization", BASIC_ADMIN));
        assertEquals(200, request.statusCode());
        assertTrue(cookies.getCookieStore().getCookies().isEmpty());
        assertEquals(401, send(get("/")).statusCode());
        var post =
                get("/api/domains")
                        .header("Authorization", BASIC_ADMIN)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{"));
        assertEquals(403, send(post).statusCode());
    }

    @Test
    void loginRequiresCorrectCredentialsAndCsrfAndNeverEchoesSecrets() throws Exception {
        var response = send(get("/api/session"));
        String cookie = response.headers().firstValue("Set-Cookie").orElseThrow();
        assertTrue(cookie.contains("TEXTSQLSESSION=") && cookie.contains("HttpOnly"));
        assertTrue(cookie.contains("SameSite=Lax"));
        assertTrue(
                response.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
        var token = json.readTree(response.body()).path("csrfToken").asString();
        assertEquals(403, send(login("customer", PASSWORD)).statusCode());
        var rejected = send(login("employee", "invalid-" + PASSWORD).header("X-CSRF-TOKEN", token));
        assertEquals(401, rejected.statusCode());
        assertFalse(rejected.body().contains(PASSWORD));
        assertFalse(rejected.body().contains("employee"));
        assertTrue(rejected.headers().firstValue("WWW-Authenticate").isEmpty());
        assertFalse(session().path("authenticated").asBoolean());
    }

    @ParameterizedTest
    @CsvSource({"employee,EMPLOYEE,/ask.html", "customer,CUSTOMER,/ask.html", "admin,ADMIN,/"})
    void serverChoosesRoleRotatesSessionAndInvalidatesItOnLogout(
            String login, String role, String home) throws Exception {
        var token = session().path("csrfToken").asString();
        String anonymousId = sessionId();
        assertEquals(204, send(login(login, PASSWORD).header("X-CSRF-TOKEN", token)).statusCode());
        assertNotEquals(anonymousId, sessionId());
        var info = session();
        assertTrue(info.path("authenticated").asBoolean());
        assertEquals(login, info.path("username").asString());
        assertEquals(role, info.path("role").asString());
        assertEquals(home, info.path("home").asString());
        assertEquals(900, info.path("idleSeconds").asInt());
        assertFalse(info.toString().contains(PASSWORD));
        assertEquals(200, send(get(home).header("Accept", "text/html")).statusCode());
        String csrf = info.path("csrfToken").asString();
        String post = "ADMIN".equals(role) ? "/api/domains" : "/api/questions";
        assertEquals(403, send(jsonPost(post)).statusCode());
        assertEquals(403, send(jsonPost(post).header("X-CSRF-TOKEN", token)).statusCode());
        assertEquals(400, send(jsonPost(post).header("X-CSRF-TOKEN", csrf)).statusCode());
        if ("ADMIN".equals(role)) {
            assertEquals(403, send(get("/api/questions/overview")).statusCode());
        } else {
            assertRedirect(send(get("/").header("Accept", "text/html")), "/ask.html");
            assertEquals(403, send(get("/api/domains/banking")).statusCode());
            assertEquals(
                    403,
                    send(get("/api/domains/banking").header("Authorization", BASIC_ADMIN))
                            .statusCode());
        }
        assertEquals(403, send(logout()).statusCode());
        assertTrue(session().path("authenticated").asBoolean());
        String old = sessionId();
        assertEquals(204, send(logout().header("X-CSRF-TOKEN", csrf)).statusCode());
        assertFalse(session().path("authenticated").asBoolean());
        var stale = get("/api/session").header("Cookie", "TEXTSQLSESSION=" + old);
        var reply =
                HttpClient.newHttpClient()
                        .send(stale.build(), HttpResponse.BodyHandlers.ofString());
        assertFalse(json.readTree(reply.body()).path("authenticated").asBoolean());
    }

    @Test
    void credentialsCachedByTheOldBrowserLoginCannotSignInOrOverrideANewSession() throws Exception {
        assertRedirect(
                send(get("/").header("Accept", "text/html").header("Authorization", BASIC_ADMIN)),
                "/login.html");
        var api =
                send(
                        get("/api/domains/banking")
                                .header("Sec-Fetch-Mode", "cors")
                                .header("Authorization", BASIC_ADMIN));
        assertEquals(401, api.statusCode());
        var status = send(get("/api/session").header("Authorization", BASIC_ADMIN));
        assertFalse(json.readTree(status.body()).path("authenticated").asBoolean());
    }

    @Test
    void loginCreatedWhileRunningIsRevokedOnDisableAndPasswordReset() throws Exception {
        String user = loginName();
        String password = UUID.randomUUID().toString();
        String path = "/api/admin/users/" + user;
        assertEquals(401, send(login(user, password).header("X-CSRF-TOKEN", csrf())).statusCode());
        assertEquals(201, adminPost("/api/admin/users", create(user, password)).statusCode());
        assertEquals(409, adminPost("/api/admin/users", create(user, password)).statusCode());
        assertEquals(204, send(login(user, password).header("X-CSRF-TOKEN", csrf())).statusCode());
        assertEquals("CUSTOMER", session().path("role").asString());
        assertEquals(403, send(get("/api/admin/access-options")).statusCode());
        assertEquals(
                403, send(jsonPost(path + "/status").header("X-CSRF-TOKEN", csrf())).statusCode());
        assertEquals(204, adminPost(path + "/status", "{\"enabled\":false}").statusCode());
        assertEquals(401, send(get("/api/questions/context")).statusCode());
        assertFalse(session().path("authenticated").asBoolean());
        assertEquals(401, send(login(user, password).header("X-CSRF-TOKEN", csrf())).statusCode());
        assertEquals(204, adminPost(path + "/status", "{\"enabled\":true}").statusCode());
        assertEquals(204, send(login(user, password).header("X-CSRF-TOKEN", csrf())).statusCode());
        String replacement = UUID.randomUUID().toString();
        assertEquals(
                204,
                adminPost(path + "/password", "{\"password\":\"" + replacement + "\"}")
                        .statusCode());
        assertEquals(401, send(get("/ask.html")).statusCode());
        assertEquals(401, send(login(user, password).header("X-CSRF-TOKEN", csrf())).statusCode());
        assertEquals(
                204, send(login(user, replacement).header("X-CSRF-TOKEN", csrf())).statusCode());
    }

    @Test
    void onlyAdminCanProvisionAndNoBodyCanGrantAdminOrForgeScope() throws Exception {
        String password = UUID.randomUUID().toString();
        String body = create(loginName(), password);
        String route = "/api/admin/users";
        assertEquals(401, send(jsonPost(route)).statusCode());
        assertEquals(
                204, send(login("admin", PASSWORD).header("X-CSRF-TOKEN", csrf())).statusCode());
        assertEquals(403, send(jsonPost(route)).statusCode());
        var options = send(get("/api/admin/access-options"));
        assertEquals(200, options.statusCode());
        assertTrue(options.body().contains("TRAVELER"));
        assertFalse(options.body().contains("password"));
        for (String invalid :
                new String[] {
                    body.replace("CUSTOMER", "ADMIN"),
                    body.replace("CUSTOMER", "EMPLOYEE"),
                    body.replace("banking", "unknown"),
                    body.replace("101}", "999999999}"),
                    body.replace("tenantId\":1", "tenantId\":999"),
                    body.replace("subjectId", "unitId"),
                    body.replace(password, "tiny"),
                    body.replace(password, "é".repeat(37)),
                    body.replace("101}", "101,\"unitId\":10}"),
                    body.replace("101}", "101,\"enabled\":true}"),
                    body.replace("101}", "101,\"subjectId\":102}"),
                    body + " {}"
                }) {
            var response = adminPost(route, invalid);
            assertFalse(response.body().contains(password));
            assertTrue(
                    java.util.Set.of(400, 403, 422).contains(response.statusCode()),
                    response.body());
        }
        assertEquals(413, adminPost(route, " ".repeat(8193)).statusCode());
        assertEquals(403, adminPost(route + "/admin/status", "{\"enabled\":false}").statusCode());
        assertEquals(
                403,
                adminPost(route + "/admin/password", "{\"password\":\"" + password + "\"}")
                        .statusCode());
        assertEquals(
                404, adminPost(route + "/absentlogin/status", "{\"enabled\":false}").statusCode());
        assertEquals(400, adminPost(route + "/absentlogin/status", "{}").statusCode());
        assertEquals(201, adminPost(route, body).statusCode());
    }

    @ParameterizedTest
    @CsvSource({
        "travel,TRAVELER,7,subjectId,12",
        "library,LIBRARIAN,9,unitId,32",
        "banking,EMPLOYEE,1,unitId,20"
    })
    void provisionsAcrossDomains(String domain, String role, long tenant, String type, long id)
            throws Exception {
        String password = UUID.randomUUID().toString(), user = loginName();
        String body =
                create(user, password)
                        .replace("banking", domain)
                        .replace("CUSTOMER", role)
                        .replace("tenantId\":1", "tenantId\":" + tenant)
                        .replace("subjectId\":101", type + "\":" + id);
        assertEquals(201, adminPost("/api/admin/users", body).statusCode());
        assertEquals(204, send(login(user, password).header("X-CSRF-TOKEN", csrf())).statusCode());
        assertEquals(role, session().path("role").asString());
        assertEquals(403, send(get("/api/admin/access-options")).statusCode());
    }

    private String csrf() throws Exception {
        return session().path("csrfToken").asString();
    }

    private String loginName() {
        return "user" + UUID.randomUUID().toString().replace("-", "").substring(0, 18);
    }

    private String create(String user, String password) {
        return """
{"username":"%s","password":"%s","domainId":"banking","role":"CUSTOMER","tenantId":1,"subjectId":101}
"""
                .formatted(user, password);
    }

    private HttpResponse<String> adminPost(String route, String body) throws Exception {
        var response =
                HttpClient.newHttpClient()
                        .send(
                                get(route)
                                        .header("Authorization", BASIC_ADMIN)
                                        .header("X-Requested-With", "XMLHttpRequest")
                                        .header("Content-Type", "application/json")
                                        .POST(HttpRequest.BodyPublishers.ofString(body))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        assertFalse(response.body().contains("$2a$"));
        assertFalse(response.body().contains(PASSWORD));
        assertFalse(response.body().contains("Exception"));
        return response;
    }

    private HttpRequest.Builder login(String username, String password) {
        return get("/login")
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(
                        HttpRequest.BodyPublishers.ofString(
                                "username="
                                        + username
                                        + "&password="
                                        + password
                                        + "&role=ADMIN&subjectId=102"));
    }

    private HttpRequest.Builder logout() {
        return get("/logout").POST(HttpRequest.BodyPublishers.noBody());
    }

    private HttpRequest.Builder jsonPost(String path) {
        return get(path)
                .header("Content-Type", "application/json")
                .header("X-Requested-With", "XMLHttpRequest")
                .POST(HttpRequest.BodyPublishers.ofString("{"));
    }

    private void assertRedirect(HttpResponse<String> res, String path) {
        assertEquals(302, res.statusCode());
        assertEquals(
                path, URI.create(res.headers().firstValue("Location").orElseThrow()).getPath());
        assertTrue(res.headers().firstValue("WWW-Authenticate").isEmpty());
    }

    private String sessionId() {
        return cookies.getCookieStore().getCookies().stream()
                .filter(c -> c.getName().equals("TEXTSQLSESSION"))
                .findFirst()
                .orElseThrow()
                .getValue();
    }

    private JsonNode session() throws Exception {
        var reply = send(get("/api/session"));
        assertEquals(200, reply.statusCode());
        return json.readTree(reply.body());
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return browser.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
