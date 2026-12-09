package com.alejandro.mtonotification.infrastructure.keycloak;

import com.alejandro.mtonotification.application.dto.keycloak.KeycloakAdminEvent;
import com.alejandro.mtonotification.application.dto.keycloak.KeycloakEvent;
import com.alejandro.mtonotification.application.dto.keycloak.KeycloakUser;
import com.alejandro.mtonotification.application.exception.DirectoryUnavailableException;
import com.alejandro.mtonotification.configuration.keycloak.KeycloakClientConfiguration;
import com.alejandro.mtonotification.configuration.keycloak.KeycloakProperties;
import com.alejandro.mtonotification.configuration.security.KeycloakHttpProperties;
import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.timelimiter.TimeLimiterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JCircuitBreakerFactory;
import org.springframework.cloud.client.circuitbreaker.CircuitBreaker;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * Los dos clientes contra un servidor simulado: las rutas y los parametros de paginacion, el JSON
 * crudo que se conserva por evento, y como se traducen un 401 (la cuenta de servicio sin roles),
 * un 404 (no existe) y un fallo de red.
 */
class KeycloakEventsClientTest {

    private static final String BASE = "http://keycloak:8080/admin/realms/mto";

    private final RestClient.Builder builder = RestClient.builder().baseUrl(BASE);
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final RestClient restClient = builder.build();
    private final CircuitBreaker passThrough = new PassThroughCircuitBreaker();
    private final RestKeycloakEventsClient eventsClient = new RestKeycloakEventsClient(restClient, JsonMapper.builder().build(), passThrough);
    private final RestKeycloakDirectoryClient directoryClient = new RestKeycloakDirectoryClient(restClient, passThrough);

