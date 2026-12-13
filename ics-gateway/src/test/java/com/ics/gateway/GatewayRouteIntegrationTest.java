package com.ics.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AccessToken.TokenType;
import org.springframework.security.oauth2.core.user.DefaultOAuth2User;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.util.UriComponentsBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oauth2Client;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = IcsGatewayApplication.class, webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "spring.security.oauth2.client.registration.pzu.provider=test-pzu",
        "spring.security.oauth2.client.registration.pzu.client-id=pzu-client",
        "spring.security.oauth2.client.registration.pzu.client-secret=test-secret",
        "spring.security.oauth2.client.registration.pzu.authorization-grant-type=authorization_code",
        "spring.security.oauth2.client.registration.pzu.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}",
        "spring.security.oauth2.client.registration.pzu.scope=profile",
        "spring.security.oauth2.client.registration.warta.provider=test-warta",
        "spring.security.oauth2.client.registration.warta.client-id=warta-client",
        "spring.security.oauth2.client.registration.warta.client-secret=test-secret",
        "spring.security.oauth2.client.registration.warta.authorization-grant-type=authorization_code",
        "spring.security.oauth2.client.registration.warta.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}",
        "spring.security.oauth2.client.registration.warta.scope=profile"
})
@AutoConfigureMockMvc
class GatewayRouteIntegrationTest {

