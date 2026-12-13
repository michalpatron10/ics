package com.ics.gateway;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.util.MultiValueMap;
import org.springframework.web.util.UriComponentsBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(classes = IcsGatewayApplication.class, properties = {
        "spring.security.oauth2.client.registration.pzu.provider=oidc-pzu",
        "spring.security.oauth2.client.registration.pzu.client-id=pzu-client",
        "spring.security.oauth2.client.registration.pzu.client-secret=test-secret",
        "spring.security.oauth2.client.registration.pzu.client-authentication-method=client_secret_basic",
        "spring.security.oauth2.client.registration.pzu.authorization-grant-type=authorization_code",
        "spring.security.oauth2.client.registration.pzu.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}",
        "spring.security.oauth2.client.registration.pzu.scope=openid,profile",
        "spring.security.oauth2.client.registration.warta.provider=oidc-warta",
        "spring.security.oauth2.client.registration.warta.client-id=warta-client",
        "spring.security.oauth2.client.registration.warta.client-secret=test-secret",
        "spring.security.oauth2.client.registration.warta.client-authentication-method=client_secret_basic",
        "spring.security.oauth2.client.registration.warta.authorization-grant-type=authorization_code",
        "spring.security.oauth2.client.registration.warta.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}",
        "spring.security.oauth2.client.registration.warta.scope=openid,profile",
        "ics.gateway.cors.allowed-origins=http://custom.example",
        "ics.gateway.cors.allow-credentials=false",
        "ics.gateway.cors.allowed-headers=X-Custom-Header",
        "ics.gateway.cors.allowed-methods=POST",
        "ics.gateway.cors.mapping-path=/pzu/**"
})
@AutoConfigureMockMvc
class GatewayOidcIntegrationTest {

    private static final Map<String, RSAKey> KEYS = Map.of("pzu", generateKey("pzu"), "warta", generateKey("warta"));
    private static final Map<String, Grant> GRANTS = new ConcurrentHashMap<>();
    private static final AtomicInteger TOKEN_REQUESTS = new AtomicInteger();
    private static final AtomicReference<CapturedRequest> CAPTURED_REQUEST = new AtomicReference<>();
    private static final HttpServer BACKEND = startServer(GatewayOidcIntegrationTest::respondFromBackend);
    private static final HttpServer IDENTITY_PROVIDER = startServer(GatewayOidcIntegrationTest::respondFromIdentityProvider);