    @Test
    void loginEventsAreReadNewestFirstWithTheirRawJsonKept() {
        server.expect(requestTo(BASE + "/events?first=0&max=2")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        [{"time":1700000002000,"type":"LOGIN","realmId":"r","clientId":"mto-frontend","userId":"u2","ipAddress":"10.0.0.2","details":{"username":"bob","auth_method":"openid-connect"}},
                         {"time":1700000001000,"type":"LOGIN_ERROR","realmId":"r","clientId":"mto-frontend","userId":"u1","ipAddress":"10.0.0.1","error":"invalid_user_credentials","details":{"username":"alice"}}]
                        """, MediaType.APPLICATION_JSON));

        List<KeycloakEvent> events = eventsClient.loginEvents(0, 2);

        assertEquals(2, events.size());
        assertEquals("LOGIN", events.getFirst().type());
        assertEquals("bob", events.getFirst().detail("username"));
        assertEquals("invalid_user_credentials", events.get(1).error());
        assertTrue(events.get(1).raw().contains("\"userId\":\"u1\""), "el JSON del evento tal como llego");
        server.verify();
    }

    @Test
    void adminEventsCarryTheirAuthDetailsAndRepresentation() {
        server.expect(requestTo(BASE + "/admin-events?first=0&max=100"))
                .andRespond(withSuccess("""
                        [{"time":1700000003000,"realmId":"r","authDetails":{"realmId":"r","clientId":"mto-users-svc","userId":"svc","ipAddress":"10.0.0.9"},
                          "operationType":"UPDATE","resourceType":"USER","resourcePath":"users/8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21","representation":"{\\"enabled\\":false}"}]
                        """, MediaType.APPLICATION_JSON));

        List<KeycloakAdminEvent> events = eventsClient.adminEvents(0, 100);

        assertEquals(1, events.size());
        assertEquals("mto-users-svc", events.getFirst().clientId());
        assertEquals("users/8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21", events.getFirst().resourcePath());
        assertEquals("{\"enabled\":false}", events.getFirst().representation());
    }

    /** Lo que pide el lector para saber a que profundidad esta su marca: un evento, a la profundidad que sea. */
    @Test
    void oneEventIsAskedForAtAnyDepthAndPastTheEndThePageIsEmpty() {
        server.expect(requestTo(BASE + "/events?first=7500&max=1")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("""
                        [{"time":1700000001000,"type":"LOGIN","realmId":"r","clientId":"mto-frontend","userId":"u1"}]
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/admin-events?first=15000&max=1")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        assertEquals(1_700_000_001_000L, eventsClient.loginEvents(7500, 1).getFirst().time());
        assertTrue(eventsClient.adminEvents(15000, 1).isEmpty());
        server.verify();
    }

    @Test
    void anEmptyBodyIsAnEmptyPage() {
        server.expect(requestTo(BASE + "/events?first=0&max=100")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        assertTrue(eventsClient.loginEvents(0, 100).isEmpty());
    }

    @Test
    void aRefusedServiceAccountIsReportedAsSuchAndNotAsANetworkFailure() {
        server.expect(requestTo(BASE + "/events?first=0&max=100")).andRespond(withStatus(HttpStatus.FORBIDDEN));
        DirectoryUnavailableException failure = assertThrows(DirectoryUnavailableException.class, () -> eventsClient.loginEvents(0, 100));
        assertTrue(failure.getMessage().contains("realm-management"));
    }

    @Test
    void theDirectoryFindsAUserByExactUsername() {
        server.expect(requestTo(BASE + "/users?username=alice&exact=true&max=2"))
                .andRespond(withSuccess("""
                        [{"id":"u1","username":"alice","email":"alice@mto.local","enabled":true,"firstName":"Alice"}]
                        """, MediaType.APPLICATION_JSON));
        Optional<KeycloakUser> user = directoryClient.findUserByUsername("alice");
        assertEquals("alice@mto.local", user.orElseThrow().email());
        assertTrue(user.orElseThrow().isEnabled());
    }

    @Test
    void theDirectoryFindsAUserByIdAndADeletedOneIsEmpty() {
        server.expect(requestTo(BASE + "/users/u1"))
                .andRespond(withSuccess("""
                        {"id":"u1","username":"alice","email":"alice@mto.local","enabled":true}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/users/gone")).andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertEquals("alice", directoryClient.findUserById("u1").orElseThrow().username());
        assertTrue(directoryClient.findUserById("gone").isEmpty(), "una cuenta borrada ya no tiene direccion");
    }

    @Test
    void aMissingRoleHasNoMembersAndAServerErrorIsUnavailable() {
        server.expect(requestTo(BASE + "/roles/mto-nadie/users?first=0&max=200")).andRespond(withStatus(HttpStatus.NOT_FOUND));
        server.expect(requestTo(BASE + "/clients?clientId=mto-stock-api")).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertTrue(directoryClient.realmRoleMembers("mto-nadie", 0, 200).isEmpty());
        assertThrows(DirectoryUnavailableException.class, () -> directoryClient.findClient("mto-stock-api"));
    }

    @Test
    void aClientIsFoundByItsInternalIdAndAForeignOneIsNot() {
        server.expect(requestTo(BASE + "/clients/0f0f0f0f-1111-4222-8333-444444444444"))
                .andRespond(withSuccess("""
                        {"id":"0f0f0f0f-1111-4222-8333-444444444444","clientId":"mto-users-svc","enabled":true}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(BASE + "/clients/9a9a9a9a-1111-4222-8333-444444444444")).andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertEquals("mto-users-svc", directoryClient.findClientById("0f0f0f0f-1111-4222-8333-444444444444").orElseThrow().clientId());
        assertTrue(directoryClient.findClientById("9a9a9a9a-1111-4222-8333-444444444444").isEmpty(), "la consola de master no esta en el realm");
    }

    @Test
    void roleNamesWithSpacesAreEncodedInThePath() {
        server.expect(requestTo(BASE + "/roles/con%20espacio/composites/clients/c-uuid")).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        assertTrue(directoryClient.clientCompositesOfRealmRole("con espacio", "c-uuid").isEmpty());
    }

    /**
     * Un 404 es una respuesta de Keycloak, no una caida: con el circuito real (el de
     * {@code keycloakCircuitBreakerCustomizer}), tantos roles que no existen como llamadas hacen
     * falta para abrirlo lo dejan cerrado, y la llamada siguiente sale. Contandolos, las audiencias
     * que nombran un rol borrado abrian el circuito y paraban tambien al lector de eventos.
     */
    @Test
    void rolesAndUsersThatDoNotExistNeverOpenTheKeycloakCircuit() {
        KeycloakProperties properties = new KeycloakProperties("http://keycloak:8080", "mto", "mto-services",
                new KeycloakProperties.CircuitBreaker(4, 2, 50, Duration.ofMinutes(1), Duration.ofSeconds(5)), null, null);
        Resilience4JCircuitBreakerFactory factory = new Resilience4JCircuitBreakerFactory(
                CircuitBreakerRegistry.ofDefaults(), TimeLimiterRegistry.ofDefaults(), null);
        new KeycloakClientConfiguration().keycloakCircuitBreakerCustomizer(properties).customize(factory);
        RestKeycloakDirectoryClient directory = new RestKeycloakDirectoryClient(restClient,
                factory.create(KeycloakClientConfiguration.KEYCLOAK_CIRCUIT_BREAKER));
        for (int call = 0; call < 6; call++) {
            server.expect(requestTo(BASE + "/roles/mto-borrado/users?first=0&max=200")).andRespond(withStatus(HttpStatus.NOT_FOUND));
        }
        server.expect(requestTo(BASE + "/users/u1")).andRespond(withSuccess("""
                {"id":"u1","username":"alice","email":"alice@mto.local","enabled":true}
                """, MediaType.APPLICATION_JSON));

        for (int call = 0; call < 6; call++) {
            assertTrue(directory.realmRoleMembers("mto-borrado", 0, 200).isEmpty(), "un rol que no existe no tiene miembros");
        }

        assertEquals(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.CLOSED,
                factory.getCircuitBreakerRegistry().circuitBreaker(KeycloakClientConfiguration.KEYCLOAK_CIRCUIT_BREAKER).getState(),
                "los 404 han abierto el circuito");
        assertEquals("alice", directory.findUserById("u1").orElseThrow().username());
        server.verify();
    }

    /** Lo que si es una caida lo sigue abriendo: dos 500 de dos llamadas, y la tercera ya no sale. */
    @Test
    void serverErrorsStillOpenTheKeycloakCircuit() {
        KeycloakProperties properties = new KeycloakProperties("http://keycloak:8080", "mto", "mto-services",
                new KeycloakProperties.CircuitBreaker(4, 2, 50, Duration.ofMinutes(1), Duration.ofSeconds(5)), null, null);
        Resilience4JCircuitBreakerFactory factory = new Resilience4JCircuitBreakerFactory(
                CircuitBreakerRegistry.ofDefaults(), TimeLimiterRegistry.ofDefaults(), null);
        new KeycloakClientConfiguration().keycloakCircuitBreakerCustomizer(properties).customize(factory);
        RestKeycloakDirectoryClient directory = new RestKeycloakDirectoryClient(restClient,
                factory.create(KeycloakClientConfiguration.KEYCLOAK_CIRCUIT_BREAKER));
        server.expect(requestTo(BASE + "/users/u1")).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));
        server.expect(requestTo(BASE + "/users/u1")).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThrows(DirectoryUnavailableException.class, () -> directory.findUserById("u1"));
        assertThrows(DirectoryUnavailableException.class, () -> directory.findUserById("u1"));
        assertThrows(DirectoryUnavailableException.class, () -> directory.findUserById("u1"), "el circuito abierto es Keycloak no disponible");

        assertEquals(io.github.resilience4j.circuitbreaker.CircuitBreaker.State.OPEN,
                factory.getCircuitBreakerRegistry().circuitBreaker(KeycloakClientConfiguration.KEYCLOAK_CIRCUIT_BREAKER).getState());
        server.verify();
    }

    /**
     * Un Keycloak que acepta la conexion y no contesta al pedirle el token: el cliente de token por
     * defecto de Spring Security no tiene plazo. Con {@code app.keycloak.http.token-read-timeout} es
     * Keycloak no disponible dentro de ese plazo, sin esperar al TimeLimiter del circuito.
     */
    @Test
    void aKeycloakThatAcceptsTheTokenRequestAndNeverAnswersIsUnavailableWithinTheTimeout() throws Exception {
        try (ServerSocket mute = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            String keycloak = "http://127.0.0.1:" + mute.getLocalPort();
            RestKeycloakDirectoryClient wired = wiredDirectory(keycloak, keycloak + "/realms/mto/protocol/openid-connect/token");

            DirectoryUnavailableException down = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(DirectoryUnavailableException.class, () -> wired.findUserById("u1")),
                    "The token request has no timeout");

            assertInstanceOf(OAuth2AuthorizationException.class, down.getCause(), "It is the token request that timed out");
        }
    }