    private static final AtomicReference<CapturedRequest> CAPTURED_REQUEST = new AtomicReference<>();
    private static final HttpServer BACKEND = startServer(GatewayRouteIntegrationTest::respondFromBackend);
    private static final HttpServer IDENTITY_PROVIDER = startServer(GatewayRouteIntegrationTest::respondFromIdentityProvider);
    private static final String PRINCIPAL_NAME = "gateway-test-user";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OAuth2AuthorizedClientService authorizedClients;

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("ICS_BACKEND_URI", () -> serverUri(BACKEND));
        for (String provider : List.of("test-pzu", "test-warta")) {
            String tenant = provider.equals("test-warta") ? "warta" : "pzu";
            String prefix = "spring.security.oauth2.client.provider." + provider;
            registry.add(prefix + ".authorization-uri", () -> serverUri(IDENTITY_PROVIDER) + "/" + tenant + "/authorize");
            registry.add(prefix + ".token-uri", () -> serverUri(IDENTITY_PROVIDER) + "/" + tenant + "/token");
            registry.add(prefix + ".user-info-uri", () -> serverUri(IDENTITY_PROVIDER) + "/" + tenant + "/user");
            registry.add(prefix + ".user-name-attribute", () -> "sub");
        }
    }

    @BeforeEach
    void resetCapturedRequest() {
        CAPTURED_REQUEST.set(null);
    }

    @AfterAll
    static void stopServers() {
        BACKEND.stop(0);
        IDENTITY_PROVIDER.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pzu", "warta"})
    void unauthenticatedRequestSelectsTenantLogin(String tenant) throws Exception {
        MvcResult result = mockMvc.perform(get("/" + tenant + "/public/claims/30"))
                .andExpect(status().is3xxRedirection()).andReturn();

        authorizationRedirect(result, tenant);
        assertThat(CAPTURED_REQUEST.get()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "DELETE", "OPTIONS"})
    void allowsCorsPreflightWithConfiguredDefaults(String method) throws Exception {
        MvcResult result = mockMvc.perform(options("/pzu/public/claims/30")
                .header(HttpHeaders.ORIGIN, "http://localhost:8180")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, method)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "X-Test-Header"))
                .andExpect(status().isOk()).andReturn();

        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN))
                .isEqualTo("http://localhost:8180");
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isEqualTo("true");
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS)).contains(method);
        assertThat(result.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS)).contains("X-Test-Header");
    }

    @Test
    void rejectsCorsPreflightFromUnlistedOrigin() throws Exception {
        mockMvc.perform(options("/pzu/public/claims/30")
                .header(HttpHeaders.ORIGIN, "http://unlisted.example")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
                .andExpect(status().isForbidden());
    }

    @Test
    void rejectsCorsPreflightWithUnconfiguredMethod() throws Exception {
        mockMvc.perform(options("/pzu/public/claims/30")
                .header(HttpHeaders.ORIGIN, "http://localhost:8180")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "HEAD"))
                .andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @ValueSource(strings = {"pzu", "warta"})
    void forwardsMatchingTenantWithStrippedPrefixesQueryAndToken(String tenant) throws Exception {
        String token = tenant + "-access-token";
        mockMvc.perform(get("/" + tenant + "/public/claims/30").queryParam("view", "full")
                .header(HttpHeaders.AUTHORIZATION, "Bearer attacker-token")
                .with(authentication(oauthAuthentication(tenant)))
                .with(oauth2Client(tenant)
                        .principalName(PRINCIPAL_NAME)
                        .accessToken(new OAuth2AccessToken(
                                TokenType.BEARER, token, Instant.now(), Instant.now().plusSeconds(3600)))))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"forwarded\":true}"));

        assertThat(CAPTURED_REQUEST.get()).isEqualTo(
                new CapturedRequest("/public/claims/30", "view=full", "Bearer " + token));
    }

    @Test
    void forwardsAnyBackendPathAfterRemovingOnlyTheTenantPrefix() throws Exception {
        mockMvc.perform(get("/pzu/documents/42").queryParam("download", "true")
                .with(authentication(oauthAuthentication("pzu")))
                .with(oauth2Client("pzu")
                        .principalName(PRINCIPAL_NAME)
                        .accessToken(new OAuth2AccessToken(
                                TokenType.BEARER, "pzu-access-token", Instant.now(), Instant.now().plusSeconds(3600)))))
                .andExpect(status().isOk());

        assertThat(CAPTURED_REQUEST.get())
                .isEqualTo(new CapturedRequest("/documents/42", "download=true", "Bearer pzu-access-token"));
    }

    @Test
    void forwardsTheTenantRootToTheBackendRoot() throws Exception {
        for (String path : List.of("/pzu", "/pzu/")) {
            mockMvc.perform(get(path)
                    .with(authentication(oauthAuthentication("pzu")))
                    .with(oauth2Client("pzu")
                            .principalName(PRINCIPAL_NAME)
                            .accessToken(new OAuth2AccessToken(
                                    TokenType.BEARER, "pzu-access-token", Instant.now(), Instant.now().plusSeconds(3600)))))
                    .andExpect(status().isOk());

            assertThat(CAPTURED_REQUEST.get())
                    .isEqualTo(new CapturedRequest("/", null, "Bearer pzu-access-token"));
            CAPTURED_REQUEST.set(null);
        }
    }

    @Test
    void rejectsUnknownTenantBeforeAndAfterAuthentication() throws Exception {
        mockMvc.perform(get("/unknown/public/claims/30"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/unknown/public/claims/30").with(authentication(oauthAuthentication("pzu"))))
                .andExpect(status().isNotFound());
        assertThat(CAPTURED_REQUEST.get()).isNull();
    }

    @Test
    void unknownTenantReturnsNotFoundThroughServletContainer() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/unknown/public/claims/30"))
                .GET().build();
        HttpResponse<Void> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding());

        assertThat(response.statusCode()).isEqualTo(404);
        assertThat(CAPTURED_REQUEST.get()).isNull();
    }

    @Test
    void keepsReservedGatewayPathsLocal() throws Exception {
        for (String path : List.of("/oauth2/authorization/pzu", "/login", "/logout", "/error",
                "/actuator/health", "/favicon.ico")) {
            mockMvc.perform(get(path))
                    .andReturn();
            assertThat(CAPTURED_REQUEST.get()).isNull();
        }
    }

    @Test
    void reservedOAuthAuthorizationPathStartsGatewayLoginInsteadOfForwarding() throws Exception {
        MvcResult result = mockMvc.perform(get("/oauth2/authorization/pzu"))
                .andExpect(status().is3xxRedirection()).andReturn();

        assertThat(result.getResponse().getHeader(HttpHeaders.LOCATION)).contains("/pzu/authorize");
        assertThat(CAPTURED_REQUEST.get()).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"pzu", "warta"})
    void realOAuthLoginRelaysTokenAndChangingTenantRequiresAnotherLogin(String firstTenant) throws Exception {
        String secondTenant = firstTenant.equals("pzu") ? "warta" : "pzu";
        MvcResult firstRequest = mockMvc.perform(get("/" + firstTenant + "/public/claims/30"))
                .andExpect(status().is3xxRedirection()).andReturn();
        LoginRedirect firstLogin = authorizationRedirect(firstRequest, firstTenant);
        completeLogin(firstLogin, firstTenant);

        mockMvc.perform(get("/" + firstTenant + "/public/claims/30").queryParam("view", "full")
                .header(HttpHeaders.AUTHORIZATION, "Bearer attacker-token")
                .session(firstLogin.session()))
                .andExpect(status().isOk());
        assertThat(CAPTURED_REQUEST.get()).isEqualTo(new CapturedRequest(
                "/public/claims/30", "view=full", "Bearer " + firstTenant + "-access-token"));

        CAPTURED_REQUEST.set(null);
        MvcResult secondRequest = mockMvc.perform(get("/" + secondTenant + "/public/claims/31")
                .session(firstLogin.session()))
                .andExpect(status().is3xxRedirection()).andReturn();
        LoginRedirect secondLogin = authorizationRedirect(secondRequest, secondTenant);
        assertThat(CAPTURED_REQUEST.get()).isNull();

        completeLogin(secondLogin, secondTenant);
        mockMvc.perform(get("/" + secondTenant + "/public/claims/31").session(secondLogin.session()))
                .andExpect(status().isOk());
        assertThat(CAPTURED_REQUEST.get()).isEqualTo(new CapturedRequest(
                "/public/claims/31", null, "Bearer " + secondTenant + "-access-token"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"pzu", "warta"})
    void doesNotForwardBrowserAuthorizationWhenMatchingSessionHasNoAuthorizedClient(String tenant) throws Exception {
        MvcResult request = mockMvc.perform(get("/" + tenant + "/public/claims/30"))
                .andExpect(status().is3xxRedirection()).andReturn();
        LoginRedirect login = authorizationRedirect(request, tenant);
        completeLogin(login, tenant);
        OAuth2AuthorizedClient client = authorizedClients.loadAuthorizedClient(tenant, tenant + "-user");
        assertThat(client).isNotNull();
        authorizedClients.removeAuthorizedClient(tenant, tenant + "-user");
        client = authorizedClients.loadAuthorizedClient(tenant, tenant + "-user");
        assertThat(client).isNull();

        MvcResult result = mockMvc.perform(get("/" + tenant + "/public/claims/30")
                .session(login.session()).header(HttpHeaders.AUTHORIZATION, "Bearer attacker-token"))
                .andReturn();

        int responseStatus = result.getResponse().getStatus();
        assertThat(responseStatus == 200 || responseStatus >= 300 && responseStatus < 400
                || responseStatus == 401 || responseStatus == 403).isTrue();
        CapturedRequest forwarded = CAPTURED_REQUEST.get();
        if (forwarded != null) {
            assertThat(forwarded.authorization()).isNull();
        }
    }

    @Test
    void rejectsOAuthCallbackWithWrongState() throws Exception {
        MvcResult request = mockMvc.perform(get("/pzu/public/claims/30"))
                .andExpect(status().is3xxRedirection()).andReturn();
        LoginRedirect login = authorizationRedirect(request, "pzu");

        mockMvc.perform(get("/login/oauth2/code/pzu")
                .session(login.session()).param("code", "pzu-code").param("state", login.state() + "wrong"))
                .andExpect(status().is3xxRedirection());
        MvcResult retry = mockMvc.perform(get("/pzu/public/claims/30").session(login.session()))
                .andExpect(status().is3xxRedirection()).andReturn();
        authorizationRedirect(retry, "pzu");
        assertThat(CAPTURED_REQUEST.get()).isNull();
    }

    private LoginRedirect authorizationRedirect(MvcResult result, String tenant) throws Exception {
        String location = result.getResponse().getHeader(HttpHeaders.LOCATION);
        assertThat(location).isNotNull();
        URI uri = URI.create(location);
        MockHttpSession session = (MockHttpSession) result.getRequest().getSession(false);
        if (uri.getPath().equals("/oauth2/authorization/" + tenant)) {
            var request = get(uri.getPath());
            if (session != null) {
                request.session(session);
            }
            MvcResult authorization = mockMvc.perform(request).andExpect(status().is3xxRedirection()).andReturn();
            uri = URI.create(authorization.getResponse().getHeader(HttpHeaders.LOCATION));
            session = (MockHttpSession) authorization.getRequest().getSession(false);
        }
        assertThat(uri.getScheme()).isEqualTo("http");
        assertThat(uri.getHost()).isEqualTo("127.0.0.1");
        assertThat(uri.getPort()).isEqualTo(IDENTITY_PROVIDER.getAddress().getPort());
        assertThat(uri.getPath()).isEqualTo("/" + tenant + "/authorize");
        var params = UriComponentsBuilder.fromUri(uri).build().getQueryParams();
        assertThat(params.getFirst("client_id")).isEqualTo(tenant + "-client");
        assertThat(params.getFirst("response_type")).isEqualTo("code");
        assertThat(params.getFirst("state")).isNotBlank();
        assertThat(session).isNotNull();
        return new LoginRedirect(session, URLDecoder.decode(params.getFirst("state"), StandardCharsets.UTF_8));
    }

    private void completeLogin(LoginRedirect login, String tenant) throws Exception {
        mockMvc.perform(get("/login/oauth2/code/" + tenant).session(login.session())
                .param("code", tenant + "-code").param("state", login.state()))
                .andExpect(status().is3xxRedirection());
    }

    private static OAuth2AuthenticationToken oauthAuthentication(String tenant) {
        OAuth2User principal = new DefaultOAuth2User(
                List.of(new SimpleGrantedAuthority("SCOPE_profile")), Map.of("sub", PRINCIPAL_NAME), "sub");
        return new OAuth2AuthenticationToken(principal, principal.getAuthorities(), tenant);
    }

    private static String serverUri(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static HttpServer startServer(com.sun.net.httpserver.HttpHandler handler) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", handler);
            server.start();
            return server;
        } catch (IOException exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static void respondFromBackend(HttpExchange exchange) throws IOException {
        CAPTURED_REQUEST.set(new CapturedRequest(
                exchange.getRequestURI().getPath(), exchange.getRequestURI().getRawQuery(),
                exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION)));
        respond(exchange, 200, "{\"forwarded\":true}");
    }

    private static void respondFromIdentityProvider(HttpExchange exchange) throws IOException {
        String[] path = exchange.getRequestURI().getPath().split("/");
        if (path.length != 3 || (!path[1].equals("pzu") && !path[1].equals("warta"))) {
            respond(exchange, 404, "{}");
            return;
        }
        String tenant = path[1];
        if (path[2].equals("token") && exchange.getRequestMethod().equals("POST")) {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (!body.contains("code=" + tenant + "-code")) {
                respond(exchange, 400, "{\"error\":\"invalid_grant\"}");
                return;
            }
            respond(exchange, 200, "{\"access_token\":\"" + tenant
                    + "-access-token\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"scope\":\"profile\"}");
        } else if (path[2].equals("user")
                && ("Bearer " + tenant + "-access-token").equals(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION))) {
            respond(exchange, 200, "{\"sub\":\"" + tenant + "-user\"}");
        } else {
            respond(exchange, 400, "{}");
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] response = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set(HttpHeaders.CONTENT_TYPE, "application/json");
        exchange.sendResponseHeaders(status, response.length);
        exchange.getResponseBody().write(response);
        exchange.close();
    }

    private record CapturedRequest(String path, String query, String authorization) {
    }

    private record LoginRedirect(MockHttpSession session, String state) {
    }
}