    @Autowired
    private MockMvc mockMvc;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        registry.add("ICS_BACKEND_URI", () -> serverUri(BACKEND));
        for (String tenant : List.of("pzu", "warta")) {
            registry.add("spring.security.oauth2.client.provider.oidc-" + tenant + ".issuer-uri", () -> issuer(tenant));
        }
    }

    @BeforeEach
    void resetCapturedRequest() {
        CAPTURED_REQUEST.set(null);
        GRANTS.clear();
        TOKEN_REQUESTS.set(0);
    }

    @Test
    void corsConfigurationCanBeOverriddenByApplicationProperties() throws Exception {
        MvcResult customOrigin = mockMvc.perform(options("/pzu/public/claims/30")
                .header(HttpHeaders.ORIGIN, "http://custom.example")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "X-Custom-Header"))
                .andExpect(status().isOk()).andReturn();
        assertThat(customOrigin.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN))
                .isEqualTo("http://custom.example");
        assertThat(customOrigin.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_CREDENTIALS)).isNull();
        assertThat(customOrigin.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_METHODS)).contains("POST");
        assertThat(customOrigin.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_HEADERS))
                .contains("X-Custom-Header");

        mockMvc.perform(options("/pzu/public/claims/30")
                .header(HttpHeaders.ORIGIN, "http://custom.example")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
                .andExpect(status().isForbidden());

        mockMvc.perform(options("/pzu/public/claims/30")
                .header(HttpHeaders.ORIGIN, "http://custom.example")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "X-Other-Header"))
                .andExpect(status().isForbidden());

        mockMvc.perform(options("/pzu/public/claims/30")
                .header(HttpHeaders.ORIGIN, "http://localhost:8180")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
                .andExpect(status().isForbidden());

        MvcResult outsideConfiguredPath = mockMvc.perform(options("/warta/public/claims/30")
                .header(HttpHeaders.ORIGIN, "http://custom.example")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST"))
                .andReturn();
        assertThat(outsideConfiguredPath.getResponse().getHeader(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN)).isNull();
    }

    @AfterAll
    static void stopServers() {
        BACKEND.stop(0);
        IDENTITY_PROVIDER.stop(0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pzu", "warta"})
    void oidcLoginReturnsToResourceAndRelaysTheRequestedTenantsSignedToken(String firstTenant) throws Exception {
        String secondTenant = otherTenant(firstTenant);
        LoginRedirect firstLogin = startLogin(firstTenant, null);
        completeLogin(firstLogin, firstTenant, issuer(firstTenant), firstLogin.nonce());
        assertRelayedToken(firstLogin.session(), firstTenant);

        CAPTURED_REQUEST.set(null);
        LoginRedirect secondLogin = startLogin(secondTenant, firstLogin.session());
        assertThat(CAPTURED_REQUEST.get()).isNull();
        completeLogin(secondLogin, secondTenant, issuer(secondTenant), secondLogin.nonce());
        assertRelayedToken(secondLogin.session(), secondTenant);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pzu", "warta"})
    void rejectsIdTokenWithAnotherTenantsIssuer(String tenant) throws Exception {
        LoginRedirect login = startLogin(tenant, null);
        MvcResult callback = callback(login, tenant, issuer(otherTenant(tenant)), login.nonce(), login.state());
        assertLoginFailed(callback, login, tenant);
        assertThat(TOKEN_REQUESTS.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pzu", "warta"})
    void rejectsIdTokenWithWrongNonce(String tenant) throws Exception {
        LoginRedirect login = startLogin(tenant, null);
        MvcResult callback = callback(login, tenant, issuer(tenant), login.nonce() + "wrong", login.state());
        assertLoginFailed(callback, login, tenant);
        assertThat(TOKEN_REQUESTS.get()).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"pzu", "warta"})
    void rejectsOidcCallbackWithWrongStateBeforeTokenExchange(String tenant) throws Exception {
        LoginRedirect login = startLogin(tenant, null);
        MvcResult callback = callback(login, tenant, issuer(tenant), login.nonce(), login.state() + "wrong");
        assertLoginFailed(callback, login, tenant);
        assertThat(TOKEN_REQUESTS.get()).isZero();
    }

    private LoginRedirect startLogin(String tenant, MockHttpSession session) throws Exception {
        var resource = get("/" + tenant + "/public/claims/30").queryParam("view", "full").queryParam("page", "2")
                .queryParam("description", "broken glass & wind");
        if (session != null) {
            resource.session(session);
        }
        MvcResult initial = mockMvc.perform(resource).andExpect(status().is3xxRedirection()).andReturn();
        URI location = URI.create(initial.getResponse().getHeader(HttpHeaders.LOCATION));
        assertThat(location.getPath()).isEqualTo("/oauth2/authorization/" + tenant);
        MockHttpSession loginSession = (MockHttpSession) initial.getRequest().getSession(false);
        MvcResult authorization = mockMvc.perform(get(location.getPath()).session(loginSession))
                .andExpect(status().is3xxRedirection()).andReturn();
        URI providerLocation = URI.create(authorization.getResponse().getHeader(HttpHeaders.LOCATION));
        assertThat(providerLocation.getScheme()).isEqualTo("http");
        assertThat(providerLocation.getHost()).isEqualTo("127.0.0.1");
        assertThat(providerLocation.getPort()).isEqualTo(IDENTITY_PROVIDER.getAddress().getPort());
        assertThat(providerLocation.getPath()).isEqualTo("/realms/" + tenant + "/authorize");
        MultiValueMap<String, String> parameters = UriComponentsBuilder.fromUri(providerLocation).build().getQueryParams();
        assertThat(parameters.getFirst("client_id")).isEqualTo(tenant + "-client");
        assertThat(decode(parameters.getFirst("scope"))).contains("openid");
        String state = decode(parameters.getFirst("state"));
        String nonce = decode(parameters.getFirst("nonce"));
        assertThat(state).isNotBlank();
        assertThat(nonce).isNotBlank();
        return new LoginRedirect((MockHttpSession) authorization.getRequest().getSession(false), state, nonce);
    }

    private void completeLogin(LoginRedirect login, String tenant, String tokenIssuer, String nonce) throws Exception {
        MvcResult result = callback(login, tenant, tokenIssuer, nonce, login.state());
        URI location = URI.create(result.getResponse().getHeader(HttpHeaders.LOCATION));
        assertThat(location.getPath()).isEqualTo("/" + tenant + "/public/claims/30");
        MultiValueMap<String, String> query = UriComponentsBuilder.fromUri(location).build().getQueryParams();
        assertThat(query.get("view")).containsExactly("full");
        assertThat(query.get("page")).containsExactly("2");
        assertThat(decode(query.getFirst("description"))).isEqualTo("broken glass & wind");
        assertThat(query.keySet()).contains("view", "page", "description")
                .allMatch(name -> List.of("view", "page", "description", "continue").contains(name));
    }

    private MvcResult callback(LoginRedirect login, String tenant, String tokenIssuer, String nonce, String state)
            throws Exception {
        String code = UUID.randomUUID().toString();
        GRANTS.put(code, new Grant(tenant, tokenIssuer, nonce));
        return mockMvc.perform(get("/login/oauth2/code/" + tenant).session(login.session())
                .param("code", code).param("state", state))
                .andExpect(status().is3xxRedirection()).andReturn();
    }

    private void assertLoginFailed(MvcResult callback, LoginRedirect login, String tenant) throws Exception {
        assertThat(callback.getResponse().getHeader(HttpHeaders.LOCATION)).contains("error");
        MvcResult retry = mockMvc.perform(get("/" + tenant + "/public/claims/30").session(login.session()))
                .andExpect(status().is3xxRedirection()).andReturn();
        assertThat(retry.getResponse().getHeader(HttpHeaders.LOCATION)).endsWith("/oauth2/authorization/" + tenant);
        assertThat(CAPTURED_REQUEST.get()).isNull();
    }

    private void assertRelayedToken(MockHttpSession session, String tenant) throws Exception {
        mockMvc.perform(get("/" + tenant + "/public/claims/30").queryParam("view", "full")
                .header(HttpHeaders.AUTHORIZATION, "Bearer attacker-token").session(session))
                .andExpect(status().isOk());
        CapturedRequest forwarded = CAPTURED_REQUEST.get();
        assertThat(forwarded).isNotNull();
        assertThat(forwarded.path()).isEqualTo("/public/claims/30");
        assertThat(forwarded.query()).isEqualTo("view=full");
        assertThat(forwarded.authorization()).startsWith("Bearer ");
        SignedJWT token = SignedJWT.parse(forwarded.authorization().substring("Bearer ".length()));
        assertThat(token.verify(new RSASSAVerifier(KEYS.get(tenant).toRSAPublicKey()))).isTrue();
        assertThat(token.verify(new RSASSAVerifier(KEYS.get(otherTenant(tenant)).toRSAPublicKey()))).isFalse();
        assertThat(token.getJWTClaimsSet().getIssuer()).isEqualTo(issuer(tenant));
        assertThat(token.getJWTClaimsSet().getSubject()).isEqualTo(tenant + "-user");
    }

    private static String otherTenant(String tenant) {
        return tenant.equals("pzu") ? "warta" : "pzu";
    }

    private static String decode(String value) {
        assertThat(value).isNotNull();
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }

    private static RSAKey generateKey(String tenant) {
        try {
            return new RSAKeyGenerator(2048).keyID(tenant + "-key").generate();
        } catch (Exception exception) {
            throw new ExceptionInInitializerError(exception);
        }
    }

    private static String issuer(String tenant) {
        return serverUri(IDENTITY_PROVIDER) + "/realms/" + tenant;
    }

    private static String serverUri(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static HttpServer startServer(HttpHandler handler) {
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
        CAPTURED_REQUEST.set(new CapturedRequest(exchange.getRequestURI().getPath(), exchange.getRequestURI().getRawQuery(),
                exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION)));
        respond(exchange, 200, "{\"forwarded\":true}");
    }

    private static void respondFromIdentityProvider(HttpExchange exchange) throws IOException {
        String[] path = exchange.getRequestURI().getPath().split("/");
        if (path.length < 4 || !path[1].equals("realms") || !KEYS.containsKey(path[2])) {
            respond(exchange, 404, "{}");
            return;
        }
        String tenant = path[2];
        String issuer = issuer(tenant);
        if (exchange.getRequestURI().getPath().equals("/realms/" + tenant + "/.well-known/openid-configuration")) {
            respond(exchange, 200, """
                    {"issuer":"%1$s","authorization_endpoint":"%1$s/authorize","token_endpoint":"%1$s/token",
                    "jwks_uri":"%1$s/jwks","userinfo_endpoint":"%1$s/userinfo",
                    "response_types_supported":["code"],"subject_types_supported":["public"],
                    "id_token_signing_alg_values_supported":["RS256"]}
                    """.formatted(issuer));
        } else if (path.length == 4 && path[3].equals("jwks")) {
            respond(exchange, 200, "{\"keys\":[" + KEYS.get(tenant).toPublicJWK().toJSONString() + "]}");
        } else if (path.length == 4 && path[3].equals("token") && exchange.getRequestMethod().equals("POST")) {
            TOKEN_REQUESTS.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            MultiValueMap<String, String> parameters = UriComponentsBuilder.fromUriString("http://localhost/?" + body)
                    .build().getQueryParams();
            Grant grant = GRANTS.remove(decode(parameters.getFirst("code")));
            if (grant == null || !grant.tenant().equals(tenant)) {
                respond(exchange, 400, "{\"error\":\"invalid_grant\"}");
                return;
            }
            try {
                String accessToken = signedToken(tenant, issuer, null, false);
                String idToken = signedToken(tenant, grant.issuer(), grant.nonce(), true);
                respond(exchange, 200, "{\"access_token\":\"" + accessToken + "\",\"token_type\":\"Bearer\","
                        + "\"expires_in\":3600,\"scope\":\"openid profile\",\"id_token\":\"" + idToken + "\"}");
            } catch (Exception exception) {
                throw new IOException(exception);
            }
        } else if (path.length == 4 && path[3].equals("userinfo")) {
            respond(exchange, 200, "{\"sub\":\"" + tenant + "-user\"}");
        } else {
            respond(exchange, 404, "{}");
        }
    }

    private static String signedToken(String tenant, String tokenIssuer, String nonce, boolean idToken) throws Exception {
        Instant now = Instant.now();
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder().issuer(tokenIssuer).subject(tenant + "-user")
                .audience(idToken ? tenant + "-client" : "ics-backend")
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(3600)));
        if (idToken) {
            claims.claim("nonce", nonce);
        }
        SignedJWT token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(tenant + "-key").build(),
                claims.build());
        token.sign(new RSASSASigner(KEYS.get(tenant)));
        return token.serialize();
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

    private record Grant(String tenant, String issuer, String nonce) {
    }

    private record LoginRedirect(MockHttpSession session, String state, String nonce) {
    }
}