    /**
     * El cliente de token con plazo sigue siendo el de OAuth2: manda el formulario de
     * client_credentials con el secreto en Basic, lee la respuesta de token (el Bearer sale hacia la
     * Admin API), convierte un 400 de OAuth2 en su error y deja leer el 401 de un secreto rechazado.
     */
    @Test
    void theTokenClientWithTimeoutsStillSpeaksOAuth2TheTokenTravelsAsBearerAndARefusedSecretIsItsError() throws Exception {
        List<String> tokenRequests = new CopyOnWriteArrayList<>();
        List<String> bearers = new CopyOnWriteArrayList<>();
        HttpServer keycloak = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        keycloak.createContext("/realms/mto/protocol/openid-connect/token", exchange -> {
            tokenRequests.add(exchange.getRequestHeaders().getFirst("Content-Type") + "|" + exchange.getRequestHeaders().getFirst("Authorization")
                    + "|" + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"access_token\":\"the-token\",\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        keycloak.createContext("/realms/disabled/token", exchange -> respond(exchange, 400,
                "{\"error\":\"unauthorized_client\",\"error_description\":\"Client not enabled to retrieve service account\"}"));
        keycloak.createContext("/realms/refused/token", exchange -> {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"mto\"");
            respond(exchange, 401, "{\"error\":\"invalid_client\",\"error_description\":\"Invalid client or Invalid client credentials\"}");
        });
        keycloak.createContext("/admin/realms/mto/users/", exchange -> {
            bearers.add(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 200, "{\"id\":\"u1\",\"username\":\"alice\",\"email\":\"alice@mto.local\",\"enabled\":true}");
        });
        keycloak.start();
        try {
            String base = "http://127.0.0.1:" + keycloak.getAddress().getPort();

            Optional<KeycloakUser> user = wiredDirectory(base, base + "/realms/mto/protocol/openid-connect/token").findUserById("u1");

            assertEquals("alice", user.orElseThrow().username());
            assertEquals(List.of("Bearer the-token"), bearers);
            assertEquals(1, tokenRequests.size());
            assertTrue(tokenRequests.getFirst().startsWith("application/x-www-form-urlencoded"), tokenRequests.getFirst());
            assertTrue(tokenRequests.getFirst().contains("|Basic "), tokenRequests.getFirst());
            assertTrue(tokenRequests.getFirst().endsWith("grant_type=client_credentials"), tokenRequests.getFirst());

            // Un 400 con el error de OAuth2 lo lee OAuth2ErrorResponseErrorHandler: llega su codigo.
            DirectoryUnavailableException disabled = assertThrows(DirectoryUnavailableException.class,
                    () -> wiredDirectory(base, base + "/realms/disabled/token").findUserById("u1"));
            assertEquals("unauthorized_client", assertInstanceOf(OAuth2AuthorizationException.class, disabled.getCause()).getError()
                    .getErrorCode(), "The OAuth2 error handler is still there");

            // El 401 de un secreto rechazado (con su WWW-Authenticate) se lee, como con el cliente por defecto:
            // el manejador de OAuth2 solo interpreta el 400, y lo demas llega como invalid_token_response con el estado.
            DirectoryUnavailableException refused = assertThrows(DirectoryUnavailableException.class,
                    () -> wiredDirectory(base, base + "/realms/refused/token").findUserById("u1"));
            OAuth2AuthorizationException error = assertInstanceOf(OAuth2AuthorizationException.class, refused.getCause());
            assertEquals("invalid_token_response", error.getError().getErrorCode());
            assertTrue(error.getError().getDescription().contains("401") && error.getError().getDescription().contains("invalid_client"),
                    error.getError().getDescription());
        } finally {
            keycloak.stop(0);
        }
    }

    /** El directorio sobre el RestClient que arma la configuracion real, con su gestor de tokens, contra ese Keycloak y con plazos de test. */
    private RestKeycloakDirectoryClient wiredDirectory(String keycloakUrl, String tokenUri) {
        ClientRegistration registration = ClientRegistration.withRegistrationId("mto-services")
                .clientId("mto-notification-svc")
                .clientSecret("not-a-secret")
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .tokenUri(tokenUri)
                .build();
        ClientRegistrationRepository registrations = new InMemoryClientRegistrationRepository(registration);
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("registrations", registrations);
        beans.registerSingleton("authorizedClients", new InMemoryOAuth2AuthorizedClientService(registrations));
        Duration timeout = Duration.ofMillis(300);
        RestClient wired = new KeycloakClientConfiguration().keycloakRestClient(RestClient.builder(),
                new KeycloakProperties(keycloakUrl, "mto", "mto-services", null, null, null),
                new KeycloakHttpProperties(timeout, timeout, timeout, timeout),
                beans.getBeanProvider(ClientRegistrationRepository.class), beans.getBeanProvider(OAuth2AuthorizedClientService.class));
        return new RestKeycloakDirectoryClient(wired, passThrough);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (exchange) {
            exchange.getResponseBody().write(body);
        }
    }

    /** Un circuito que solo ejecuta: lo que se prueba aqui es la traduccion de errores, no Resilience4j. */
    private static final class PassThroughCircuitBreaker implements CircuitBreaker {
        @Override
        public <T> T run(Supplier<T> toRun, Function<Throwable, T> fallback) {
            try {
                return toRun.get();
            } catch (RuntimeException failure) {
                return fallback.apply(failure);
            }
        }
    }
}
