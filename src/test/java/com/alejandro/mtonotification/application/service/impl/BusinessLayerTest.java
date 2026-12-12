package com.alejandro.mtonotification.application.service.impl;

import com.alejandro.mtonotification.application.dto.delivery.Recipient;
import com.alejandro.mtonotification.application.dto.keycloak.KeycloakAdminEvent;
import com.alejandro.mtonotification.application.dto.keycloak.KeycloakClient;
import com.alejandro.mtonotification.application.dto.keycloak.KeycloakEvent;
import com.alejandro.mtonotification.application.dto.keycloak.KeycloakRole;
import com.alejandro.mtonotification.application.dto.keycloak.KeycloakUser;
import com.alejandro.mtonotification.application.dto.admin.DeadLetterPeekResponse;
import com.alejandro.mtonotification.application.dto.admin.DeadLetterQueuesResponse;
import com.alejandro.mtonotification.application.dto.admin.DeadLetterReprocessResponse;
import com.alejandro.mtonotification.application.dto.deadletter.DeadLetter;
import com.alejandro.mtonotification.application.dto.deadletter.DeadLetterQueueDepth;
import com.alejandro.mtonotification.application.dto.deadletter.DeadLetterReprocessing;
import com.alejandro.mtonotification.application.dto.deadletter.ReprocessedDeadLetter;
import com.alejandro.mtonotification.application.dto.messaging.FailedInboxMessage;
import com.alejandro.mtonotification.application.dto.messaging.InboxMessageCommand;
import com.alejandro.mtonotification.application.dto.messaging.InboxProcessingResult;
import com.alejandro.mtonotification.application.dto.messaging.SourceActor;
import com.alejandro.mtonotification.application.dto.messaging.SourceEnvelope;
import com.alejandro.mtonotification.application.dto.messaging.SourceEventContext;
import com.alejandro.mtonotification.application.exception.DirectoryUnavailableException;
import com.alejandro.mtonotification.application.exception.UnprocessableSourceEventException;
import com.alejandro.mtonotification.application.exception.ConflictException;
import com.alejandro.mtonotification.application.exception.ValidationException;
import com.alejandro.mtonotification.application.service.DeadLetterQueues;
import com.alejandro.mtonotification.configuration.security.CurrentUserService;
import com.alejandro.mtonotification.infrastructure.persistence.entity.InboxMessage;
import com.alejandro.mtonotification.infrastructure.persistence.entity.InboxMessageStatus;
import com.alejandro.mtonotification.infrastructure.persistence.repository.InboxMessageRepository;
import org.springframework.beans.factory.ObjectProvider;
import com.alejandro.mtonotification.application.service.ActivityIngestor;
import com.alejandro.mtonotification.application.service.AudienceResolver;
import com.alejandro.mtonotification.application.service.BurstAggregator;
import com.alejandro.mtonotification.application.service.DeliveryChannel;
import com.alejandro.mtonotification.application.service.DeliveryDispatcher;
import com.alejandro.mtonotification.application.service.DeliveryRelayService;
import com.alejandro.mtonotification.application.service.DerivedEventDetector;
import com.alejandro.mtonotification.application.service.InboxMessageService;
import com.alejandro.mtonotification.application.service.KeycloakDirectoryClient;
import com.alejandro.mtonotification.application.service.KeycloakEventsClient;
import com.alejandro.mtonotification.application.service.KeycloakEventsPoller;
import com.alejandro.mtonotification.application.service.NotificationFactory;
import com.alejandro.mtonotification.application.service.RuleEngine;
import com.alejandro.mtonotification.application.service.RuleRepository;
import com.alejandro.mtonotification.application.service.SourceCursorService;
import com.alejandro.mtonotification.application.service.ThrottleGate;
import com.alejandro.mtonotification.configuration.keycloak.KeycloakProperties;
import com.alejandro.mtonotification.configuration.notification.NotificationProperties;
import com.alejandro.mtonotification.domain.model.ActivityCategory;
import com.alejandro.mtonotification.domain.model.ActivityEventDraft;
import com.alejandro.mtonotification.domain.model.ActivitySeverity;
import com.alejandro.mtonotification.domain.model.ActivityTypes;
import com.alejandro.mtonotification.domain.model.Actor;
import com.alejandro.mtonotification.domain.model.ActorKind;
import com.alejandro.mtonotification.domain.model.Audience;
import com.alejandro.mtonotification.domain.model.EventTypeMatcher;
import com.alejandro.mtonotification.domain.model.NotificationRule;
import com.alejandro.mtonotification.domain.model.Subject;
import com.alejandro.mtonotification.infrastructure.persistence.entity.ActivityEvent;
import com.alejandro.mtonotification.infrastructure.persistence.entity.Delivery;
import com.alejandro.mtonotification.infrastructure.persistence.entity.DeliveryScope;
import com.alejandro.mtonotification.infrastructure.persistence.entity.DeliveryStatus;
import com.alejandro.mtonotification.infrastructure.persistence.entity.Notification;
import com.alejandro.mtonotification.infrastructure.persistence.entity.SourceKind;
import com.alejandro.mtonotification.infrastructure.persistence.repository.ActivityEventRepository;
import com.alejandro.mtonotification.support.RecordingInetAddressResolverProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Los servicios con dobles: el motor de reglas, la ingesta, los adaptadores de Keycloak, de
 * datos maestros, de los trabajos de configuracion, de mto-users, de mto-maintenance y de mto-stock
 * (estos cuatro con los ejemplos que cada productor versiona; los dos ultimos, ademas, con sus
 * reglas reales pasando por el motor), el detector de rachas, el correlador de usuarios, el
 * despachador y el resolutor de audiencias. Lo que decide la base de datos (idempotencia, rafagas, frenos, la
 * fusion en si) se prueba contra PostgreSQL en los {@code *DataJpaTest}.
 */
class BusinessLayerTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final String USER_ID = "8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21";

    /** Un ejemplo de {@code src/test/resources/contracts}, copiado del repositorio del productor, leido como lo lee el consumidor. */
    static SourceEnvelope fixture(String path) {
        try {
            return JSON.readValue(new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8), SourceEnvelope.class);
        } catch (IOException missing) {
            throw new UncheckedIOException(missing);
        }
    }

    static ActivityEventDraft ingested(ActivityIngestor ingestor) {
        ArgumentCaptor<ActivityEventDraft> captor = ArgumentCaptor.forClass(ActivityEventDraft.class);
        verify(ingestor).ingest(captor.capture());
        return captor.getValue();
    }

    static ActivityEvent line(String source, String type, Actor actor, String subjectType, String subjectId, Instant at) {
        ActivityEvent event = new TestEvent();
        ReflectionTestUtils.setField(event, "id", UUID.randomUUID());
        event.setSourceService(source);
        event.setSourceEventId(UUID.randomUUID().toString());
        event.setType(type);
        event.setCategory(ActivityCategory.ofType(type));
        event.setSeverity(ActivitySeverity.INFO);
        event.setOccurredAt(at);
        event.setRecordedAt(at);
        event.setActorKind(actor.kind());
        event.setActorUsername(actor.username());
        event.setActorId(actor.id());
        event.setSubjectType(subjectType);
        event.setSubjectId(subjectId);
        event.setEventCount(1);
        event.setPayload("{}");
        return event;
    }

    static NotificationProperties properties() {
        return new NotificationProperties("classpath:notification-rules.yml", null, null, null, null, null, null, null, null);
    }

    static KeycloakProperties keycloakProperties() {
        return new KeycloakProperties("http://keycloak:8080", "mto", "mto-services", null, null, null);
    }

    static ActivityEvent event(String type, ActivityCategory category, ActivitySeverity severity, String username, String ip) {
        ActivityEvent event = new TestEvent();
        ReflectionTestUtils.setField(event, "id", UUID.randomUUID());
        event.setSourceService("test");
        event.setSourceEventId(UUID.randomUUID().toString());
        event.setType(type);
        event.setCategory(category);
        event.setSeverity(severity);
        event.setOccurredAt(Instant.parse("2026-09-28T10:00:00Z"));
        event.setRecordedAt(Instant.now());
        event.setActorKind(username == null ? ActorKind.SYSTEM : ActorKind.PERSON);
        event.setActorUsername(username);
        event.setActorId(username == null ? null : "id-" + username);
        event.setSubjectType("user");
        event.setSubjectId(username == null ? null : "id-" + username);
        event.setEventCount(1);
        event.setPayload("{}");
        try {
            event.setIpAddress(ip == null ? null : InetAddress.getByName(ip));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
        return event;
    }

    static NotificationRule rule(String key, String event, String when, List<String> audiences, List<String> channels,
                                 String title, NotificationRule.Throttle throttle) {
        return new NotificationRule(key, EventTypeMatcher.of(List.of(event)), when, null, audiences, channels, title, null, null, throttle);
    }

    private static final class TestEvent extends ActivityEvent {
    }

    // ---------------------------------------------------------------------------------------
    // Motor de reglas
    // ---------------------------------------------------------------------------------------

    @Nested
    class Rules {

        private final RuleRepository repository = mock(RuleRepository.class);
        private final ThrottleGate throttle = mock(ThrottleGate.class);
        private final NotificationFactory factory = mock(NotificationFactory.class);
        private final RuleEngineImpl engine = new RuleEngineImpl(repository, new RuleExpressionEvaluator(), throttle, factory);

        @Test
        void aMatchingRuleRendersItsTemplatesAndAudiences() {
            when(repository.variables()).thenReturn(Map.of("limit", 3));
            when(repository.rules()).thenReturn(List.of(rule("streak", ActivityTypes.ACCESS_LOGIN_STREAK,
                    "payload.count >= vars['limit']", List.of("PROFILE:mto-ops", "USER:#{payload.value}", "USER:#{payload.missing}"),
                    List.of("inbox", "email"), "Racha de #{payload.value}: #{payload.count} fallos", null)));
            when(factory.create(any())).thenAnswer(invocation -> Notification.builder().build());

            List<Notification> created = engine.evaluate(
                    event(ActivityTypes.ACCESS_LOGIN_STREAK, ActivityCategory.ACCESS, ActivitySeverity.CRITICAL, "alice", null),
                    Map.of("value", "alice", "count", 3));

            assertEquals(1, created.size());
            ArgumentCaptor<NotificationFactory.NotificationDraft> draft = ArgumentCaptor.forClass(NotificationFactory.NotificationDraft.class);
            verify(factory).create(draft.capture());
            assertEquals("Racha de alice: 3 fallos", draft.getValue().title());
            assertEquals(List.of(Audience.profile("mto-ops"), Audience.user("alice")), draft.getValue().audiences(),
                    "una audiencia que queda en blanco se omite");
            assertEquals(ActivitySeverity.CRITICAL, draft.getValue().severity(), "sin gravedad en la regla, la del evento");
            assertEquals(List.of("inbox", "email"), draft.getValue().channels());
        }

        @Test
        void aFalseConditionOrAClosedThrottleCreatesNothing() {
            when(repository.variables()).thenReturn(Map.of());
            when(repository.rules()).thenReturn(List.of(
                    rule("cond", ActivityTypes.ACCESS_LOGIN, "payload.count > 10", List.of("PROFILE:mto-ops"), List.of(), "t", null),
                    rule("thr", ActivityTypes.ACCESS_LOGIN, null, List.of("PROFILE:mto-ops"), List.of(), "t",
                            new NotificationRule.Throttle(Duration.ofMinutes(5), "#{event.actorUsername}"))));
            when(throttle.tryAcquire(eq("thr"), eq("alice"), eq(Duration.ofMinutes(5)))).thenReturn(false);

            assertTrue(engine.evaluate(event(ActivityTypes.ACCESS_LOGIN, ActivityCategory.ACCESS, ActivitySeverity.INFO, "alice", null),
                    Map.of("count", 1)).isEmpty());
            verify(factory, never()).create(any());
        }

        @Test
        void aRuleThatCannotBeEvaluatedIsSkippedWithoutBreakingTheOthers() {
            when(repository.variables()).thenReturn(Map.of());
            when(repository.rules()).thenReturn(List.of(
                    rule("broken", ActivityTypes.ACCESS_LOGIN, "payload.count.nonsense()", List.of("PROFILE:mto-ops"), List.of(), "t", null),
                    rule("fine", ActivityTypes.ACCESS_LOGIN, null, List.of("PROFILE:mto-ops"), List.of(), "t", null)));
            when(factory.create(any())).thenAnswer(invocation -> Notification.builder().build());

            assertEquals(1, engine.evaluate(event(ActivityTypes.ACCESS_LOGIN, ActivityCategory.ACCESS, ActivitySeverity.INFO, "alice", null),
                    Map.of("count", 1)).size());
        }

        @Test
        void aMissingPayloadKeyIsNullNotAnError() {
            RuleExpressionEvaluator evaluator = new RuleExpressionEvaluator();
            Map<String, Object> scope = Map.of("payload", Map.of("a", 1), "event", Map.of(), "vars", Map.of());
            assertFalse(evaluator.condition("payload.b == 1", scope));
            assertTrue(evaluator.condition("payload.b == null", scope));
            assertEquals("x--", evaluator.render("x-#{payload.b}-", scope));
            assertEquals("literal", evaluator.render("literal", scope));
            assertEquals("A", evaluator.render("#{payload.c ?: 'A'}", scope));
        }
    }

    // ---------------------------------------------------------------------------------------
    // Ingesta y detectores
    // ---------------------------------------------------------------------------------------

    @Nested
    class Ingestion {

        private final ActivityEventRepository repository = mock(ActivityEventRepository.class);
        private final RuleEngine ruleEngine = mock(RuleEngine.class);
        private final DerivedEventDetector detector = mock(DerivedEventDetector.class);
        private final ActivityIngestorImpl ingestor = new ActivityIngestorImpl(repository, ruleEngine, List.of(detector), new JsonPayloads(JSON));

        private final ActivityEventDraft draft = ActivityEventDraft.builder()
                .source("keycloak-login", "fp-1").type(ActivityTypes.ACCESS_LOGIN).occurredAt(Instant.now())
                .actor(Actor.person("alice", "u1")).ipAddress("10.0.0.1").payload(Map.of("username", "alice")).build();

        @Test
        void aNewLineRunsTheRulesAndTheDetectors() {
            ActivityEvent stored = event(ActivityTypes.ACCESS_LOGIN, ActivityCategory.ACCESS, ActivitySeverity.INFO, "alice", "10.0.0.1");
            when(repository.insertIfMissing(eq("keycloak-login"), eq("fp-1"), eq("ACCESS"), eq(ActivityTypes.ACCESS_LOGIN), eq("INFO"),
                    any(), eq("PERSON"), eq("alice"), eq("u1"), any(), any(), any(), any(), eq("10.0.0.1"), eq(1), anyString())).thenReturn(1);
            when(repository.findBySourceServiceAndSourceEventId("keycloak-login", "fp-1")).thenReturn(Optional.of(stored));

            Optional<ActivityEvent> result = ingestor.ingest(draft);

            assertTrue(result.isPresent());
            verify(ruleEngine).evaluate(eq(stored), eq(Map.of("username", "alice")));
            verify(detector).afterIngested(stored, draft);
        }

        @Test
        void aRepeatedLineRunsNothing() {
            when(repository.insertIfMissing(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    any(), any(), anyInt(), any())).thenReturn(0);

            assertTrue(ingestor.ingest(draft).isEmpty());
            verify(ruleEngine, never()).evaluate(any(), any());
            verify(detector, never()).afterIngested(any(), any());
        }

        @Test
        void threeFailuresOfTheSameUserMakeOneStreakWithAStableKey() {
            ActivityIngestor derived = mock(ActivityIngestor.class);
            when(derived.ingest(any())).thenReturn(Optional.empty());
            FailedLoginStreakDetector detectorUnderTest = new FailedLoginStreakDetector(repository, derived, properties());
            ActivityEvent third = event(ActivityTypes.ACCESS_LOGIN_FAILED, ActivityCategory.ACCESS, ActivitySeverity.WARNING, "alice", "10.0.0.1");
            Instant earliest = third.getOccurredAt().minus(Duration.ofMinutes(4));
            when(repository.countByTypeAndActorInWindow(eq(ActivityTypes.ACCESS_LOGIN_FAILED), eq("alice"), any(), any())).thenReturn(3L);
            when(repository.earliestByTypeAndActorInWindow(eq(ActivityTypes.ACCESS_LOGIN_FAILED), eq("alice"), any(), any())).thenReturn(earliest);
            when(repository.countByTypeAndIpInWindow(eq(ActivityTypes.ACCESS_LOGIN_FAILED), eq("10.0.0.1"), any(), any())).thenReturn(2L);

            detectorUnderTest.afterIngested(third, draft);

            ArgumentCaptor<ActivityEventDraft> streak = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(derived, times(1)).ingest(streak.capture());
            assertEquals(ActivityTypes.ACCESS_LOGIN_STREAK, streak.getValue().type());
            assertEquals("streak:username:alice:" + earliest.toEpochMilli(), streak.getValue().sourceEventId(),
                    "el cuarto fallo en la misma ventana calcula la misma clave y no inserta nada");
            assertEquals(ActivitySeverity.CRITICAL, streak.getValue().severity());
            assertEquals(3L, streak.getValue().payload().get("count"));
            assertEquals("alice", streak.getValue().actor().username());
        }

        @Test
        void belowTheThresholdNothingIsDerivedAndOnlyFailedLoginsAreLookedAt() {
            ActivityIngestor derived = mock(ActivityIngestor.class);
            FailedLoginStreakDetector detectorUnderTest = new FailedLoginStreakDetector(repository, derived, properties());
            when(repository.countByTypeAndActorInWindow(any(), any(), any(), any())).thenReturn(2L);
            when(repository.countByTypeAndIpInWindow(any(), any(), any(), any())).thenReturn(1L);

            detectorUnderTest.afterIngested(event(ActivityTypes.ACCESS_LOGIN_FAILED, ActivityCategory.ACCESS, ActivitySeverity.WARNING, "alice", "10.0.0.1"), draft);
            detectorUnderTest.afterIngested(event(ActivityTypes.ACCESS_LOGIN, ActivityCategory.ACCESS, ActivitySeverity.INFO, "alice", "10.0.0.1"), draft);

            verify(derived, never()).ingest(any());
            verify(repository, times(1)).countByTypeAndActorInWindow(any(), any(), any(), any());
        }
    }

    // ---------------------------------------------------------------------------------------
    // Datos maestros: directo o rafaga
    // ---------------------------------------------------------------------------------------

    @Nested
    class MasterData {

        private final ActivityIngestor ingestor = mock(ActivityIngestor.class);
        private final BurstAggregator bursts = mock(BurstAggregator.class);
        private final MasterDataSourceAdapter adapter = new MasterDataSourceAdapter(ingestor, bursts, properties());
        private final SourceEventContext context = new SourceEventContext("master-data", 7L, "mto.master-data.profile.updated");

        private SourceEnvelope envelope(String entity, String operation, SourceActor actor, String correlationId) {
            return new SourceEnvelope(UUID.randomUUID(), entity + "-42", "mto-configuration", Instant.parse("2026-09-28T10:00:00Z"),
                    "MASTER_DATA_" + entity.toUpperCase().replace('-', '_') + "_" + operation.toUpperCase(),
                    Map.of("entityName", entity, "entityId", "42", "operation", operation.toUpperCase(),
                            "values", Map.of("code", "P-42", "name", "Perfil 42")), "hash", actor, correlationId);
        }

        @Test
        void anUpdateOfAProfileGoesToABurstWithActorAndCorrelation() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());
            adapter.handle(envelope("profile", "updated", new SourceActor("u1", "alice", "PERSON"), "job-9"), context);

            verify(bursts).record(eq("mto-configuration"), eq("profile"), eq("updated"), eq(Actor.person("alice", "u1")),
                    eq("job-9"), eq("42"), eq(Instant.parse("2026-09-28T10:00:00Z")));
            verify(ingestor, never()).ingest(any());
        }

        @Test
        void aDeletedTrackAndACreatedPackageAreDirectLines() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());
            adapter.handle(envelope("track", "deleted", null, null), context);
            adapter.handle(envelope("execution-package", "created", null, null), context);

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(2)).ingest(drafts.capture());
            assertEquals("configuration.track.deleted", drafts.getAllValues().get(0).type());
            assertEquals(ActivitySeverity.WARNING, drafts.getAllValues().get(0).severity());
            assertEquals("P-42", drafts.getAllValues().get(0).subject().label());
            assertEquals("configuration.execution-package.created", drafts.getAllValues().get(1).type());
            verify(bursts, never()).record(any(), any(), any(), any(), any(), any(), any());
        }

        @Test
        void anAccessPointOfATrackIsAMasterDataEntityAndItsChangesGoToABurst() {
            adapter.handle(fixture("contracts/mto-configuration/master-data-track-access-point-updated.json"), context);
            verify(bursts).record(eq("mto-configuration"), eq("track-access-point"), eq("updated"), eq(Actor.person("config.editor",
                    "6f1b1c8e-0000-4000-8000-000000000001")), eq("5d2e7f10-2222-4333-8444-555555555555"), eq("77"),
                    eq(Instant.parse("2026-10-17T07:00:00Z")));
            assertTrue(ActivityTypes.isKnown(ActivityTypes.masterDataType("track-access-point", "deleted")));
            assertFalse(adapter.isDirect("track-access-point", "deleted"), "la baja de un acceso no es una baja de infraestructura de mantenimiento");
            verify(ingestor, never()).ingest(any());
        }

        /**
         * Los nueve ejemplos de datos maestros que versiona mto-configuration, tal cual: cada uno pasa por
         * el adaptador como una actualizacion que va a una rafaga, con su entidad, aunque traiga claves
         * anidadas que aqui no se leen (los {@code disconnectors} del perfil, las agujas del aislador).
         */
        @Test
        void everyMasterDataExampleOfConfigurationGoesToABurstOfItsEntity() {
            List<String> entities = List.of("cantilever", "disconnector", "execution-package", "profile",
                    "section-insulator", "station", "steady-arm", "track", "track-access-point");
            for (String entity : entities) {
                adapter.handle(fixture("contracts/mto-configuration/master-data-" + entity + "-updated.json"), context);
            }

            ArgumentCaptor<String> recorded = ArgumentCaptor.forClass(String.class);
            verify(bursts, times(entities.size())).record(eq("mto-configuration"), recorded.capture(), eq("updated"),
                    any(), any(), any(), any());
            assertEquals(entities, recorded.getAllValues());
            verify(ingestor, never()).ingest(any());
        }

        @Test
        void aDeletedCantileverIsAggregatedAndAnUnknownOperationIsPermanent() {
            adapter.handle(envelope("cantilever", "deleted", null, null), context);
            verify(bursts).record(eq("mto-configuration"), eq("cantilever"), eq("deleted"), any(), any(), eq("42"), any());

            SourceEnvelope broken = new SourceEnvelope(UUID.randomUUID(), "x", "mto-configuration", Instant.now(), "X",
                    Map.of("entityName", "profile", "operation", "RENAMED"), null, null, null);
            assertThrows(UnprocessableSourceEventException.class, () -> adapter.handle(broken, context));
            SourceEnvelope nameless = new SourceEnvelope(UUID.randomUUID(), "x", "mto-configuration", Instant.now(), "X",
                    Map.of("operation", "CREATED"), null, null, null);
            assertThrows(UnprocessableSourceEventException.class, () -> adapter.handle(nameless, context));
        }

        @Test
        void theDispatcherRoutesBySourceAndRefusesTwoAdaptersForOne() {
            DispatchingSourceEventHandler handler = new DispatchingSourceEventHandler(List.of(adapter));
            assertThrows(UnprocessableSourceEventException.class, () -> handler.handle(envelope("profile", "updated", null, null),
                    new SourceEventContext("maintenance", null, null)));
            assertThrows(IllegalStateException.class, () -> new DispatchingSourceEventHandler(List.of(adapter, adapter)));
        }

        @Test
        void theIdempotentProcessorRecordsTheFailureAfterTheAttemptAndRethrows() {
            InboxMessageService inbox = mock(InboxMessageService.class);
            when(inbox.process(any(), any())).thenThrow(new IllegalStateException("database is down"));
            IdempotentSourceEventProcessor processor = new IdempotentSourceEventProcessor(inbox, (envelope, ctx) -> { });
            InboxMessageCommand command = new InboxMessageCommand("m1", "mto-configuration", "X", null, null, null, null, null, "h", "{}", null);

            assertThrows(IllegalStateException.class, () -> processor.process(command, envelope("profile", "updated", null, null), context));
            verify(inbox).recordFailure(eq(command), any(IllegalStateException.class));
        }
    }

    // ---------------------------------------------------------------------------------------
    // Keycloak: adaptadores y lector
    // ---------------------------------------------------------------------------------------

    @Nested
    class Keycloak {

        private final KeycloakLoginEventAdapter loginAdapter = new KeycloakLoginEventAdapter();
        private final KeycloakDirectoryClient directory = mock(KeycloakDirectoryClient.class);
        private final KeycloakAdminEventAdapter adminAdapter = new KeycloakAdminEventAdapter(keycloakProperties(), JSON, directory);

        @Test
        void aLoginErrorBecomesAFailedAccessWithOnlyWhitelistedDetails() {
            KeycloakEvent event = new KeycloakEvent(1_700_000_000_000L, "LOGIN_ERROR", "realm", "mto-frontend", "u1", null, "10.0.0.1",
                    "invalid_user_credentials", Map.of("username", "alice", "auth_method", "openid-connect", "code_id", "secret-code",
                            "redirect_uri", "http://x"), "{}");
            ActivityEventDraft draft = loginAdapter.toDraft(event).orElseThrow();

            assertEquals(ActivityTypes.ACCESS_LOGIN_FAILED, draft.type());
            assertEquals(ActivitySeverity.WARNING, draft.severity());
            assertEquals("alice", draft.actor().username());
            assertEquals("10.0.0.1", draft.ipAddress());
            assertEquals(Instant.ofEpochMilli(1_700_000_000_000L), draft.occurredAt());
            assertEquals("invalid_user_credentials", draft.payload().get("error"));
            assertEquals("openid-connect", draft.payload().get("auth_method"));
            assertFalse(draft.payload().containsKey("code_id"));
            assertFalse(draft.payload().containsKey("redirect_uri"));
            assertEquals(KeycloakLoginEventAdapter.fingerprint(event), draft.sourceEventId());
            assertEquals(KeycloakLoginEventAdapter.SOURCE_SERVICE, draft.sourceService());
        }

        @Test
        void machineNoiseIsIgnoredAndUnknownTypesBecomeAccessOther() {
            KeycloakEvent noise = new KeycloakEvent(1L, "CLIENT_LOGIN", null, "mto-maintenance-svc", null, null, null, null, Map.of(), null);
            assertTrue(loginAdapter.toDraft(noise).isEmpty());
            KeycloakEvent unknown = new KeycloakEvent(1L, "SOMETHING_NEW", null, null, "u1", null, null, null, Map.of(), null);
            assertEquals(ActivityTypes.ACCESS_OTHER, loginAdapter.toDraft(unknown).orElseThrow().type());
            KeycloakEvent lockout = new KeycloakEvent(1L, "USER_DISABLED_BY_PERMANENT_LOCKOUT", null, null, "u1", null, null, null,
                    Map.of("username", "bob"), null);
            ActivityEventDraft draft = loginAdapter.toDraft(lockout).orElseThrow();
            assertEquals(ActivityTypes.ACCESS_LOCKOUT, draft.type());
            assertEquals(ActivitySeverity.CRITICAL, draft.severity());
            assertEquals(true, draft.payload().get("permanent"));
        }

        @Test
        void anAdminEventIsClassifiedByItsPathAndItsClient() {
            // authDetails.clientId es el id interno del cliente, no su clientId: el directorio lo traduce.
            String usersSvcInternalId = "0f0f0f0f-1111-4222-8333-444444444444";
            String masterConsoleInternalId = "9a9a9a9a-1111-4222-8333-444444444444";
            when(directory.findClientById(usersSvcInternalId)).thenReturn(Optional.of(new KeycloakClient(usersSvcInternalId, "mto-users-svc")));
            when(directory.findClientById(masterConsoleInternalId)).thenReturn(Optional.empty());

            KeycloakAdminEvent fromApp = new KeycloakAdminEvent(1L, "realm", new KeycloakAdminEvent.AuthDetails("realm", usersSvcInternalId, "svc", "10.0.0.2"),
                    "UPDATE", "USER", "users/8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21", null, null, "{}");
            ActivityEventDraft app = adminAdapter.toDraft(fromApp).orElseThrow();
            assertEquals(ActivityTypes.USERS_ADMIN_USER_UPDATED, app.type());
            assertEquals(ActorKind.SERVICE, app.actor().kind());
            assertEquals("service-account-mto-users-svc", app.actor().username());
            assertEquals("8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21", app.subject().id());
            assertEquals("mto-users-svc", app.payload().get("clientId"));
            assertEquals("realm", app.payload().get("authRealmId"));
            assertNull(app.ipAddress(), "la IP no vive fuera de ACCESS");

            // La consola de master (o kcadm): un cliente que no esta en el realm se queda con su UUID y es una persona.
            KeycloakAdminEvent fromConsole = new KeycloakAdminEvent(1L, "realm", new KeycloakAdminEvent.AuthDetails("master", masterConsoleInternalId, "admin-id", null),
                    "CREATE", "CLIENT_ROLE_MAPPING", "users/8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21/role-mappings/clients/abc",
                    "[{\"id\":\"r1\",\"name\":\"stock-read\"},{\"id\":\"r2\",\"name\":\"stock-write\"}]", null, "{}");
            ActivityEventDraft console = adminAdapter.toDraft(fromConsole).orElseThrow();
            assertEquals(ActivityTypes.USERS_ADMIN_CLIENT_ROLES_ADDED, console.type());
            assertEquals(ActorKind.PERSON, console.actor().kind());
            assertEquals("admin-id", console.actor().id());
            assertEquals(masterConsoleInternalId, console.payload().get("clientId"));
            assertEquals("master", console.payload().get("authRealmId"));
            assertEquals(List.of("stock-read", "stock-write"), console.payload().get("roles"));

            // El directorio se pregunta una vez por cliente.
            adminAdapter.toDraft(fromApp);
            adminAdapter.toDraft(fromConsole);
            verify(directory, times(1)).findClientById(usersSvcInternalId);
            verify(directory, times(1)).findClientById(masterConsoleInternalId);

            assertEquals(ActivityTypes.USERS_ADMIN_PASSWORD_RESET, KeycloakAdminEventAdapter.type("ACTION", "USER", "users/8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21/reset-password"));
            assertEquals(ActivityTypes.USERS_ADMIN_SESSION_DELETED, KeycloakAdminEventAdapter.type("DELETE", "USER_SESSION", "sessions/8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21"));
            assertEquals(ActivityTypes.USERS_ADMIN_OTHER, KeycloakAdminEventAdapter.type("UPDATE", "REALM", "realm"));
        }

        @Test
        void aDirectoryOutageWhileResolvingTheClientLeavesTheEventForTheNextPass() {
            when(directory.findClientById(anyString())).thenThrow(new DirectoryUnavailableException("Keycloak is down"));
            KeycloakAdminEvent event = new KeycloakAdminEvent(1L, "realm", new KeycloakAdminEvent.AuthDetails("realm", "1b1b1b1b-1111-4222-8333-444444444444", "svc", null),
                    "UPDATE", "USER", "users/8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21", null, null, "{}");

            assertThrows(DirectoryUnavailableException.class, () -> adminAdapter.toDraft(event));
            KeycloakAdminEvent withoutClient = new KeycloakAdminEvent(1L, "realm", new KeycloakAdminEvent.AuthDetails("realm", null, "svc", null),
                    "UPDATE", "USER", "users/8d1f6d33-8c9e-4c0d-9f5b-2b1c0f3a4e21", null, null, "{}");
            assertNull(adminAdapter.toDraft(withoutClient).orElseThrow().payload().get("clientId"));
        }

        @Test
        void thePollerPagesNewestFirstUntilTheWatermarkAndIngestsOldestFirst() {
            FakeEventsClient client = new FakeEventsClient();
            long base = 1_700_000_000_000L;
            // Keycloak devuelve del mas nuevo al mas antiguo; la marca esta en base+2m, el solape vale 2m.
            for (int i = 9; i >= 0; i--) {
                client.login.add(new KeycloakEvent(base + i * 60_000L, "LOGIN", "r", "c", "u" + i, null, "10.0.0." + i, null, Map.of("username", "user" + i), null));
            }
            InboxMessageService inbox = mock(InboxMessageService.class);
            List<String> processed = new ArrayList<>();
            when(inbox.process(any(), any())).thenAnswer(invocation -> {
                processed.add(invocation.<InboxMessageCommand>getArgument(0).aggregateId());
                return InboxProcessingResult.PROCESSED;
            });
            SourceCursorService cursors = mock(SourceCursorService.class);
            SourceCursorService.Lease lease = new SourceCursorService.Lease(SourceKind.KEYCLOAK_LOGIN, "me", Instant.ofEpochMilli(base + 4 * 60_000L), Instant.now());
            when(cursors.acquire(SourceKind.KEYCLOAK_LOGIN)).thenReturn(Optional.of(lease));
            KeycloakProperties props = new KeycloakProperties("http://kc", "mto", "reg", null,
                    new KeycloakProperties.Events(true, true, false, null, null, 3, 10, Duration.ofMinutes(2), null, null, null, null, null), null);
            KeycloakEventsPollerImpl poller = new KeycloakEventsPollerImpl(client, loginAdapter, adminAdapter, inbox, mock(ActivityIngestor.class), cursors, props);

            KeycloakEventsPoller.PollSummary summary = poller.poll(SourceKind.KEYCLOAK_LOGIN);

            // since = base+4m - 2m = base+2m: entran los eventos 2..9 (8), en paginas de 3 → 3 paginas.
            assertEquals(8, summary.fetched());
            assertEquals(8, summary.ingested());
            assertEquals(List.of("u2", "u3", "u4", "u5", "u6", "u7", "u8", "u9"), processed, "del mas antiguo al mas nuevo");
            assertEquals(3, client.loginCalls.get());
            verify(cursors).release(eq(lease), eq(Instant.ofEpochMilli(base + 9 * 60_000L)), eq(null));
        }

        @Test
        void aPoisonedEventStaysFailedAndDoesNotBlockTheWatermark() {
            FakeEventsClient client = new FakeEventsClient();
            // Sin marca, el lector mira una hora atras: los eventos tienen que ser recientes.
            long base = Instant.now().toEpochMilli() - 10_000;
            client.login.add(new KeycloakEvent(base + 2000, "LOGIN", "r", "c", "good", null, null, null, Map.of("username", "good"), null));
            client.login.add(new KeycloakEvent(base + 1000, "LOGIN", "r", "c", "bad", null, null, null, Map.of("username", "bad"), null));
            InboxMessageService inbox = mock(InboxMessageService.class);
            when(inbox.process(any(), any())).thenAnswer(invocation -> {
                if ("bad".equals(invocation.<InboxMessageCommand>getArgument(0).aggregateId())) {
                    throw new IllegalStateException("poison");
                }
                return InboxProcessingResult.PROCESSED;
            });
            SourceCursorService cursors = mock(SourceCursorService.class);
            SourceCursorService.Lease lease = new SourceCursorService.Lease(SourceKind.KEYCLOAK_LOGIN, "me", null, null);
            when(cursors.acquire(SourceKind.KEYCLOAK_LOGIN)).thenReturn(Optional.of(lease));
            KeycloakEventsPollerImpl poller = new KeycloakEventsPollerImpl(client, loginAdapter, adminAdapter, inbox, mock(ActivityIngestor.class), cursors, keycloakProperties());

            KeycloakEventsPoller.PollSummary summary = poller.poll(SourceKind.KEYCLOAK_LOGIN);

            assertEquals(1, summary.ingested());
            assertEquals(1, summary.failed());
            verify(inbox).recordFailure(any(), any(IllegalStateException.class));
            verify(cursors).release(eq(lease), eq(Instant.ofEpochMilli(base + 2000)), eq(null));
        }

        @Test
        void aSourceFailureReleasesTheLeaseWithTheErrorAndALeasedSourceIsSkipped() {
            KeycloakEventsClient failing = mock(KeycloakEventsClient.class);
            when(failing.loginEvents(anyInt(), anyInt())).thenThrow(new DirectoryUnavailableException("Keycloak is down"));
            SourceCursorService cursors = mock(SourceCursorService.class);
            SourceCursorService.Lease lease = new SourceCursorService.Lease(SourceKind.KEYCLOAK_LOGIN, "me", null, Instant.now());
            when(cursors.acquire(SourceKind.KEYCLOAK_LOGIN)).thenReturn(Optional.of(lease));
            when(cursors.acquire(SourceKind.KEYCLOAK_ADMIN)).thenReturn(Optional.empty());
            KeycloakEventsPollerImpl poller = new KeycloakEventsPollerImpl(failing, loginAdapter, adminAdapter, mock(InboxMessageService.class),
                    mock(ActivityIngestor.class), cursors, keycloakProperties());

            Map<SourceKind, KeycloakEventsPoller.PollSummary> summaries = poller.pollOnce();

            assertNotNull(summaries.get(SourceKind.KEYCLOAK_LOGIN).error());
            verify(cursors).release(eq(lease), eq(null), anyString());
            assertFalse(summaries.get(SourceKind.KEYCLOAK_ADMIN).leased());
        }

        /**
         * El primer arranque de un stack: mto-notification pregunta a Keycloak antes de que
         * apply-partials.sh cree su cuenta de servicio. Una fuente que nunca ha leido bien no se da por
         * parada al primer fallo, sino cuando esta instancia lleva el umbral entero (diez vueltas de 20 s)
         * sin conseguirlo; y entonces una vez por hora.
         */
        @Test
        void aSourceThatNeverReadIsStalledOnlyAfterTheWholeThresholdSinceThisInstanceStartedReadingIt() {
            KeycloakEventsClient failing = mock(KeycloakEventsClient.class);
            when(failing.loginEvents(anyInt(), anyInt())).thenThrow(new DirectoryUnavailableException("401 invalid_client"));
            SourceCursorService cursors = mock(SourceCursorService.class);
            when(cursors.acquire(SourceKind.KEYCLOAK_LOGIN))
                    .thenReturn(Optional.of(new SourceCursorService.Lease(SourceKind.KEYCLOAK_LOGIN, "me", null, null)));
            ActivityIngestor ingestor = mock(ActivityIngestor.class);
            MutableClock clock = new MutableClock(Instant.parse("2026-10-01T08:00:05Z"));
            KeycloakEventsPollerImpl poller = new KeycloakEventsPollerImpl(failing, loginAdapter, adminAdapter,
                    mock(InboxMessageService.class), ingestor, cursors, keycloakProperties(), clock);

            poller.poll(SourceKind.KEYCLOAK_LOGIN);
            clock.advance(Duration.ofSeconds(199));
            poller.poll(SourceKind.KEYCLOAK_LOGIN);
            verify(ingestor, never()).ingest(any());

            clock.advance(Duration.ofSeconds(2));
            poller.poll(SourceKind.KEYCLOAK_LOGIN);

            ActivityEventDraft stall = ingested(ingestor);
            assertEquals(ActivityTypes.SYSTEM_SOURCE_STALLED, stall.type());
            assertEquals("never", stall.payload().get("lastSuccessAt"));
            assertEquals("stalled:KEYCLOAK_LOGIN:" + clock.instant().getEpochSecond() / 3600, stall.sourceEventId(),
                    "una linea por fuente y hora: las vueltas siguientes de la misma hora son la misma");
        }

        /** Un reinicio tampoco: el ultimo exito es de antes de parar, y esta instancia acaba de empezar a leer. */
        @Test
        void aLastSuccessFromBeforeARestartDoesNotTurnTheFirstFailureIntoAStall() {
            KeycloakEventsClient failing = mock(KeycloakEventsClient.class);
            when(failing.adminEvents(anyInt(), anyInt())).thenThrow(new DirectoryUnavailableException("Keycloak is down"));
            Instant yesterday = Instant.parse("2026-09-30T18:00:00Z");
            SourceCursorService cursors = mock(SourceCursorService.class);
            when(cursors.acquire(SourceKind.KEYCLOAK_ADMIN))
                    .thenReturn(Optional.of(new SourceCursorService.Lease(SourceKind.KEYCLOAK_ADMIN, "me", yesterday, yesterday)));
            ActivityIngestor ingestor = mock(ActivityIngestor.class);
            MutableClock clock = new MutableClock(Instant.parse("2026-10-01T08:00:00Z"));
            KeycloakEventsPollerImpl poller = new KeycloakEventsPollerImpl(failing, loginAdapter, adminAdapter,
                    mock(InboxMessageService.class), ingestor, cursors, keycloakProperties(), clock);

            poller.poll(SourceKind.KEYCLOAK_ADMIN);
            verify(ingestor, never()).ingest(any());

            clock.advance(Duration.ofMinutes(4));
            poller.poll(SourceKind.KEYCLOAK_ADMIN);

            ActivityEventDraft stall = ingested(ingestor);
            assertEquals(ActivityTypes.SYSTEM_SOURCE_STALLED, stall.type());
            assertEquals(yesterday.toString(), stall.payload().get("lastSuccessAt"));
        }

        // --- El lector con mas eventos de los que caben en un tramo ---

        private static KeycloakProperties smallChunks(Duration overlap, Duration maxPassDuration, KeycloakProperties.Retry retry) {
            // Paginas de 3 y tramos de 2 paginas: 6 eventos por tramo.
            return new KeycloakProperties("http://kc", "mto", "reg", null,
                    new KeycloakProperties.Events(true, true, true, null, null, 3, 2, overlap, null, null, null, maxPassDuration, retry), null);
        }

        private static KeycloakEvent login(long time, String user) {
            return new KeycloakEvent(time, "LOGIN", "r", "c", user, null, null, null, Map.of("username", user),
                    "{\"time\":" + time + ",\"type\":\"LOGIN\",\"realmId\":\"r\",\"clientId\":\"c\",\"userId\":\"" + user
                            + "\",\"details\":{\"username\":\"" + user + "\"}}");
        }

        private KeycloakEventsPollerImpl poller(KeycloakEventsClient client, InboxMessageService inbox, SourceCursorService cursors,
                                                KeycloakProperties props) {
            return new KeycloakEventsPollerImpl(client, loginAdapter, adminAdapter, inbox, mock(ActivityIngestor.class), cursors, props);
        }

        /**
         * Una rafaga de accesos, una importacion de usuarios o el lector parado un rato: mas eventos desde la
         * marca de los que caben en un tramo. Antes se leian los mas nuevos, la marca saltaba a ellos y los de
         * debajo no se leian nunca. Ahora se leen por tramos desde el mas antiguo, en una sola pasada.
         */
        @Test
        void moreEventsThanFitInOneChunkAreReadFromTheOldestAndNoneIsSkipped() {
            FakeEventsClient client = new FakeEventsClient();
            long base = 1_700_000_000_000L;
            for (int i = 29; i >= 0; i--) {
                client.login.add(login(base + i * 60_000L, "u" + i));
            }
            FakeInbox inbox = new FakeInbox();
            FakeCursors cursors = new FakeCursors(Instant.ofEpochMilli(base - 1));
            KeycloakEventsPollerImpl poller = poller(client, inbox, cursors, smallChunks(Duration.ZERO, null, null));

            KeycloakEventsPoller.PollSummary summary = poller.poll(SourceKind.KEYCLOAK_LOGIN);

            assertNull(summary.error(), summary.error());
            assertEquals(30, summary.ingested());
            List<String> expected = new ArrayList<>();
            for (int i = 0; i < 30; i++) {
                expected.add("u" + i);
            }
            assertEquals(expected, inbox.processed, "todos, del mas antiguo al mas nuevo");
            assertEquals(Instant.ofEpochMilli(base + 29 * 60_000L), cursors.watermark);
            assertTrue(cursors.released);
            assertTrue(cursors.advances > 0, "la marca sube y el arrendamiento se renueva entre tramos");
        }

        /** Mientras se lee el atraso siguen entrando eventos por la cabeza, que empujan la lista: se repite, no se salta. */
        @Test
        void eventsThatKeepArrivingWhileTheBacklogIsReadDoNotMakeTheReaderSkipAny() {
            long base = 1_700_000_000_000L;
            AtomicInteger arrivals = new AtomicInteger();
            FakeEventsClient client = new FakeEventsClient() {
                @Override
                public List<KeycloakEvent> loginEvents(int first, int max) {
                    // Cada dos peticiones entra un acceso nuevo, hasta veinte.
                    if (loginCalls.get() % 2 == 1 && arrivals.get() < 20) {
                        int n = arrivals.incrementAndGet();
                        login.addFirst(login(base + 40 * 60_000L + n * 1000L, "late" + n));
                    }
                    return super.loginEvents(first, max);
                }
            };
            for (int i = 39; i >= 0; i--) {
                client.login.add(login(base + i * 60_000L, "u" + i));
            }
            FakeInbox inbox = new FakeInbox();
            FakeCursors cursors = new FakeCursors(Instant.ofEpochMilli(base - 1));
            KeycloakEventsPollerImpl poller = poller(client, inbox, cursors, smallChunks(Duration.ofMinutes(2), null, null));

            assertNull(poller.poll(SourceKind.KEYCLOAK_LOGIN).error());
            // Lo que entro durante la ultima bajada lo lee la pasada siguiente.
            assertNull(poller.poll(SourceKind.KEYCLOAK_LOGIN).error());

            assertEquals(60, inbox.processed.size(), "cuarenta de atraso y veinte que fueron entrando: " + inbox.processed);
            assertEquals(60, Set.copyOf(inbox.processed).size(), "y ninguno dos veces");
            for (int i = 0; i < 39; i++) {
                assertTrue(inbox.processed.indexOf("u" + i) < inbox.processed.indexOf("u" + (i + 1)), "en su orden: " + inbox.processed);
            }
        }

        /** Sin tiempo para todo el atraso, la pasada para a mitad, la marca queda en lo procesado y la siguiente sigue desde ahi. */
        @Test
        void aPassThatRunsOutOfTimeStopsAtWhatItProcessedAndTheNextOneGoesOnFromThere() {
            FakeEventsClient client = new FakeEventsClient();
            long base = 1_700_000_000_000L;
            for (int i = 19; i >= 0; i--) {
                client.login.add(login(base + i * 60_000L, "u" + i));
            }
            MutableClock clock = new MutableClock(Instant.ofEpochMilli(base + 3_600_000L));
            FakeInbox inbox = new FakeInbox();
            inbox.onProcess = () -> clock.advance(Duration.ofSeconds(10));
            FakeCursors cursors = new FakeCursors(Instant.ofEpochMilli(base - 1));
            KeycloakEventsPollerImpl poller = new KeycloakEventsPollerImpl(client, loginAdapter, adminAdapter, inbox,
                    mock(ActivityIngestor.class), cursors, smallChunks(Duration.ZERO, Duration.ofSeconds(35), null), clock);

            KeycloakEventsPoller.PollSummary first = poller.poll(SourceKind.KEYCLOAK_LOGIN);

            assertNull(first.error());
            assertEquals(List.of("u0", "u1", "u2", "u3"), inbox.processed, "diez segundos por evento y treinta y cinco de pasada");
            assertEquals(Instant.ofEpochMilli(base + 3 * 60_000L), cursors.watermark, "la marca, en el ultimo procesado y no mas alla");

            for (int pass = 0; pass < 10; pass++) {
                poller.poll(SourceKind.KEYCLOAK_LOGIN);
            }
            assertEquals(20, inbox.processed.size(), inbox.processed.toString());
            assertEquals(20, Set.copyOf(inbox.processed).size());
            assertEquals(Instant.ofEpochMilli(base + 19 * 60_000L), cursors.watermark);
        }

        /** Otra instancia tomo la fuente porque el arrendamiento caduco a mitad: esta para y no suelta lo que ya no es suyo. */
        @Test
        void aLeaseLostInTheMiddleOfABacklogStopsThePassWithoutReleasingIt() {
            FakeEventsClient client = new FakeEventsClient();
            long base = 1_700_000_000_000L;
            for (int i = 29; i >= 0; i--) {
                client.login.add(login(base + i * 60_000L, "u" + i));
            }
            FakeInbox inbox = new FakeInbox();
            FakeCursors cursors = new FakeCursors(Instant.ofEpochMilli(base - 1));
            cursors.leaseLost = true;
            KeycloakEventsPollerImpl poller = poller(client, inbox, cursors, smallChunks(Duration.ZERO, null, null));

            KeycloakEventsPoller.PollSummary summary = poller.poll(SourceKind.KEYCLOAK_LOGIN);

            assertEquals("lease lost", summary.error());
            assertEquals(List.of("u0", "u1", "u2", "u3", "u4", "u5"), inbox.processed, "solo el primer tramo");
            assertFalse(cursors.released);
        }

        /**
         * Keycloak ordena solo por el instante: los eventos de un mismo milisegundo pueden salir en otro
         * orden en la consulta de la pagina siguiente, y uno no saldria en ninguna de las dos.
         */
        @Test
        void eventsOfOneMillisecondSplitByAPageBoundaryAreAllReadEvenIfKeycloakReordersThem() {
            long base = 1_700_000_000_000L;
            FakeEventsClient client = new FakeEventsClient() {
                @Override
                public List<KeycloakEvent> loginEvents(int first, int max) {
                    // El empate cambia de orden segun la pagina que se pida, como una ordenacion no estable.
                    List<KeycloakEvent> ordered = new ArrayList<>(login);
                    Comparator<KeycloakEvent> ties = Comparator.comparing(KeycloakEvent::userId);
                    ordered.sort(Comparator.comparing(KeycloakEvent::time).reversed()
                            .thenComparing(first % 2 == 0 ? ties : ties.reversed()));
                    loginCalls.incrementAndGet();
                    return ordered.subList(Math.min(first, ordered.size()), Math.min(first + max, ordered.size()));
                }
            };
            client.login.add(login(base + 5000, "n1"));
            client.login.add(login(base + 4000, "n2"));
            for (String tied : List.of("a", "b", "c", "d")) {
                client.login.add(login(base + 3000, tied));
            }
            client.login.add(login(base + 2000, "o1"));
            client.login.add(login(base + 1000, "o2"));
            FakeInbox inbox = new FakeInbox();
            FakeCursors cursors = new FakeCursors(Instant.ofEpochMilli(base));
            KeycloakProperties props = new KeycloakProperties("http://kc", "mto", "reg", null,
                    new KeycloakProperties.Events(true, true, true, null, null, 3, 10, Duration.ZERO, null, null, null, null, null), null);

            poller(client, inbox, cursors, props).poll(SourceKind.KEYCLOAK_LOGIN);

            assertEquals(Set.of("n1", "n2", "a", "b", "c", "d", "o1", "o2"), Set.copyOf(inbox.processed));
            assertEquals(8, inbox.processed.size());
        }

        // --- Un evento que falla ---

        /**
         * Un evento con una forma que el adaptador no espera lanzaba fuera del try: la pasada entera fallaba,
         * la marca no avanzaba y la siguiente tropezaba en el mismo sitio, para siempre.
         */
        @Test
        void anEventTheAdapterCannotReadStaysFailedWithItsReasonAndDoesNotStopTheOthers() {
            FakeEventsClient client = new FakeEventsClient();
            long base = Instant.now().toEpochMilli() - 10_000;
            client.login.add(login(base + 3000, "newer"));
            client.login.add(login(base + 2000, "bad"));
            client.login.add(login(base + 1000, "older"));
            KeycloakLoginEventAdapter throwing = new KeycloakLoginEventAdapter() {
                @Override
                public Optional<ActivityEventDraft> toDraft(KeycloakEvent event) {
                    if ("bad".equals(event.userId())) {
                        throw new IllegalArgumentException("unexpected shape");
                    }
                    return super.toDraft(event);
                }
            };
            FakeInbox inbox = new FakeInbox();
            FakeCursors cursors = new FakeCursors(null);
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            KeycloakEventsPollerImpl poller = new KeycloakEventsPollerImpl(client, throwing, adminAdapter, inbox, mock(ActivityIngestor.class),
                    cursors, keycloakProperties(), JSON, meters, Clock.systemUTC());

            KeycloakEventsPoller.PollSummary summary = poller.poll(SourceKind.KEYCLOAK_LOGIN);

            assertNull(summary.error(), summary.error());
            assertEquals(List.of("older", "newer"), inbox.processed);
            assertEquals(1, summary.failed());
            assertEquals(1, inbox.failures.size());
            assertTrue(inbox.failures.values().iterator().next().getMessage().contains("unexpected shape"));
            assertEquals(Instant.ofEpochMilli(base + 3000), cursors.watermark, "el fallido esta en el inbox: la marca pasa");
            assertEquals(1.0, meters.counter(KeycloakEventsPollerImpl.EVENTS_METER, "source", "keycloak-login", "result", "failed").count());

            // La pasada siguiente lo relee por el solape, pero no lo vuelve a intentar: eso es del reintento, con su espera.
            KeycloakEventsPoller.PollSummary second = poller.poll(SourceKind.KEYCLOAK_LOGIN);
            assertEquals(0, second.failed());
            assertEquals(1, inbox.attempts.values().iterator().next());
        }

        /** Keycloak deja de responder a mitad (el adaptador de administracion pregunta por el cliente): no es culpa del evento. */
        @Test
        void keycloakGoingDownInTheMiddleOfAPassStopsItWithTheWatermarkBeforeThatEvent() {
            long base = Instant.now().toEpochMilli() - 10_000;
            KeycloakEventsClient client = mock(KeycloakEventsClient.class);
            when(client.adminEvents(anyInt(), anyInt())).thenReturn(List.of(
                    adminEvent(base + 3000, "3c3c3c3c-1111-4222-8333-444444444444"),
                    adminEvent(base + 2000, "2b2b2b2b-1111-4222-8333-444444444444"),
                    adminEvent(base + 1000, "1a1a1a1a-1111-4222-8333-444444444444")));
            when(directory.findClientById("1a1a1a1a-1111-4222-8333-444444444444")).thenReturn(Optional.empty());
            when(directory.findClientById("2b2b2b2b-1111-4222-8333-444444444444")).thenThrow(new DirectoryUnavailableException("Keycloak is down"));
            FakeInbox inbox = new FakeInbox();
            FakeCursors cursors = new FakeCursors(null);

            KeycloakEventsPoller.PollSummary summary = poller(client, inbox, cursors, keycloakProperties()).poll(SourceKind.KEYCLOAK_ADMIN);

            assertNotNull(summary.error());
            assertEquals(1, summary.ingested());
            assertTrue(inbox.failures.isEmpty(), "Keycloak caido no deja ningun evento FAILED");
            assertEquals(Instant.ofEpochMilli(base + 1000), cursors.watermark, "la marca no pasa del que no se pudo leer");
            assertEquals("DirectoryUnavailableException: Keycloak is down", cursors.error);
        }

        /** La base no responde: ni se ingiere ni se puede apuntar el fallo. La marca se queda y la pasada siguiente lo reintenta. */
        @Test
        void aFailureThatCannotEvenBeRecordedHoldsTheWatermarkSoTheEventIsReadAgain() {
            FakeEventsClient client = new FakeEventsClient();
            long base = Instant.now().toEpochMilli() - 10_000;
            client.login.add(login(base + 3000, "newer"));
            client.login.add(login(base + 2000, "unlucky"));
            client.login.add(login(base + 1000, "older"));
            FakeInbox inbox = new FakeInbox();
            inbox.databaseDownFor = "unlucky";
            FakeCursors cursors = new FakeCursors(null);
            KeycloakEventsPollerImpl poller = poller(client, inbox, cursors, keycloakProperties());

            KeycloakEventsPoller.PollSummary summary = poller.poll(SourceKind.KEYCLOAK_LOGIN);

            assertNotNull(summary.error());
            assertEquals(List.of("older"), inbox.processed);
            assertEquals(Instant.ofEpochMilli(base + 1000), cursors.watermark);

            inbox.databaseDownFor = null;
            assertNull(poller.poll(SourceKind.KEYCLOAK_LOGIN).error());
            assertEquals(List.of("older", "unlucky", "newer"), inbox.processed);
        }

        /** Lo que fallo se reintenta desde el JSON del inbox, sin volver a pedirlo a Keycloak, y agotados los intentos queda fallido. */
        @Test
        void aFailedEventIsRetriedFromTheInboxAndGivenUpAfterItsAttempts() {
            long base = 1_700_000_000_000L;
            KeycloakEvent flaky = login(base, "flaky");
            KeycloakEvent hopeless = login(base + 1, "hopeless");
            FakeInbox inbox = new FakeInbox();
            inbox.due.add(new FailedInboxMessage(KeycloakLoginEventAdapter.fingerprint(flaky), "LOGIN", "user", "flaky", "h", flaky.raw(), 1));
            inbox.due.add(new FailedInboxMessage(KeycloakLoginEventAdapter.fingerprint(hopeless), "LOGIN", "user", "hopeless", "h", hopeless.raw(), 2));
            inbox.poison = "hopeless";
            ActivityIngestor ingestor = mock(ActivityIngestor.class);
            SimpleMeterRegistry meters = new SimpleMeterRegistry();
            KeycloakEventsPollerImpl poller = new KeycloakEventsPollerImpl(new FakeEventsClient(), loginAdapter, adminAdapter, inbox, ingestor,
                    new FakeCursors(Instant.ofEpochMilli(base + 60_000L)),
                    smallChunks(Duration.ZERO, null, new KeycloakProperties.Retry(3, null, null, 0)), JSON, meters, Clock.systemUTC());

            KeycloakEventsPoller.PollSummary summary = poller.poll(SourceKind.KEYCLOAK_LOGIN);

            assertNull(summary.error());
            assertEquals(1, summary.recovered());
            assertEquals(1, summary.failed());
            ActivityEventDraft recovered = ingested(ingestor);
            assertEquals(ActivityTypes.ACCESS_LOGIN, recovered.type());
            assertEquals("flaky", recovered.actor().username());
            assertEquals(KeycloakLoginEventAdapter.fingerprint(flaky), recovered.sourceEventId(), "la misma linea que habria dejado la primera vez");
            assertEquals(List.of(3, Duration.ofMinutes(1), Duration.ofMinutes(30), 50), inbox.asked, "tope, espera y lote de la configuracion");
            assertEquals(1.0, meters.counter(KeycloakEventsPollerImpl.EVENTS_METER, "source", "keycloak-login", "result", "recovered").count());
            assertEquals(1.0, meters.counter(KeycloakEventsPollerImpl.EVENTS_METER, "source", "keycloak-login", "result", "terminal").count(),
                    "el tercer fallo de tres es el ultimo: lo ve quien explota el servicio");
        }

        private static KeycloakAdminEvent adminEvent(long time, String clientUuid) {
            return new KeycloakAdminEvent(time, "realm", new KeycloakAdminEvent.AuthDetails("realm", clientUuid, "someone", null),
                    "UPDATE", "USER", "users/" + USER_ID, null, null, "{\"time\":" + time + "}");
        }

        /** El inbox en memoria: aplica una vez, recuerda lo fallido y sus intentos. */
        private static final class FakeInbox implements InboxMessageService {
            private final List<String> processed = new ArrayList<>();
            private final Set<String> applied = new java.util.HashSet<>();
            private final Map<String, Throwable> failures = new java.util.LinkedHashMap<>();
            private final Map<String, Integer> attempts = new java.util.HashMap<>();
            private final List<FailedInboxMessage> due = new ArrayList<>();
            private List<Object> asked;
            private String poison;
            private String databaseDownFor;
            private Runnable onProcess = () -> { };

            @Override
            public InboxProcessingResult process(InboxMessageCommand command, Runnable processing) {
                if (command.aggregateId().equals(databaseDownFor)) {
                    throw new IllegalStateException("could not open a connection");
                }
                if (command.aggregateId().equals(poison)) {
                    throw new IllegalStateException("poison");
                }
                if (!applied.add(command.messageId())) {
                    return InboxProcessingResult.DUPLICATE_SKIPPED;
                }
                processing.run();
                onProcess.run();
                processed.add(command.aggregateId());
                failures.remove(command.messageId());
                return InboxProcessingResult.PROCESSED;
            }

            @Override
            public void recordFailure(InboxMessageCommand command, Throwable failure) {
                if (command.aggregateId().equals(databaseDownFor)) {
                    throw new IllegalStateException("could not open a connection");
                }
                failures.put(command.messageId(), failure);
                attempts.merge(command.messageId(), 1, Integer::sum);
            }

            @Override
            public Set<String> failedAmong(String sourceService, java.util.Collection<String> messageIds) {
                Set<String> failed = new java.util.HashSet<>(failures.keySet());
                failed.retainAll(messageIds);
                return failed;
            }

            @Override
            public List<FailedInboxMessage> failedDueForRetry(String sourceService, int maxAttempts, Duration backoff, Duration maxBackoff, int batchSize) {
                asked = List.of(maxAttempts, backoff, maxBackoff, batchSize);
                return List.copyOf(due);
            }
        }

        /** La marca y el arrendamiento en memoria, con las reglas de la base: la marca nunca hacia atras. */
        private static final class FakeCursors implements SourceCursorService {
            private Instant watermark;
            private boolean released;
            private boolean leaseLost;
            private int advances;
            private String error;

            FakeCursors(Instant watermark) {
                this.watermark = watermark;
            }

            @Override
            public Optional<Lease> acquire(SourceKind kind) {
                released = false;
                return Optional.of(new Lease(kind, "me", watermark, null));
            }

            @Override
            public boolean advance(Lease lease, Instant lastEventTime) {
                if (leaseLost) {
                    return false;
                }
                advances++;
                move(lastEventTime);
                return true;
            }

            @Override
            public void release(Lease lease, Instant lastEventTime, String error) {
                move(lastEventTime);
                this.error = error;
                released = true;
            }

            @Override
            public List<com.alejandro.mtonotification.infrastructure.persistence.entity.SourceCursor> all() {
                return List.of();
            }

            private void move(Instant to) {
                if (to != null && (watermark == null || to.isAfter(watermark))) {
                    watermark = to;
                }
            }
        }

        /** Un reloj que solo avanza cuando el test lo dice. */
        private static final class MutableClock extends Clock {
            private Instant now;

            MutableClock(Instant now) {
                this.now = now;
            }

            void advance(Duration step) {
                now = now.plus(step);
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now;
            }
        }

        private class FakeEventsClient implements KeycloakEventsClient {
            final List<KeycloakEvent> login = new ArrayList<>();
            final AtomicInteger loginCalls = new AtomicInteger();

            @Override
            public List<KeycloakEvent> loginEvents(int first, int max) {
                loginCalls.incrementAndGet();
                return login.subList(Math.min(first, login.size()), Math.min(first + max, login.size()));
            }

            @Override
            public List<KeycloakAdminEvent> adminEvents(int first, int max) {
                return List.of();
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Entregas y audiencias
    // ---------------------------------------------------------------------------------------

    @Nested
    class Deliveries {

        private final DeliveryRelayService relay = mock(DeliveryRelayService.class);
        private final AudienceResolver resolver = mock(AudienceResolver.class);
        private final DeliveryChannel email = mock(DeliveryChannel.class);
        private final Notification notification = Notification.builder().ruleKey("r").category(ActivityCategory.ACCESS)
                .severity(ActivitySeverity.CRITICAL).title("t").build();

        /** Salvo que el caso diga otra cosa, cada reclamo sigue siendo de este despachador y cada marca se escribe. */
        private DeliveryDispatcherImpl dispatcher() {
            when(email.channel()).thenReturn("email");
            when(relay.renewClaim(any())).thenReturn(true);
            when(relay.markSent(any())).thenReturn(true);
            when(relay.reschedule(any(), any(), anyString())).thenReturn(true);
            when(relay.markDead(any(), anyString())).thenReturn(true);
            when(relay.markSkipped(any(), anyString())).thenReturn(true);
            return new DeliveryDispatcherImpl(relay, resolver, List.of(email), new DeliveryRetryPolicy(properties()), properties());
        }

        private Delivery delivery(DeliveryScope scope, int attempts) {
            Delivery delivery = Delivery.builder().notificationId(UUID.randomUUID()).channel("email").scope(scope)
                    .audienceKind("PROFILE").audienceKey(scope == DeliveryScope.AUDIENCE ? "PROFILE:mto-ops" : null)
                    .recipient(scope == DeliveryScope.RECIPIENT ? "ops@mto.local" : null).recipientUsername("ops")
                    .status(DeliveryStatus.IN_PROGRESS).attempts(attempts).maxAttempts(3).nextAttemptAt(Instant.now()).build();
            ReflectionTestUtils.setField(delivery, "id", UUID.randomUUID());
            return delivery;
        }

        @Test
        void anAudienceIsExpandedAndItsRecipientsSentInTheSameBatch() throws Exception {
            Delivery audience = delivery(DeliveryScope.AUDIENCE, 1);
            Delivery recipient = delivery(DeliveryScope.RECIPIENT, 1);
            when(relay.claimDue(anyInt())).thenReturn(List.of(audience), List.of(recipient), List.of());
            when(relay.loadNotification(any())).thenReturn(Optional.of(notification));
            when(resolver.resolve(Audience.profile("mto-ops"))).thenReturn(List.of(new Recipient("ops", "ops@mto.local")));
            when(relay.isOverHourlyLimit(any(), any(), anyInt())).thenReturn(false);

            DeliveryDispatcher.DispatchSummary summary = dispatcher().dispatchDue();

            assertEquals(2, summary.claimed());
            assertEquals(1, summary.expanded());
            assertEquals(1, summary.sent());
            verify(relay).expand(eq(audience), eq(List.of(new Recipient("ops", "ops@mto.local"))));
            verify(email).send(eq(notification), eq(new Recipient("ops", "ops@mto.local")));
            verify(relay).markSent(recipient);
        }

        @Test
        void aChannelFailureIsRescheduledUntilTheAttemptsRunOut() throws Exception {
            Delivery first = delivery(DeliveryScope.RECIPIENT, 1);
            Delivery last = delivery(DeliveryScope.RECIPIENT, 3);
            when(relay.claimDue(anyInt())).thenReturn(List.of(first, last), List.of());
            when(relay.loadNotification(any())).thenReturn(Optional.of(notification));
            org.mockito.Mockito.doThrow(new IllegalStateException("smtp down")).when(email).send(any(), any());

            DeliveryDispatcher.DispatchSummary summary = dispatcher().dispatchDue();

            assertEquals(1, summary.rescheduled());
            assertEquals(1, summary.dead());
            verify(relay).reschedule(eq(first), any(), anyString());
            verify(relay).markDead(eq(last), anyString());
        }

        @Test
        void aDirectoryOutageOnlyDelaysTheEmailAndAMissingChannelSkipsIt() {
            Delivery audience = delivery(DeliveryScope.AUDIENCE, 1);
            when(relay.claimDue(anyInt())).thenReturn(List.of(audience), List.of());
            when(relay.loadNotification(any())).thenReturn(Optional.of(notification));
            when(resolver.resolve(any())).thenThrow(new DirectoryUnavailableException("keycloak down"));

            assertEquals(1, dispatcher().dispatchDue().rescheduled());

            Delivery push = delivery(DeliveryScope.RECIPIENT, 1);
            push.setChannel("push");
            when(relay.claimDue(anyInt())).thenReturn(List.of(push), List.of());
            assertEquals(1, dispatcher().dispatchDue().skipped());
            verify(relay).markSkipped(eq(push), anyString());
        }

        @Test
        void theHourlyLimitSkipsTheEmailInsteadOfSendingIt() {
            Delivery recipient = delivery(DeliveryScope.RECIPIENT, 1);
            when(relay.claimDue(anyInt())).thenReturn(List.of(recipient), List.of());
            when(relay.loadNotification(any())).thenReturn(Optional.of(notification));
            when(relay.isOverHourlyLimit("email", "ops@mto.local", 20)).thenReturn(true);

            assertEquals(1, dispatcher().dispatchDue().skipped());
        }

        /**
         * Un lote se reclama entero y se trabaja de una en una: mientras la primera esperaba a su
         * canal, el reclamo de la segunda vencio y el otro despachador (el inmediato de esta instancia,
         * o el de otra) la reclamo. El reclamo se renueva, condicionado a su testigo, justo antes de
         * cada envio, y la que ya no es de este despachador no se envia ni se marca: sin eso salian
         * dos correos.
         */
        @Test
        void aDeliveryWhoseClaimIsNoLongerOfThisDispatcherIsNeitherSentNorMarked() throws Exception {
            Delivery mine = delivery(DeliveryScope.RECIPIENT, 1);
            Delivery taken = delivery(DeliveryScope.RECIPIENT, 1);
            taken.setRecipient("otra@mto.local");
            DeliveryDispatcherImpl dispatcher = dispatcher();
            when(relay.claimDue(anyInt())).thenReturn(List.of(mine, taken), List.of());
            when(relay.loadNotification(any())).thenReturn(Optional.of(notification));
            when(relay.renewClaim(taken)).thenReturn(false);

            DeliveryDispatcher.DispatchSummary summary = dispatcher.dispatchDue();

            assertEquals(2, summary.claimed());
            assertEquals(1, summary.sent());
            assertEquals(1, summary.lost());
            org.mockito.InOrder order = org.mockito.Mockito.inOrder(relay, email);
            order.verify(relay).renewClaim(mine);
            order.verify(email).send(eq(notification), eq(new Recipient("ops", "ops@mto.local")));
            order.verify(relay).markSent(mine);
            verify(email, never()).send(any(), eq(new Recipient("ops", "otra@mto.local")));
            verify(relay, never()).loadNotification(taken);
            verify(relay, never()).markSent(taken);
            verify(relay, never()).reschedule(eq(taken), any(), anyString());
            verify(relay, never()).markSkipped(eq(taken), anyString());
        }

        /** Lo mismo con una audiencia: la que ya no es suya no se resuelve contra Keycloak ni se expande. */
        @Test
        void anAudienceWhoseClaimWasLostIsNotExpandedAndOneThatCannotBeRenewedIsLeftAlone() throws Exception {
            Delivery audience = delivery(DeliveryScope.AUDIENCE, 1);
            Delivery unknown = delivery(DeliveryScope.RECIPIENT, 1);
            DeliveryDispatcherImpl dispatcher = dispatcher();
            when(relay.claimDue(anyInt())).thenReturn(List.of(audience, unknown), List.of());
            when(relay.loadNotification(any())).thenReturn(Optional.of(notification));
            when(relay.renewClaim(audience)).thenReturn(false);
            // Sin saber si el reclamo sigue siendo suyo (la base no contesta) tampoco se envia.
            when(relay.renewClaim(unknown)).thenThrow(new IllegalStateException("database is down"));

            DeliveryDispatcher.DispatchSummary summary = dispatcher.dispatchDue();

            assertEquals(2, summary.lost());
            assertEquals(0, summary.expanded() + summary.sent() + summary.rescheduled() + summary.dead() + summary.skipped());
            verify(resolver, never()).resolve(any());
            verify(relay, never()).expand(any(), any());
            verify(email, never()).send(any(), any());
        }

        /**
         * El resultado tambien se apunta condicionado al reclamo: un fallo cuya fila ya no es de este
         * despachador no la devuelve a PENDING (la pondria en manos de un tercero mientras su dueno
         * la envia) y cuenta como perdida; y una enviada que no se pudo marcar no se reprograma.
         */
        @Test
        void anOutcomeThatCouldNotBeRecordedBecauseTheClaimWasLostIsCountedAsLostAndASentOneIsNeverRescheduled() throws Exception {
            Delivery failed = delivery(DeliveryScope.RECIPIENT, 1);
            Delivery sent = delivery(DeliveryScope.RECIPIENT, 1);
            sent.setRecipient("otra@mto.local");
            DeliveryDispatcherImpl dispatcher = dispatcher();
            when(relay.claimDue(anyInt())).thenReturn(List.of(failed, sent), List.of());
            when(relay.loadNotification(any())).thenReturn(Optional.of(notification));
            org.mockito.Mockito.doThrow(new IllegalStateException("smtp down")).when(email)
                    .send(any(), eq(new Recipient("ops", "ops@mto.local")));
            when(relay.reschedule(eq(failed), any(), anyString())).thenReturn(false);
            when(relay.markSent(sent)).thenThrow(new IllegalStateException("database is down"));

            DeliveryDispatcher.DispatchSummary summary = dispatcher.dispatchDue();

            assertEquals(1, summary.lost());
            assertEquals(0, summary.rescheduled());
            assertEquals(1, summary.sent(), "se envio: lo que fallo es la marca");
            verify(relay, never()).reschedule(eq(sent), any(), anyString());
            verify(relay, never()).markDead(eq(sent), anyString());
        }

        @Test
        void theRetryPolicyGrowsAndCaps() {
            DeliveryRetryPolicy policy = new DeliveryRetryPolicy(properties());
            Instant now = Instant.now();
            Duration first = Duration.between(now, policy.nextAttemptAt(1, now));
            Duration fifth = Duration.between(now, policy.nextAttemptAt(5, now));
            Duration huge = Duration.between(now, policy.nextAttemptAt(40, now));
            assertTrue(first.compareTo(Duration.ofSeconds(30)) >= 0 && first.compareTo(Duration.ofSeconds(38)) <= 0, first.toString());
            assertTrue(fifth.compareTo(first) > 0);
            assertTrue(huge.compareTo(Duration.ofHours(1).plus(Duration.ofMinutes(15))) <= 0);
        }

        @Test
        void aClientRoleAudienceIncludesTheMembersOfTheProfilesThatGrantIt() {
            KeycloakDirectoryClient directory = mock(KeycloakDirectoryClient.class);
            when(directory.findClient("mto-stock-api")).thenReturn(Optional.of(new KeycloakClient("c-uuid", "mto-stock-api")));
            when(directory.clientRoleMembers(eq("c-uuid"), eq("stock-read"), anyInt(), anyInt()))
                    .thenReturn(List.of(new KeycloakUser("1", "direct", "direct@mto.local", true, null, null)));
            when(directory.realmRoles(anyInt(), anyInt())).thenReturn(List.of(
                    new KeycloakRole("r1", "mto-warehouse-admin", true, false, null),
                    new KeycloakRole("r2", "offline_access", false, false, null),
                    new KeycloakRole("r3", "mto-viewer", true, false, null)));
            when(directory.clientCompositesOfRealmRole("mto-warehouse-admin", "c-uuid"))
                    .thenReturn(List.of(new KeycloakRole("x", "stock-read", false, true, "c-uuid")));
            when(directory.clientCompositesOfRealmRole("mto-viewer", "c-uuid")).thenReturn(List.of());
            when(directory.realmRoleMembers(eq("mto-warehouse-admin"), anyInt(), anyInt())).thenReturn(List.of(
                    new KeycloakUser("2", "almacen.responsable", "almacen@mto.local", true, null, null),
                    new KeycloakUser("3", "disabled", "d@mto.local", false, null, null),
                    new KeycloakUser("1", "direct", "direct@mto.local", true, null, null)));
            KeycloakDirectoryAudienceResolver audienceResolver = new KeycloakDirectoryAudienceResolver(directory, keycloakProperties());

            List<Recipient> recipients = audienceResolver.resolve(Audience.clientRole("mto-stock-api", "stock-read"));

            assertEquals(List.of(new Recipient("direct", "direct@mto.local"), new Recipient("almacen.responsable", "almacen@mto.local")), recipients);
            audienceResolver.resolve(Audience.clientRole("mto-stock-api", "stock-read"));
            verify(directory, times(1)).findClient("mto-stock-api");
        }

        @Test
        void aUserIdAudienceIsResolvedByTheDirectoryAndADisabledAccountGetsNothing() {
            KeycloakDirectoryClient directory = mock(KeycloakDirectoryClient.class);
            when(directory.findUserById("u-9")).thenReturn(Optional.of(new KeycloakUser("u-9", "carol", "carol@mto.local", true, null, null)));
            when(directory.findUserById("u-off")).thenReturn(Optional.of(new KeycloakUser("u-off", "off", "off@mto.local", false, null, null)));
            KeycloakDirectoryAudienceResolver audienceResolver = new KeycloakDirectoryAudienceResolver(directory, keycloakProperties());

            assertEquals(List.of(new Recipient("carol", "carol@mto.local")), audienceResolver.resolve(Audience.userId("u-9")));
            assertTrue(audienceResolver.resolve(Audience.userId("u-off")).isEmpty());
        }

        @Test
        void aUserWithoutEmailIsARecipientWithoutAddressAndAnOutageIsNotCached() {
            KeycloakDirectoryClient directory = mock(KeycloakDirectoryClient.class);
            when(directory.findUserByUsername("alice")).thenReturn(Optional.of(new KeycloakUser("1", "alice", null, true, null, null)));
            when(directory.realmRoleMembers(eq("mto-ops"), anyInt(), anyInt())).thenThrow(new DirectoryUnavailableException("down"))
                    .thenReturn(List.of(new KeycloakUser("2", "ops", "ops@mto.local", true, null, null)));
            KeycloakDirectoryAudienceResolver audienceResolver = new KeycloakDirectoryAudienceResolver(directory, keycloakProperties());

            assertEquals(List.of(new Recipient("alice", null)), audienceResolver.resolve(Audience.user("alice")));
            assertThrows(DirectoryUnavailableException.class, () -> audienceResolver.resolve(Audience.profile("mto-ops")));
            assertEquals(1, audienceResolver.resolve(Audience.profile("mto-ops")).size());
        }
    }

    // ---------------------------------------------------------------------------------------
    // Trabajos de mto-configuration
    // ---------------------------------------------------------------------------------------

    @Nested
    class ConfigurationJobs {

        private final ActivityIngestor ingestor = mock(ActivityIngestor.class);
        private final ConfigurationSourceAdapter adapter = new ConfigurationSourceAdapter(ingestor);
        private final SourceEventContext context = new SourceEventContext("configuration", null, "mto.configuration.job.finished");

        @Test
        void theJobFinishedExampleOfConfigurationBecomesOneLineForWhoLaunchedIt() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-configuration/job-finished.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.CONFIGURATION_JOB_FINISHED, draft.type());
            assertEquals(ActivitySeverity.WARNING, draft.severity(), "COMPLETED_WITH_ERRORS es un aviso, no una noticia");
            assertEquals("mto-configuration", draft.sourceService());
            assertEquals("b2c9e4d1-5a6f-4e7b-8c9d-0a1b2c3d4e5f", draft.sourceEventId());
            assertEquals(Instant.parse("2026-09-29T07:00:09Z"), draft.occurredAt(), "cuando termino, no cuando se escribio el sobre");
            assertEquals(Actor.person("config.responsable", "6f1b1c8e-0000-4000-8000-000000000002"), draft.actor());
            assertEquals(Subject.of("job", "00000000-0000-4000-8000-0000000000aa", "LOV_IMPORT"), draft.subject());
            assertEquals("00000000-0000-4000-8000-0000000000aa", draft.correlationId());
            assertEquals("COMPLETED_WITH_ERRORS", draft.payload().get("status"));
            assertEquals(118, draft.payload().get("successfulItems"));
            assertEquals(2, draft.payload().get("failedItems"));
            assertEquals("config.responsable", draft.payload().get("createdBy"));
            assertFalse(draft.payload().containsKey("trackId"), "lo nulo no se guarda");
        }

        @Test
        void aCompletedJobIsInfoAndWithoutActorInTheEnvelopeTheLauncherIsTheActor() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());
            SourceEnvelope envelope = new SourceEnvelope(UUID.randomUUID(), "job-j-1", "mto-configuration", Instant.parse("2026-09-28T10:00:00Z"),
                    "CONFIGURATION_JOB_FINISHED", Map.of("entityName", "job", "entityId", "j-1", "eventName", "finished",
                            "values", Map.of("jobId", "j-1", "type", "PROFILE_IMPORT", "status", "COMPLETED", "createdBy", "config.editor",
                                    "finishedAt", "not-a-date", "totalItems", 3)), "hash", null, null);

            adapter.handle(envelope, context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivitySeverity.INFO, draft.severity());
            assertEquals(Actor.person("config.editor", null), draft.actor());
            assertEquals(Instant.parse("2026-09-28T10:00:00Z"), draft.occurredAt(), "una fecha ilegible cae en la del sobre");
            assertEquals("j-1", draft.correlationId(), "sin correlacion en el sobre, el trabajo es la correlacion");
        }

        @Test
        void anEventOfConfigurationWithoutAdapterIsRecordedWithItsTypeAndWithoutValuesAndAnIncompleteOneIsPermanent() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());
            SourceEnvelope unknown = new SourceEnvelope(UUID.randomUUID(), "x", "mto-configuration", Instant.now(), "CONFIGURATION_TRACK_RENUMBERED",
                    Map.of("entityName", "track", "entityId", "7", "eventName", "Renumbered", "values", Map.of("secretPlan", "x", "code", "V7")),
                    "hash", new SourceActor("u1", "config.editor", "PERSON"), "req-1");

            adapter.handle(unknown, context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals("configuration.track.renumbered", draft.type());
            assertEquals(Map.of("entityName", "track", "entityId", "7", "eventName", "renumbered"), draft.payload(), "sin valores: nadie los ha revisado");
            assertEquals(Subject.of("track", "7"), draft.subject());

            SourceEnvelope nameless = new SourceEnvelope(UUID.randomUUID(), "x", "mto-configuration", Instant.now(), "X",
                    Map.of("entityName", "job", "values", Map.of()), null, null, null);
            assertThrows(UnprocessableSourceEventException.class, () -> adapter.handle(nameless, context));
        }
    }

    // ---------------------------------------------------------------------------------------
    // mto-users: sus acciones y el correlador con los eventos de Keycloak
    // ---------------------------------------------------------------------------------------

    @Nested
    class Users {

        private final ActivityIngestor ingestor = mock(ActivityIngestor.class);
        private final UsersSourceAdapter adapter = new UsersSourceAdapter(ingestor);
        private final SourceEventContext context = new SourceEventContext("users", null, "mto.users.user.created");

        @Test
        void theUserCreatedExampleOfUsersBecomesALineAboutTheTargetUserWithThePersonWhoDidIt() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-users/user-created.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.USERS_USER_CREATED, draft.type());
            assertEquals(ActivitySeverity.INFO, draft.severity());
            assertEquals("mto-users", draft.sourceService());
            assertEquals("7c2e6a10-1b2c-4d3e-8f90-0a1b2c3d4e5f", draft.sourceEventId());
            assertEquals(Instant.parse("2026-09-29T09:00:00Z"), draft.occurredAt());
            assertEquals(Actor.person("usuarios.responsable", "6f1b1c8e-0000-4000-8000-000000000002"), draft.actor());
            assertEquals(Subject.of("user", "2f1c9d1e-0000-4000-8000-000000000001", "ana.nueva"), draft.subject());
            assertEquals("8c3b8c1a-1111-4222-8333-444444444444", draft.correlationId());
            assertEquals("ana.nueva", draft.payload().get("targetUsername"));
            assertEquals(true, draft.payload().get("enabled"));
            assertEquals(true, draft.payload().get("temporaryAccess"), "lo que mto-users llama temporaryCredential, con un nombre que el saneador deja pasar");
            assertEquals(List.of("UPDATE_PASSWORD"), draft.payload().get("requiredActions"));
            assertFalse(draft.payload().containsKey("temporaryCredential"));
        }

        @Test
        void theProfileAssignedExampleKnowsTheUserOnlyByIdAndKeepsTheProfile() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-users/profile-assigned.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.USERS_PROFILE_ASSIGNED, draft.type());
            assertEquals(Subject.of("user", "2f1c9d1e-0000-4000-8000-000000000001", null), draft.subject());
            assertEquals("mto-users-viewer", draft.payload().get("profile"));
            assertFalse(draft.payload().containsKey("targetUsername"), "mto-users no lo sabe: la regla avisa por USER_ID");
            assertEquals("2f1c9d1e-0000-4000-8000-000000000001", draft.payload().get("targetUserId"));
        }

        @Test
        void takingSomebodyOutIsWarningsWithTheSessionAndTheReservedNamespaceIsRefused() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(usersEnvelope("session", "revoked", Map.of("session", "sess-1")), context);
            adapter.handle(usersEnvelope("user", "deleted", Map.of("targetUsername", "ana.baja")), context);
            adapter.handle(usersEnvelope("client-roles", "added", Map.of("client", "mto-stock-api", "roles", List.of("stock-read"))), context);

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(3)).ingest(drafts.capture());
            ActivityEventDraft session = drafts.getAllValues().get(0);
            assertEquals(ActivityTypes.USERS_SESSION_REVOKED, session.type());
            assertEquals(ActivitySeverity.WARNING, session.severity());
            assertEquals("sess-1", session.payload().get("session"), "la sesion es lo que casa con la linea de Keycloak");
            assertEquals(ActivitySeverity.WARNING, drafts.getAllValues().get(1).severity());
            assertEquals("ana.baja", drafts.getAllValues().get(1).subject().label());
            assertEquals(ActivityTypes.USERS_CLIENT_ROLES_ADDED, drafts.getAllValues().get(2).type());
            assertEquals(ActivitySeverity.INFO, drafts.getAllValues().get(2).severity());
            assertEquals(List.of("stock-read"), drafts.getAllValues().get(2).payload().get("roles"));

            assertThrows(UnprocessableSourceEventException.class,
                    () -> adapter.handle(usersEnvelope("admin", "user-updated", Map.of()), context));
        }

        private SourceEnvelope usersEnvelope(String entity, String event, Map<String, Object> detail) {
            Map<String, Object> values = new java.util.LinkedHashMap<>();
            values.put("targetUserId", USER_ID);
            values.putAll(detail);
            return new SourceEnvelope(UUID.randomUUID(), "user-" + USER_ID, "mto-users", Instant.parse("2026-09-28T10:00:00Z"),
                    "USERS_" + entity.toUpperCase().replace('-', '_') + "_" + event.toUpperCase().replace('-', '_'),
                    Map.of("entityName", entity, "entityId", USER_ID, "eventName", event, "values", values), "hash",
                    new SourceActor("u-admin", "usuarios.responsable", "PERSON"), "req-1");
        }
    }

    // ---------------------------------------------------------------------------------------
    // Fuente mto-maintenance
    // ---------------------------------------------------------------------------------------

    @Nested
    class Maintenance {

        private final ActivityIngestor ingestor = mock(ActivityIngestor.class);
        private final MaintenanceSourceAdapter adapter = new MaintenanceSourceAdapter(ingestor);
        private final SourceEventContext context = new SourceEventContext("maintenance", null, "mto.maintenance.order.created");

        @Test
        void theUrgentOrderExampleBecomesACriticalLineAboutTheOrderWithThePersonWhoOpenedIt() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-maintenance/order-created.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.MAINTENANCE_ORDER_CREATED, draft.type());
            assertEquals(ActivitySeverity.CRITICAL, draft.severity(), "una orden URGENT");
            assertEquals("mto-maintenance", draft.sourceService());
            assertEquals("a0000000-0000-4000-8000-000000000001", draft.sourceEventId());
            assertEquals(Instant.parse("2026-09-29T09:00:00Z"), draft.occurredAt());
            assertEquals(Actor.person("mantenimiento.tecnico", "6f1b1c8e-0000-4000-8000-000000000031"), draft.actor());
            assertEquals(Subject.of("order", "40000000-0000-4000-8000-000000000002", "MO-000124"), draft.subject());
            assertEquals("8c3b8c1a-1111-4222-8333-444444444444", draft.correlationId(), "el X-Correlation-Id de la peticion");
            assertEquals("order", draft.payload().get("entityName"));
            assertEquals("created", draft.payload().get("eventName"));
            assertEquals("URGENT", draft.payload().get("type"));
            assertEquals("PRF-12-2.27", draft.payload().get("assetCode"));
            assertEquals(6, ((Number) draft.payload().get("executionPackageId")).intValue());
            assertFalse(draft.payload().containsKey("stationId"), "un valor nulo no se guarda");
        }

        @Test
        void theMaterialRejectedExampleIsAWarningWithTheStockCodeAndTheOrderInItsLabel() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-maintenance/material-rejected.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.MAINTENANCE_MATERIAL_REJECTED, draft.type());
            assertEquals(ActivitySeverity.WARNING, draft.severity());
            assertEquals(Subject.of("material", "a1000000-0000-4000-8000-000000000001", "MO-000123 GA70"), draft.subject());
            assertEquals("STK-001", draft.payload().get("stockErrorCode"), "lo que distingue la falta de existencias de otro rechazo");
            assertEquals("reserve", draft.payload().get("step"));
            assertEquals(409, ((Number) draft.payload().get("stockHttpStatus")).intValue());
        }

        @Test
        void thePreventiveDueSoonExampleComesFromTheSystemWithTheDateAsSubject() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-maintenance/preventive-due-soon.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.MAINTENANCE_PREVENTIVE_DUE_SOON, draft.type());
            assertEquals(ActivitySeverity.WARNING, draft.severity(), "uno ya vencido");
            assertEquals(Actor.system(), draft.actor(), "el trabajo diario no tiene persona detras");
            assertNull(draft.correlationId());
            assertEquals("d1732d1f-eb16-3e1a-8151-6406237ab658", draft.sourceEventId(), "sale de la fecha: el segundo del dia es un duplicado en el inbox");
            assertEquals(Subject.of("preventive", "2026-09-29", "2 due"), draft.subject());
            assertEquals(2, ((List<?>) draft.payload().get("assets")).size());
        }

        @Test
        void everyExampleOfTheProducerIsRecordedWithTheSeverityOfTheFact() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());
            Map<String, ActivitySeverity> expected = new java.util.LinkedHashMap<>();
            expected.put("order-created", ActivitySeverity.CRITICAL);
            expected.put("order-status-changed", ActivitySeverity.INFO);
            expected.put("order-reassigned", ActivitySeverity.INFO);
            expected.put("defect-created", ActivitySeverity.WARNING);
            expected.put("defect-status-changed", ActivitySeverity.INFO);
            expected.put("inspection-created", ActivitySeverity.WARNING);
            expected.put("inspection-item-failed", ActivitySeverity.WARNING);
            expected.put("inspection-defect-created", ActivitySeverity.WARNING);
            expected.put("inspection-corrective-order-created", ActivitySeverity.WARNING);
            expected.put("shift-started", ActivitySeverity.INFO);
            expected.put("shift-closed", ActivitySeverity.INFO);
            expected.put("shift-cancelled", ActivitySeverity.WARNING);
            expected.put("material-rejected", ActivitySeverity.WARNING);
            expected.put("material-failed", ActivitySeverity.WARNING);
            expected.put("material-in-doubt", ActivitySeverity.WARNING);
            expected.put("asset-disabled", ActivitySeverity.WARNING);
            expected.put("preventive-due-soon", ActivitySeverity.WARNING);

            expected.keySet().forEach(name -> adapter.handle(fixture("contracts/mto-maintenance/" + name + ".json"), context));

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(expected.size())).ingest(drafts.capture());
            List<ActivityEventDraft> all = drafts.getAllValues();
            int index = 0;
            for (Map.Entry<String, ActivitySeverity> entry : expected.entrySet()) {
                ActivityEventDraft draft = all.get(index++);
                assertEquals("maintenance." + entry.getKey().replaceFirst("-", "."), draft.type(), entry.getKey());
                assertTrue(ActivityTypes.isKnown(draft.type()), "los diecisiete estan en el catalogo: " + draft.type());
                assertEquals(entry.getValue(), draft.severity(), entry.getKey());
                assertEquals("mto-maintenance", draft.sourceService());
                assertNotNull(draft.subject().id(), entry.getKey());
                assertEquals(entry.getKey().replaceFirst("-.*", ""), draft.payload().get("entityName"), entry.getKey());
            }
            assertEquals(Actor.system(), all.get(14).actor(), "el reintento automatico de stock no tiene persona");
            assertEquals(Actor.person("mantenimiento.responsable", "6f1b1c8e-0000-4000-8000-000000000032"), all.get(15).actor());
        }

        @Test
        void theShiftExamplesKeepTheCrewAndTheVehiclesOfMtoResourcesAndTheCancelledOneIsAWarning() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-maintenance/shift-cancelled.json"), context);
            adapter.handle(fixture("contracts/mto-maintenance/shift-closed.json"), context);

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(2)).ingest(drafts.capture());
            ActivityEventDraft cancelled = drafts.getAllValues().get(0);
            assertEquals(ActivityTypes.MAINTENANCE_SHIFT_CANCELLED, cancelled.type());
            assertTrue(ActivityTypes.isKnown(cancelled.type()));
            assertEquals(ActivitySeverity.WARNING, cancelled.severity(), "un turno cancelado es una posesion que no se hizo, como una orden cancelada");
            assertEquals(Subject.of("shift", "90000000-0000-4000-8000-000000000001", "SH-000077"), cancelled.subject());
            assertEquals(Actor.person("mantenimiento.responsable", "6f1b1c8e-0000-4000-8000-000000000032"), cancelled.actor());
            assertEquals("CANCELLED", cancelled.payload().get("status"));
            assertEquals("equipo.jefe", cancelled.payload().get("teamLeaderUsername"), "la dotacion de mto-resources viaja en el turno");
            assertEquals("c0000000-0000-4000-8000-000000000002", cancelled.payload().get("supervisorPersonId"));
            assertEquals(3, ((List<?>) cancelled.payload().get("linemanPersonIds")).size());
            assertEquals(List.of("DR-02"), cancelled.payload().get("vehicleCodes"));
            assertFalse(cancelled.payload().containsKey("actualEnd"), "un valor nulo no se guarda");

            ActivityEventDraft closed = drafts.getAllValues().get(1);
            assertEquals(ActivitySeverity.INFO, closed.severity(), "cerrar un turno es lo ordinario");
            List<?> vehicles = (List<?>) closed.payload().get("vehicles");
            assertEquals(1, vehicles.size());
            Map<?, ?> vehicle = (Map<?, ?>) vehicles.getFirst();
            assertEquals("DR-02", vehicle.get("code"));
            Map<?, ?> parking = (Map<?, ?>) vehicle.get("parking");
            assertEquals(31, ((Number) parking.get("trackId")).intValue(), "donde se dejo el vehiculo cabe en la profundidad del saneador");
            assertEquals(4.25, ((Number) parking.get("kp")).doubleValue(), 0.0001);
        }

        @Test
        void anEventTheCatalogueDoesNotKnowIsRecordedAnywayAndOneWithoutEntityIsRefused() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(maintenanceEnvelope(Map.of("entityName", "task", "entityId", "t-1", "eventName", "completed",
                    "values", Map.of("code", "MO-000123", "minutes", 45))), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals("maintenance.task.completed", draft.type());
            assertFalse(ActivityTypes.isKnown(draft.type()), "un evento nuevo del productor se registra antes de tener regla");
            assertEquals(ActivitySeverity.INFO, draft.severity());
            assertEquals(Subject.of("task", "t-1", "MO-000123"), draft.subject());
            assertEquals(45, draft.payload().get("minutes"));

            assertThrows(UnprocessableSourceEventException.class,
                    () -> adapter.handle(maintenanceEnvelope(Map.of("entityId", "t-1", "eventName", "completed")), context));
        }

        @Test
        void theShippedMaintenanceRulesTellTheManagerAndTheAssignedPerson() {
            List<NotificationFactory.NotificationDraft> created = new ArrayList<>();
            NotificationFactory factory = draft -> {
                created.add(draft);
                return Notification.builder().build();
            };
            ThrottleGate throttle = mock(ThrottleGate.class);
            when(throttle.tryAcquire(anyString(), anyString(), any())).thenReturn(true);
            RuleEngineImpl engine = new RuleEngineImpl(new YamlRuleRepository(new ClassPathResource("notification-rules.yml"), Map.of()),
                    new RuleExpressionEvaluator(), throttle, factory);
            java.util.function.Function<String, NotificationFactory.NotificationDraft> only = name -> {
                created.clear();
                ActivityEventDraft draft = draftOf(name);
                engine.evaluate(lineOf(draft), draft.payload());
                assertEquals(1, created.size(), name + " dispara " + created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
                return created.getFirst();
            };

            NotificationFactory.NotificationDraft urgent = only.apply("order-created");
            assertEquals("maintenance-order-urgent", urgent.ruleKey());
            assertEquals(ActivitySeverity.CRITICAL, urgent.severity());
            assertEquals(List.of(Audience.profile("mto-maintenance-manager"), Audience.profile("mto-position-chief-maintenance")), urgent.audiences());
            assertEquals(List.of("inbox", "email"), urgent.channels());
            assertEquals("Orden urgente MO-000124: Broken contact wire at kp 12+848", urgent.title());
            assertEquals("mantenimiento.tecnico ha abierto la orden urgente MO-000124 sobre PRF-12-2.27 (12-2.27), via 2.", urgent.body());
            assertEquals("/mantenimiento/ordenes/40000000-0000-4000-8000-000000000002", urgent.link());

            NotificationFactory.NotificationDraft assigned = only.apply("order-status-changed");
            assertEquals("maintenance-order-assigned", assigned.ruleKey());
            assertEquals(List.of(Audience.user("mantenimiento.tecnico")), assigned.audiences(), "a la persona asignada, no al responsable");
            assertEquals(List.of("inbox"), assigned.channels());
            assertEquals("Orden MO-000123 asignada a ti", assigned.title());
            assertEquals("/mantenimiento/ordenes/40000000-0000-4000-8000-000000000001", assigned.link());

            NotificationFactory.NotificationDraft noStock = only.apply("material-rejected");
            assertEquals("maintenance-material-no-stock", noStock.ruleKey(), "STK-001 es falta de existencias: tambien al almacen");
            assertEquals(List.of(Audience.profile("mto-maintenance-manager"), Audience.profile("mto-position-chief-maintenance"), Audience.profile("mto-warehouse-admin")), noStock.audiences());
            assertEquals(ActivitySeverity.WARNING, noStock.severity(), "sin gravedad en la regla, la de la linea");
            assertEquals("Sin existencias de GA70 para la orden MO-000123", noStock.title());

            NotificationFactory.NotificationDraft inDoubt = only.apply("material-in-doubt");
            assertEquals("maintenance-material-stock-unavailable", inDoubt.ruleKey());
            verify(throttle).tryAcquire("maintenance-material-stock-unavailable", "40000000-0000-4000-8000-000000000001", Duration.ofHours(1));
            assertTrue(inDoubt.body().contains("la peticion RESERVATION queda en duda"), inDoubt.body());

            NotificationFactory.NotificationDraft dueSoon = only.apply("preventive-due-soon");
            assertEquals("maintenance-preventive-due-soon", dueSoon.ruleKey());
            assertEquals("2 preventivos vencen en 7 dias (1 ya vencidos)", dueSoon.title());
            assertTrue(dueSoon.body().contains("SEC-T2") && dueSoon.body().contains("PRF-12-2.27"), dueSoon.body());
            assertEquals(List.of("inbox", "email"), dueSoon.channels());
            assertEquals("/mantenimiento/activos", dueSoon.link());

            // Un turno con dotacion avisa tambien a su jefe cuando otra persona lo inicia, lo cierra o lo cancela.
            java.util.function.Function<String, Map<String, NotificationFactory.NotificationDraft>> byRule = name -> {
                created.clear();
                ActivityEventDraft draft = draftOf(name);
                engine.evaluate(lineOf(draft), draft.payload());
                Map<String, NotificationFactory.NotificationDraft> fired = new java.util.LinkedHashMap<>();
                created.forEach(notice -> fired.put(notice.ruleKey(), notice));
                return fired;
            };
            Map<String, NotificationFactory.NotificationDraft> closedNotices = byRule.apply("shift-closed");
            assertEquals(List.of("maintenance-shift", "maintenance-shift-team-leader"), List.copyOf(closedNotices.keySet()));
            NotificationFactory.NotificationDraft shift = closedNotices.get("maintenance-shift");
            assertEquals("Turno SH-000077 cerrado", shift.title());
            assertTrue(shift.body().contains("330 minutos netos"), shift.body());
            NotificationFactory.NotificationDraft leaderClosed = closedNotices.get("maintenance-shift-team-leader");
            assertEquals(List.of(Audience.user("equipo.jefe")), leaderClosed.audiences(), "el jefe de la dotacion, por su usuario");
            assertEquals("Tu turno SH-000077 cerrado", leaderClosed.title());
            assertEquals("mantenimiento.tecnico ha cerrado tu turno SH-000077 del 2026-09-29 en las vias 2, con los vehiculos DR-02.", leaderClosed.body());

            Map<String, NotificationFactory.NotificationDraft> startedNotices = byRule.apply("shift-started");
            NotificationFactory.NotificationDraft started = startedNotices.get("maintenance-shift");
            assertEquals("Turno SH-000077 iniciado", started.title());
            assertEquals(ActivitySeverity.INFO, started.severity());
            assertEquals("Tu turno SH-000077 iniciado", startedNotices.get("maintenance-shift-team-leader").title());

            Map<String, NotificationFactory.NotificationDraft> cancelledNotices = byRule.apply("shift-cancelled");
            NotificationFactory.NotificationDraft shiftCancelled = cancelledNotices.get("maintenance-shift");
            assertEquals(List.of(Audience.profile("mto-maintenance-manager"), Audience.profile("mto-position-chief-maintenance")), shiftCancelled.audiences());
            assertEquals(List.of("inbox"), shiftCancelled.channels());
            assertEquals(ActivitySeverity.WARNING, shiftCancelled.severity(), "sin gravedad en la regla, la de la linea");
            assertEquals("Turno SH-000077 cancelado", shiftCancelled.title());
            assertEquals("mantenimiento.responsable ha cancelado el turno SH-000077 del 2026-09-29 (equipo EQ-1) en las vias 2, que ya habia empezado.",
                    shiftCancelled.body());
            assertEquals("/mantenimiento/turnos/90000000-0000-4000-8000-000000000001", shiftCancelled.link());
            NotificationFactory.NotificationDraft leaderCancelled = cancelledNotices.get("maintenance-shift-team-leader");
            assertEquals(ActivitySeverity.WARNING, leaderCancelled.severity(), "el jefe se entera con la misma gravedad");
            assertEquals("/mantenimiento/turnos/90000000-0000-4000-8000-000000000001", leaderCancelled.link());

            created.clear();
            ActivityEventDraft byTheLeader = draftOf("shift-closed");
            ActivityEvent closedByTheLeader = lineOf(byTheLeader);
            closedByTheLeader.setActorUsername("equipo.jefe");
            engine.evaluate(closedByTheLeader, byTheLeader.payload());
            assertEquals(List.of("maintenance-shift"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList(),
                    "lo que hace el jefe con su turno no le avisa a el");

            for (String silent : List.of("defect-status-changed", "inspection-defect-created", "inspection-item-failed")) {
                created.clear();
                ActivityEventDraft draft = draftOf(silent);
                engine.evaluate(lineOf(draft), draft.payload());
                assertTrue(created.isEmpty(), silent + " se registra sin aviso");
            }
        }

        private ActivityEventDraft draftOf(String name) {
            ActivityIngestor recorder = mock(ActivityIngestor.class);
            when(recorder.ingest(any())).thenReturn(Optional.empty());
            new MaintenanceSourceAdapter(recorder).handle(fixture("contracts/mto-maintenance/" + name + ".json"), context);
            return ingested(recorder);
        }

        private ActivityEvent lineOf(ActivityEventDraft draft) {
            ActivityEvent event = line(draft.sourceService(), draft.type(), draft.actor(), draft.subject().type(), draft.subject().id(), draft.occurredAt());
            event.setSeverity(draft.severity());
            event.setSubjectLabel(draft.subject().label());
            event.setCorrelationId(draft.correlationId());
            return event;
        }

        private SourceEnvelope maintenanceEnvelope(Map<String, Object> data) {
            return new SourceEnvelope(UUID.randomUUID(), "ref", "mto-maintenance", Instant.parse("2026-09-29T09:00:00Z"), "MAINTENANCE_X",
                    data, "hash", new SourceActor("6f1b1c8e-0000-4000-8000-000000000031", "mantenimiento.tecnico", "PERSON"), "req-1");
        }
    }

    // ---------------------------------------------------------------------------------------
    // Fuente mto-production
    // ---------------------------------------------------------------------------------------

    @Nested
    class Production {

        private final ActivityIngestor ingestor = mock(ActivityIngestor.class);
        private final ProductionSourceAdapter adapter = new ProductionSourceAdapter(ingestor);
        private final SourceEventContext context = new SourceEventContext("production", null, "mto.production.daily-report.submitted");

        /** El ejemplo que versiona mto-production: el parte por su codigo, con quien lo envio y todo su values. */
        @Test
        void theSubmittedReportExampleBecomesALineAboutTheReportWithWhoSentIt() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-production/daily-report-submitted.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.PRODUCTION_DAILY_REPORT_SUBMITTED, draft.type());
            assertEquals(ActivityCategory.PRODUCTION, ActivityCategory.ofType(draft.type()));
            assertEquals(ActivitySeverity.INFO, draft.severity());
            assertEquals("mto-production", draft.sourceService());
            assertEquals(Subject.of("daily-report", "e0000000-0000-4000-8000-000000000042", "PR-000042"), draft.subject());
            assertEquals("produccion.encargado", draft.actor().username());
            assertEquals("submitted", draft.payload().get("eventName"));
            assertEquals("C-01", ((Map<?, ?>) draft.payload().get("team")).get("code"));
            assertFalse(draft.payload().containsKey("rejectionReason"), "lo que llega a null no se guarda");
        }

        /** Un parte rechazado es un WARNING: el equipo tiene que corregirlo. Un hito se nombra por su actividad y donde se alcanzo. */
        @Test
        void aRejectedReportIsAWarningAndAMilestoneIsNamedAfterItsActivityAndWhere() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            assertEquals(ActivitySeverity.WARNING, draftOf(fixture("contracts/mto-production/daily-report-rejected.json")).severity());
            assertEquals(ActivitySeverity.INFO, draftOf(fixture("contracts/mto-production/daily-report-approved.json")).severity());
            ActivityEventDraft track = draftOf(fixture("contracts/mto-production/milestone-reached-track.json"));
            assertEquals(ActivityTypes.PRODUCTION_MILESTONE_REACHED, track.type());
            assertEquals(Subject.of("milestone", "track-52-FOUNDATION_CONCRETE", "FOUNDATION_CONCRETE via 52"), track.subject());
            assertEquals("CONTACT_WIRE_STRINGING EP 5",
                    draftOf(fixture("contracts/mto-production/milestone-reached-package.json")).subject().label());
        }

        /**
         * Las reglas de produccion, con los ejemplos del productor pasando por el motor real: un parte enviado
         * avisa a quien supervisa, uno rechazado al jefe de su equipo, uno aprobado a nadie, y un hito a quien
         * supervisa con el enlace a la via o al panel.
         */
        @Test
        void theShippedProductionRulesTellTheManagerAndTheLeaderOfTheTeam() {
            List<NotificationFactory.NotificationDraft> created = new ArrayList<>();
            NotificationFactory factory = draft -> {
                created.add(draft);
                return Notification.builder().build();
            };
            ThrottleGate throttle = mock(ThrottleGate.class);
            when(throttle.tryAcquire(anyString(), anyString(), any())).thenReturn(true);
            RuleEngineImpl engine = new RuleEngineImpl(new YamlRuleRepository(new ClassPathResource("notification-rules.yml"), Map.of()),
                    new RuleExpressionEvaluator(), throttle, factory);

            ActivityEventDraft submitted = draftOf(fixture("contracts/mto-production/daily-report-submitted.json"));
            engine.evaluate(lineOf(submitted), submitted.payload());
            assertEquals(List.of("production-report-submitted"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            assertEquals(List.of(Audience.profile("mto-production-manager"), Audience.profile("mto-position-chief-construction")),
                    created.getFirst().audiences());
            assertEquals(List.of("inbox"), created.getFirst().channels());
            assertEquals("Parte PR-000042 enviado por C-01", created.getFirst().title());
            assertTrue(created.getFirst().body().startsWith("produccion.encargado ha enviado el parte PR-000042 del 2026-12-03 (noche) del equipo C-01 "
                    + "Construccion 1: 12 lineas de avance, 5 personas"), created.getFirst().body());
            assertEquals("/produccion/partes/e0000000-0000-4000-8000-000000000042", created.getFirst().link());

            created.clear();
            ActivityEventDraft rejected = draftOf(fixture("contracts/mto-production/daily-report-rejected.json"));
            engine.evaluate(lineOf(rejected), rejected.payload());
            assertEquals(List.of("production-report-rejected"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            assertEquals(List.of(Audience.user("construccion.jefe")), created.getFirst().audiences(), "al jefe del equipo, que lo corrige");
            assertEquals(ActivitySeverity.WARNING, created.getFirst().severity());
            assertTrue(created.getFirst().body().contains("Faltan los macizos del poste 68-2.05 al 68-2.11"), created.getFirst().body());
            assertEquals("/produccion/partes/e0000000-0000-4000-8000-000000000042", created.getFirst().link());

            created.clear();
            ActivityEventDraft approved = draftOf(fixture("contracts/mto-production/daily-report-approved.json"));
            engine.evaluate(lineOf(approved), approved.payload());
            assertTrue(created.isEmpty(), "aprobar no avisa a nadie: es lo esperado");

            ActivityEventDraft track = draftOf(fixture("contracts/mto-production/milestone-reached-track.json"));
            engine.evaluate(lineOf(track), track.payload());
            ActivityEventDraft whole = draftOf(fixture("contracts/mto-production/milestone-reached-package.json"));
            engine.evaluate(lineOf(whole), whole.payload());
            assertEquals(List.of("production-milestone-reached-track", "production-milestone-reached-package"),
                    created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            assertEquals("Hormigonado de macizo al 100 % en la via 52", created.getFirst().title());
            assertEquals("/produccion/vias/52", created.getFirst().link());
            assertEquals("Tendido de hilo de contacto al 100 % en el paquete 5", created.get(1).title());
            assertEquals("/produccion", created.get(1).link());
            assertEquals(List.of(Audience.profile("mto-production-manager"), Audience.profile("mto-position-chief-construction")),
                    created.get(1).audiences());
        }

        private ActivityEventDraft draftOf(SourceEnvelope envelope) {
            ActivityIngestor recorder = mock(ActivityIngestor.class);
            when(recorder.ingest(any())).thenReturn(Optional.empty());
            new ProductionSourceAdapter(recorder).handle(envelope, context);
            return ingested(recorder);
        }

        private ActivityEvent lineOf(ActivityEventDraft draft) {
            ActivityEvent event = line(draft.sourceService(), draft.type(), draft.actor(), draft.subject().type(), draft.subject().id(), draft.occurredAt());
            event.setSeverity(draft.severity());
            event.setSubjectLabel(draft.subject().label());
            event.setCorrelationId(draft.correlationId());
            return event;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Fuente mto-stock
    // ---------------------------------------------------------------------------------------

    @Nested
    class Stock {

        private final ActivityIngestor ingestor = mock(ActivityIngestor.class);
        private final StockSourceAdapter adapter = new StockSourceAdapter(ingestor);
        private final SourceEventContext context = new SourceEventContext("stock", null, "mto.stock.material.below-minimum");

        @Test
        void theBelowMinimumExampleBecomesAWarningAboutTheMaterialWithThePersonWhoTookItOut() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-stock/material-below-minimum.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.STOCK_MATERIAL_BELOW_MINIMUM, draft.type());
            assertEquals(ActivitySeverity.WARNING, draft.severity());
            assertEquals("mto-stock", draft.sourceService());
            assertEquals("f0000000-0000-4000-8000-000000000001", draft.sourceEventId());
            assertEquals(Instant.parse("2026-09-29T09:00:00Z"), draft.occurredAt());
            assertEquals(Actor.person("almacen.operario", "6f1b1c8e-0000-4000-8000-000000000041"), draft.actor());
            assertEquals(Subject.of("material", "b0000000-0000-4000-8000-000000000001", "GA70"), draft.subject());
            assertEquals("8c3b8c1a-1111-4222-8333-444444444444", draft.correlationId(), "el X-Correlation-Id de la peticion");
            assertEquals("material", draft.payload().get("entityName"));
            assertEquals("below-minimum", draft.payload().get("eventName"));
            assertEquals("OUTPUT", draft.payload().get("operation"));
            assertEquals(8.0, ((Number) draft.payload().get("availableAfter")).doubleValue(), 0.0001);
            assertEquals(10.0, ((Number) draft.payload().get("minimumStockLevel")).doubleValue(), 0.0001);
            assertEquals("c0000000-0000-4000-8000-000000000001", draft.payload().get("warehouseId"));
        }

        @Test
        void aReservationTouchedBySomebodyElseIsAWarningAndOneReleasedByItsCreatorIsInfo() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-stock/reservation-cancelled.json"), context);
            adapter.handle(fixture("contracts/mto-stock/reservation-released.json"), context);

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(2)).ingest(drafts.capture());
            ActivityEventDraft cancelled = drafts.getAllValues().get(0);
            assertEquals(ActivityTypes.STOCK_RESERVATION_CANCELLED, cancelled.type());
            assertEquals(ActivitySeverity.WARNING, cancelled.severity(), "la creo mantenimiento y la cancela una persona del almacen");
            assertEquals(Subject.of("reservation", "d0000000-0000-4000-8000-000000000001", "GA70 EP-6"), cancelled.subject());
            assertEquals("service-account-mto-maintenance-svc", cancelled.payload().get("createdBy"));
            assertEquals("almacen.responsable", cancelled.actor().username());
            assertEquals(4.0, ((Number) cancelled.payload().get("quantity")).doubleValue(), 0.0001);
            ActivityEventDraft released = drafts.getAllValues().get(1);
            assertEquals(ActivityTypes.STOCK_RESERVATION_RELEASED, released.type());
            assertEquals(ActivitySeverity.INFO, released.severity(), "la libera quien la creo");
            assertEquals(ActorKind.SERVICE, released.actor().kind());
            assertEquals("service-account-mto-maintenance-svc", released.actor().username());
        }

        @Test
        void anAdjustmentIsAWarningWhenNegativeAndInfoWhenPositiveAndAnEventWithoutEntityIsRefused() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-stock/adjustment-registered.json"), context);
            adapter.handle(stockEnvelope("adjustment", "e0000000-0000-4000-8000-000000000002", "registered",
                    Map.of("materialCode", "GA70", "direction", "POSITIVE", "quantity", 2)), context);

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(2)).ingest(drafts.capture());
            ActivityEventDraft negative = drafts.getAllValues().get(0);
            assertEquals(ActivityTypes.STOCK_ADJUSTMENT_REGISTERED, negative.type());
            assertEquals(ActivitySeverity.WARNING, negative.severity());
            assertEquals(Subject.of("adjustment", "e0000000-0000-4000-8000-000000000001", "GA70"), negative.subject());
            assertEquals("RECUENTO-2026-39", negative.payload().get("externalReference"));
            assertEquals("Recuento semanal: 3 unidades danadas", negative.payload().get("notes"));
            assertEquals(ActivitySeverity.INFO, drafts.getAllValues().get(1).severity());

            assertThrows(UnprocessableSourceEventException.class,
                    () -> adapter.handle(stockEnvelope(null, "x", "registered", Map.of()), context));
        }

        @Test
        void theShippedStockRulesTellTheWarehouseAndMaintenanceWhatTheyShould() {
            List<NotificationFactory.NotificationDraft> created = new ArrayList<>();
            NotificationFactory factory = draft -> {
                created.add(draft);
                return Notification.builder().build();
            };
            ThrottleGate throttle = mock(ThrottleGate.class);
            when(throttle.tryAcquire(anyString(), anyString(), any())).thenReturn(true);
            RuleEngineImpl engine = new RuleEngineImpl(new YamlRuleRepository(new ClassPathResource("notification-rules.yml"), Map.of()),
                    new RuleExpressionEvaluator(), throttle, factory);

            ActivityEventDraft belowMinimum = draftOf(fixture("contracts/mto-stock/material-below-minimum.json"));
            engine.evaluate(lineOf(belowMinimum), belowMinimum.payload());
            assertEquals(List.of("stock-material-below-minimum"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            NotificationFactory.NotificationDraft lowStock = created.getFirst();
            assertEquals(List.of(Audience.profile("mto-warehouse-admin")), lowStock.audiences());
            assertEquals(List.of("inbox", "email"), lowStock.channels());
            assertEquals(ActivitySeverity.WARNING, lowStock.severity());
            assertEquals("Material GA70 por debajo del minimo", lowStock.title());
            assertTrue(lowStock.body().startsWith("almacen.operario ha dejado GA70 (Grapa de atirantado 70) en 8"), lowStock.body());
            assertTrue(lowStock.body().contains("al dar salida a 4"), lowStock.body());
            assertEquals("/almacen/materiales", lowStock.link());
            verify(throttle).tryAcquire("stock-material-below-minimum", "b0000000-0000-4000-8000-000000000001", Duration.ofHours(24));

            created.clear();
            ActivityEventDraft cancelled = draftOf(fixture("contracts/mto-stock/reservation-cancelled.json"));
            engine.evaluate(lineOf(cancelled), cancelled.payload());
            assertEquals(List.of("stock-reservation-touched-by-someone-else"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            NotificationFactory.NotificationDraft touched = created.getFirst();
            assertEquals(List.of(Audience.profile("mto-maintenance-manager"), Audience.profile("mto-position-chief-maintenance")), touched.audiences(), "a mantenimiento, que se queda sin material");
            assertEquals(List.of("inbox", "email"), touched.channels());
            assertEquals("Reserva de mantenimiento cancelada: GA70 para EP-6", touched.title());
            assertTrue(touched.body().startsWith("almacen.responsable ha cancelado en el almacen la reserva de 4"), touched.body());
            assertEquals("/almacen/reservas", touched.link());

            created.clear();
            ActivityEventDraft released = draftOf(fixture("contracts/mto-stock/reservation-released.json"));
            engine.evaluate(lineOf(released), released.payload());
            assertTrue(created.isEmpty(), "liberada por el mismo mantenimiento que la creo: nada que avisar");

            created.clear();
            ActivityEventDraft small = draftOf(fixture("contracts/mto-stock/adjustment-registered.json"));
            engine.evaluate(lineOf(small), small.payload());
            assertTrue(created.isEmpty(), "un ajuste de 3 unidades no llega al umbral");

            created.clear();
            ActivityEventDraft large = draftOf(stockEnvelope("adjustment", "e0000000-0000-4000-8000-000000000003", "registered",
                    Map.of("materialCode", "GA70", "materialName", "Grapa de atirantado 70", "unit", "ud", "warehouseCode", "ALM-HZL",
                            "direction", "NEGATIVE", "quantity", 150, "externalReference", "RECUENTO-2026-39")));
            engine.evaluate(lineOf(large), large.payload());
            assertEquals(List.of("stock-large-negative-adjustment"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            assertEquals(List.of(Audience.profile("mto-warehouse-admin")), created.getFirst().audiences());
            assertEquals("Ajuste negativo de 150 ud de GA70", created.getFirst().title());
            assertTrue(created.getFirst().body().contains("en ALM-HZL (RECUENTO-2026-39)"), created.getFirst().body());
            assertEquals("/almacen/movimientos", created.getFirst().link());
        }

        private ActivityEventDraft draftOf(SourceEnvelope envelope) {
            ActivityIngestor recorder = mock(ActivityIngestor.class);
            when(recorder.ingest(any())).thenReturn(Optional.empty());
            new StockSourceAdapter(recorder).handle(envelope, context);
            return ingested(recorder);
        }

        private ActivityEvent lineOf(ActivityEventDraft draft) {
            ActivityEvent event = line(draft.sourceService(), draft.type(), draft.actor(), draft.subject().type(), draft.subject().id(), draft.occurredAt());
            event.setSeverity(draft.severity());
            event.setSubjectLabel(draft.subject().label());
            event.setCorrelationId(draft.correlationId());
            return event;
        }

        private SourceEnvelope stockEnvelope(String entityName, String entityId, String eventName, Map<String, Object> values) {
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            if (entityName != null) {
                data.put("entityName", entityName);
            }
            data.put("entityId", entityId);
            data.put("eventName", eventName);
            data.put("values", values);
            return new SourceEnvelope(UUID.randomUUID(), "ref", "mto-stock", Instant.parse("2026-09-29T09:00:00Z"), "STOCK_X",
                    data, "hash", new SourceActor("6f1b1c8e-0000-4000-8000-000000000042", "almacen.responsable", "PERSON"), "req-1");
        }
    }

    // ---------------------------------------------------------------------------------------
    // Fuente mto-field
    // ---------------------------------------------------------------------------------------

    @Nested
    class Field {

        private final ActivityIngestor ingestor = mock(ActivityIngestor.class);
        private final FieldSourceAdapter adapter = new FieldSourceAdapter(ingestor);
        private final SourceEventContext context = new SourceEventContext("field", null, "mto.field.possession.opened");

        @Test
        void theOpenedExampleIsAnInfoLineAboutThePossessionWithItsCodeAsCorrelation() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-field/possession-opened.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.FIELD_POSSESSION_OPENED, draft.type());
            assertEquals(ActivitySeverity.INFO, draft.severity());
            assertEquals("mto-field", draft.sourceService());
            assertEquals("b0000000-0000-4000-8000-000000000001", draft.sourceEventId());
            assertEquals(Instant.parse("2026-10-09T22:05:00Z"), draft.occurredAt());
            assertEquals(Actor.person("campo.responsable", "6f1b1c8e-0000-4000-8000-000000000041"), draft.actor());
            assertEquals(Subject.of("possession", "70000000-0000-4000-8000-000000000001", "PO-000012"), draft.subject());
            assertEquals("PO-000012", draft.correlationId(), "el codigo de la posesion agrupa la noche entera");
            assertEquals("possession", draft.payload().get("entityName"));
            assertEquals("opened", draft.payload().get("eventName"));
            assertEquals("2026-10-09", draft.payload().get("shiftDate"));
            assertEquals(2, ((Number) draft.payload().get("shiftCount")).intValue());
            assertEquals(List.of("EQ-NORTE", "EQ-SUR"), draft.payload().get("teamCodes"));
            assertEquals(2, ((List<?>) draft.payload().get("shifts")).size(), "los turnos de mto-maintenance viajan enteros");
        }

        @Test
        void theSixExamplesAreInTheCatalogueWithTheSeverityOfTheFact() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());
            Map<String, ActivitySeverity> expected = new java.util.LinkedHashMap<>();
            expected.put("opened", ActivitySeverity.INFO);
            expected.put("closed", ActivitySeverity.WARNING);
            expected.put("evacuation-issued", ActivitySeverity.CRITICAL);
            expected.put("evacuation-acknowledged", ActivitySeverity.INFO);
            expected.put("evacuation-unacknowledged", ActivitySeverity.CRITICAL);
            expected.put("clear-of-track", ActivitySeverity.INFO);

            expected.keySet().forEach(name -> adapter.handle(fixture("contracts/mto-field/possession-" + name + ".json"), context));

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(expected.size())).ingest(drafts.capture());
            List<ActivityEventDraft> all = drafts.getAllValues();
            int index = 0;
            for (Map.Entry<String, ActivitySeverity> entry : expected.entrySet()) {
                ActivityEventDraft draft = all.get(index++);
                assertEquals("field.possession." + entry.getKey(), draft.type(), entry.getKey());
                assertTrue(ActivityTypes.isKnown(draft.type()), "los seis estan en el catalogo: " + draft.type());
                assertEquals(entry.getValue(), draft.severity(), entry.getKey());
                assertEquals("mto-field", draft.sourceService());
                assertEquals("70000000-0000-4000-8000-000000000001", draft.subject().id(), "un solo agregado: siempre la posesion");
                assertEquals("PO-000012", draft.correlationId(), entry.getKey());
            }
            ActivityEventDraft closed = all.get(1);
            assertEquals("PO-000012", closed.subject().label());
            assertEquals(Boolean.TRUE, closed.payload().get("forced"), "cerrada a la fuerza con un equipo aun en la via");
            assertEquals("Fin de la ventana", closed.payload().get("closeReason"));
            ActivityEventDraft acknowledged = all.get(3);
            assertEquals(Actor.person("campo.tecnico1", "6f1b1c8e-0000-4000-8000-000000000042"), acknowledged.actor(), "quien acusa es el tecnico del dispositivo");
            assertEquals("PO-000012 EQ-NORTE", acknowledged.subject().label(), "lo que hace un equipo lleva su codigo");
            assertEquals(List.of("EQ-SUR"), acknowledged.payload().get("pendingTeams"));
            ActivityEventDraft unacknowledged = all.get(4);
            assertEquals(Actor.system(), unacknowledged.actor(), "el vigilante de acuses no tiene persona detras");
            assertEquals(150, ((Number) unacknowledged.payload().get("overdueSeconds")).intValue());
            assertEquals(List.of("EQ-SUR"), unacknowledged.payload().get("pendingTeams"));
            ActivityEventDraft clear = all.get(5);
            assertEquals("PO-000012 EQ-NORTE", clear.subject().label());
            assertEquals(Boolean.TRUE, clear.payload().get("earthingRemoved"));
            assertEquals(Boolean.FALSE, clear.payload().get("allClear"));
        }

        @Test
        void aRefusedAcknowledgementIsCriticalAnOrdinaryCloseIsInfoAndAnEventWithoutEntityIsRefused() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fieldEnvelope("possession", "70000000-0000-4000-8000-000000000001", "evacuation-acknowledged",
                    Map.of("code", "PO-000012", "teamCode", "EQ-SUR", "accepted", false, "reason", "Tren en el canton")), context);
            adapter.handle(fieldEnvelope("possession", "70000000-0000-4000-8000-000000000001", "closed",
                    Map.of("code", "PO-000012", "forced", false, "allClear", true)), context);

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(2)).ingest(drafts.capture());
            ActivityEventDraft refused = drafts.getAllValues().get(0);
            assertEquals(ActivityTypes.FIELD_POSSESSION_EVACUATION_ACKNOWLEDGED, refused.type());
            assertEquals(ActivitySeverity.CRITICAL, refused.severity(), "un equipo que dice que no puede salir de la via");
            assertEquals("PO-000012 EQ-SUR", refused.subject().label());
            assertEquals("campo.tecnico2", refused.actor().username());
            assertEquals(ActivitySeverity.INFO, drafts.getAllValues().get(1).severity(), "cerrada con todos fuera de la via");

            assertThrows(UnprocessableSourceEventException.class,
                    () -> adapter.handle(fieldEnvelope(null, "x", "opened", Map.of()), context));
        }

        @Test
        void theShippedFieldRulesTellTheSupervisorsWhatTheyShould() {
            List<NotificationFactory.NotificationDraft> created = new ArrayList<>();
            NotificationFactory factory = draft -> {
                created.add(draft);
                return Notification.builder().build();
            };
            ThrottleGate throttle = mock(ThrottleGate.class);
            when(throttle.tryAcquire(anyString(), anyString(), any())).thenReturn(true);
            RuleEngineImpl engine = new RuleEngineImpl(new YamlRuleRepository(new ClassPathResource("notification-rules.yml"), Map.of()),
                    new RuleExpressionEvaluator(), throttle, factory);

            ActivityEventDraft opened = draftOf(fixture("contracts/mto-field/possession-opened.json"));
            engine.evaluate(lineOf(opened), opened.payload());
            assertEquals(List.of("field-possession-opened"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            NotificationFactory.NotificationDraft openedNotice = created.getFirst();
            assertEquals(List.of(Audience.profile("mto-field-supervisor"), Audience.profile("mto-maintenance-manager"), Audience.profile("mto-position-chief-maintenance")), openedNotice.audiences());
            assertEquals(List.of("inbox"), openedNotice.channels());
            assertEquals(ActivitySeverity.INFO, openedNotice.severity());
            assertEquals("Posesion PO-000012 abierta", openedNotice.title());
            assertTrue(openedNotice.body().startsWith("campo.responsable ha abierto la posesion PO-000012 del 2026-10-09 con 2 turno(s) (equipos EQ-NORTE,EQ-SUR)"), openedNotice.body());
            assertEquals("/mantenimiento/turnos", openedNotice.link());

            created.clear();
            ActivityEventDraft issued = draftOf(fixture("contracts/mto-field/possession-evacuation-issued.json"));
            engine.evaluate(lineOf(issued), issued.payload());
            assertEquals(List.of("field-evacuation-issued"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            NotificationFactory.NotificationDraft evacuation = created.getFirst();
            assertEquals(List.of("inbox", "email"), evacuation.channels(), "un desalojo llega al correo");
            assertEquals(ActivitySeverity.CRITICAL, evacuation.severity());
            assertEquals("Desalojo de la via ordenado en la posesion PO-000012", evacuation.title());
            assertTrue(evacuation.body().contains("(orden 3) a los equipos EQ-NORTE,EQ-SUR: Tren de trabajos en aproximacion"), evacuation.body());

            created.clear();
            ActivityEventDraft acknowledged = draftOf(fixture("contracts/mto-field/possession-evacuation-acknowledged.json"));
            engine.evaluate(lineOf(acknowledged), acknowledged.payload());
            assertTrue(created.isEmpty(), "un acuse que dice que si, con otro equipo pendiente: el tablero de mto-field ya lo ensena");

            created.clear();
            ActivityEventDraft refused = draftOf(fieldEnvelope("possession", "70000000-0000-4000-8000-000000000001", "evacuation-acknowledged",
                    Map.of("code", "PO-000012", "shiftId", "90000000-0000-4000-8000-000000000002", "teamCode", "EQ-SUR", "deviceId", "tab-sur-01",
                            "accepted", false, "reason", "Tren en el canton", "allAcknowledged", false)));
            engine.evaluate(lineOf(refused), refused.payload());
            assertEquals(List.of("field-evacuation-refused"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            NotificationFactory.NotificationDraft refusal = created.getFirst();
            assertEquals(ActivitySeverity.CRITICAL, refusal.severity());
            assertEquals(List.of("inbox", "email"), refusal.channels());
            assertEquals("El equipo EQ-SUR no puede desalojar la via (posesion PO-000012)", refusal.title());
            assertTrue(refusal.body().startsWith("campo.tecnico2 (tab-sur-01) ha contestado que el equipo EQ-SUR no puede desalojar la via en la posesion PO-000012: Tren en el canton"), refusal.body());
            assertEquals("/mantenimiento/turnos/90000000-0000-4000-8000-000000000002", refusal.link(), "el turno del equipo en mto-maintenance");

            created.clear();
            ActivityEventDraft last = draftOf(fieldEnvelope("possession", "70000000-0000-4000-8000-000000000001", "evacuation-acknowledged",
                    Map.of("code", "PO-000012", "shiftId", "90000000-0000-4000-8000-000000000002", "teamCode", "EQ-SUR", "deviceId", "tab-sur-01",
                            "accepted", true, "allAcknowledged", true)));
            engine.evaluate(lineOf(last), last.payload());
            assertEquals(List.of("field-evacuation-complete"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            assertEquals(List.of(Audience.profile("mto-field-supervisor")), created.getFirst().audiences());
            assertEquals("Desalojo acusado por todos los equipos de la posesion PO-000012", created.getFirst().title());
            assertTrue(created.getFirst().body().startsWith("Con el acuse de EQ-SUR (campo.tecnico2)"), created.getFirst().body());

            created.clear();
            ActivityEventDraft overdue = draftOf(fixture("contracts/mto-field/possession-evacuation-unacknowledged.json"));
            engine.evaluate(lineOf(overdue), overdue.payload());
            assertEquals(List.of("field-evacuation-unacknowledged"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            NotificationFactory.NotificationDraft unacknowledged = created.getFirst();
            assertEquals(List.of("inbox", "email"), unacknowledged.channels());
            assertEquals(ActivitySeverity.CRITICAL, unacknowledged.severity());
            assertEquals("Equipos sin acusar el desalojo en la posesion PO-000012: EQ-SUR", unacknowledged.title());
            assertTrue(unacknowledged.body().startsWith("150 segundos despues de la orden de desalojo de campo.responsable (2026-10-09T23:40:00Z)"), unacknowledged.body());

            created.clear();
            ActivityEventDraft clear = draftOf(fixture("contracts/mto-field/possession-clear-of-track.json"));
            engine.evaluate(lineOf(clear), clear.payload());
            assertTrue(created.isEmpty(), "una salida de via con otro equipo aun dentro no avisa");

            created.clear();
            ActivityEventDraft allClear = draftOf(fieldEnvelope("possession", "70000000-0000-4000-8000-000000000001", "clear-of-track",
                    Map.of("code", "PO-000012", "shiftId", "90000000-0000-4000-8000-000000000002", "teamCode", "EQ-SUR", "deviceId", "tab-sur-01",
                            "earthingRemoved", true, "allClear", true)));
            engine.evaluate(lineOf(allClear), allClear.payload());
            assertEquals(List.of("field-all-clear"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            assertEquals("Via libre en la posesion PO-000012", created.getFirst().title());
            assertTrue(created.getFirst().body().endsWith("estan fuera de la via, con sus puestas a tierra retiradas."), created.getFirst().body());

            created.clear();
            ActivityEventDraft forced = draftOf(fixture("contracts/mto-field/possession-closed.json"));
            engine.evaluate(lineOf(forced), forced.payload());
            assertEquals(List.of("field-possession-closed"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            NotificationFactory.NotificationDraft forcedClose = created.getFirst();
            assertEquals(ActivitySeverity.WARNING, forcedClose.severity(), "sin gravedad en la regla, la del hecho: cerrada a la fuerza");
            assertEquals("Posesion PO-000012 cerrada a la fuerza", forcedClose.title());
            assertTrue(forcedClose.body().contains("a la fuerza, con equipos aun en la via: EQ-SUR. Motivo: Fin de la ventana"), forcedClose.body());

            created.clear();
            ActivityEventDraft closed = draftOf(fieldEnvelope("possession", "70000000-0000-4000-8000-000000000001", "closed",
                    Map.of("code", "PO-000012", "shiftDate", "2026-10-09", "forced", false, "allClear", true)));
            engine.evaluate(lineOf(closed), closed.payload());
            assertEquals(List.of("field-possession-closed"), created.stream().map(NotificationFactory.NotificationDraft::ruleKey).toList());
            assertEquals("Posesion PO-000012 cerrada", created.getFirst().title());
            assertEquals(ActivitySeverity.INFO, created.getFirst().severity());
            assertTrue(created.getFirst().body().endsWith("con todos los equipos fuera de la via."), created.getFirst().body());
        }

        private ActivityEventDraft draftOf(SourceEnvelope envelope) {
            ActivityIngestor recorder = mock(ActivityIngestor.class);
            when(recorder.ingest(any())).thenReturn(Optional.empty());
            new FieldSourceAdapter(recorder).handle(envelope, context);
            return ingested(recorder);
        }

        private ActivityEvent lineOf(ActivityEventDraft draft) {
            ActivityEvent event = line(draft.sourceService(), draft.type(), draft.actor(), draft.subject().type(), draft.subject().id(), draft.occurredAt());
            event.setSeverity(draft.severity());
            event.setSubjectLabel(draft.subject().label());
            event.setCorrelationId(draft.correlationId());
            return event;
        }

        private SourceEnvelope fieldEnvelope(String entityName, String entityId, String eventName, Map<String, Object> values) {
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            if (entityName != null) {
                data.put("entityName", entityName);
            }
            data.put("entityId", entityId);
            data.put("eventName", eventName);
            data.put("values", values);
            return new SourceEnvelope(UUID.randomUUID(), "ref", "mto-field", Instant.parse("2026-10-09T22:05:00Z"), "FIELD_X",
                    data, "hash", new SourceActor("6f1b1c8e-0000-4000-8000-000000000043", "campo.tecnico2", "PERSON"), "PO-000012");
        }
    }

    // ---------------------------------------------------------------------------------------
    // Fuente mto-resources
    // ---------------------------------------------------------------------------------------

    @Nested
    class Resources {

        private final ActivityIngestor ingestor = mock(ActivityIngestor.class);
        private final ResourcesSourceAdapter adapter = new ResourcesSourceAdapter(ingestor);
        private final SourceEventContext context = new SourceEventContext("resources", null, "mto.resources.team.updated");

        @Test
        void theTeamUpdatedExampleIsAnInfoLineAboutTheTeamWithItsLeaderAndItsLinemen() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(fixture("contracts/mto-resources/team-updated.json"), context);

            ActivityEventDraft draft = ingested(ingestor);
            assertEquals(ActivityTypes.RESOURCES_TEAM_UPDATED, draft.type());
            assertEquals(ActivityCategory.RESOURCES, ActivityCategory.ofType(draft.type()));
            assertEquals(ActivitySeverity.INFO, draft.severity());
            assertEquals("mto-resources", draft.sourceService());
            assertEquals("b0000000-0000-4000-8000-000000000005", draft.sourceEventId());
            assertEquals(Instant.parse("2026-10-16T09:00:00Z"), draft.occurredAt());
            assertEquals(Actor.person("recursos.gestor", "6f1b1c8e-0000-4000-8000-000000000051"), draft.actor());
            assertEquals(Subject.of("team", "d0000000-0000-4000-8000-000000000003", "A Team A"), draft.subject());
            assertEquals("8c3b8c1a-1111-4222-8333-555555555555", draft.correlationId());
            assertEquals("team", draft.payload().get("entityName"));
            assertEquals("updated", draft.payload().get("eventName"));
            assertEquals("equipo.jefe", ((Map<?, ?>) draft.payload().get("leader")).get("username"), "lo que leen las reglas del jefe");
            assertEquals(4, ((List<?>) draft.payload().get("members")).size());
            assertEquals(List.of(4, 5, 6), ((List<?>) draft.payload().get("executionPackageIds")).stream().map(id -> ((Number) id).intValue()).toList());
        }

        @Test
        void theNineExamplesAreInTheCatalogueWithTheSeverityOfTheFact() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());
            Map<String, ActivitySeverity> expected = new java.util.LinkedHashMap<>();
            expected.put("person-created", ActivitySeverity.INFO);
            expected.put("person-updated", ActivitySeverity.INFO);
            expected.put("person-deactivated", ActivitySeverity.WARNING);
            expected.put("team-created", ActivitySeverity.INFO);
            expected.put("team-updated", ActivitySeverity.INFO);
            expected.put("team-deactivated", ActivitySeverity.WARNING);
            expected.put("vehicle-created", ActivitySeverity.INFO);
            expected.put("vehicle-updated", ActivitySeverity.WARNING);
            expected.put("vehicle-deactivated", ActivitySeverity.WARNING);

            expected.keySet().forEach(name -> adapter.handle(fixture("contracts/mto-resources/" + name + ".json"), context));

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(expected.size())).ingest(drafts.capture());
            List<ActivityEventDraft> all = drafts.getAllValues();
            int index = 0;
            for (Map.Entry<String, ActivitySeverity> entry : expected.entrySet()) {
                ActivityEventDraft draft = all.get(index++);
                assertEquals("resources." + entry.getKey().replace('-', '.'), draft.type(), entry.getKey());
                assertTrue(ActivityTypes.isKnown(draft.type()), "los nueve estan en el catalogo: " + draft.type());
                assertEquals(entry.getValue(), draft.severity(), entry.getKey());
                assertEquals("mto-resources", draft.sourceService());
                assertEquals(Boolean.FALSE, draft.payload().get("republished"), entry.getKey());
            }
            assertEquals("PER-000003 Yossi Cohen", all.get(0).subject().label(), "una persona, por su codigo y su nombre completo");
            assertEquals("person", all.get(0).subject().type());
            assertNull(all.get(0).payload().get("phone"), "el telefono nunca viaja");
            ActivityEventDraft outOfService = all.get(7);
            assertEquals("RR-07 Unimog 7", outOfService.subject().label(), "un vehiculo, por su codigo y su nombre");
            assertEquals("UNDER_REPAIR", outOfService.payload().get("operationalStatus"));
            assertEquals(Boolean.TRUE, outOfService.payload().get("availabilityChanged"));
        }

        @Test
        void aRepublicationIsNotRecordedAndAVehicleChangeThatKeepsItsAvailabilityIsInfo() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());

            adapter.handle(resourcesEnvelope("team", "d0000000-0000-4000-8000-000000000003", "updated",
                    Map.of("code", "A", "name", "Team A", "republished", true)), context);
            adapter.handle(resourcesEnvelope("vehicle", "f0000000-0000-4000-8000-000000000007", "updated",
                    Map.of("code", "RR-07", "name", "Unimog 7", "available", false, "availabilityChanged", false, "republished", false)), context);
            adapter.handle(resourcesEnvelope("vehicle", "f0000000-0000-4000-8000-000000000007", "updated",
                    Map.of("code", "RR-07", "name", "Unimog 7", "available", true, "availabilityChanged", true)), context);

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(2)).ingest(drafts.capture());
            assertEquals(ActivitySeverity.INFO, drafts.getAllValues().get(0).severity(), "una nota sobre un vehiculo que ya estaba en el taller");
            assertEquals(ActivitySeverity.INFO, drafts.getAllValues().get(1).severity(), "vuelve al servicio");
            assertEquals("RR-07 Unimog 7", drafts.getAllValues().get(1).subject().label());

            assertThrows(UnprocessableSourceEventException.class,
                    () -> adapter.handle(resourcesEnvelope(null, "x", "updated", Map.of()), context));
        }

        @Test
        void theShippedResourcesRulesTellTheLeaderAndTheManagers() {
            List<NotificationFactory.NotificationDraft> created = new ArrayList<>();
            NotificationFactory factory = draft -> {
                created.add(draft);
                return Notification.builder().build();
            };
            ThrottleGate throttle = mock(ThrottleGate.class);
            when(throttle.tryAcquire(anyString(), anyString(), any())).thenReturn(true);
            RuleEngineImpl engine = new RuleEngineImpl(new YamlRuleRepository(new ClassPathResource("notification-rules.yml"), Map.of()),
                    new RuleExpressionEvaluator(), throttle, factory);
            java.util.function.Function<SourceEnvelope, Map<String, NotificationFactory.NotificationDraft>> fired = envelope -> {
                created.clear();
                ActivityEventDraft draft = draftOf(envelope);
                engine.evaluate(lineOf(draft), draft.payload());
                Map<String, NotificationFactory.NotificationDraft> byRule = new java.util.LinkedHashMap<>();
                created.forEach(notice -> byRule.put(notice.ruleKey(), notice));
                return byRule;
            };

            Map<String, NotificationFactory.NotificationDraft> changed = fired.apply(fixture("contracts/mto-resources/team-updated.json"));
            assertEquals(List.of("resources-team-changed"), List.copyOf(changed.keySet()));
            NotificationFactory.NotificationDraft toTheLeader = changed.get("resources-team-changed");
            assertEquals(List.of(Audience.user("equipo.jefe")), toTheLeader.audiences(), "el jefe del equipo, por el usuario que trae el evento");
            assertEquals("Tu equipo A ha cambiado", toTheLeader.title());
            assertEquals("recursos.gestor ha cambiado tu equipo A (Team A): 4 linemen, supervisor Dana Mizrahi, vehiculo RR-07.", toTheLeader.body());
            assertEquals("/recursos/organigrama/d0000000-0000-4000-8000-000000000003", toTheLeader.link());

            Map<String, NotificationFactory.NotificationDraft> deactivated = fired.apply(fixture("contracts/mto-resources/team-deactivated.json"));
            assertEquals(List.of("resources-team-changed", "resources-team-deactivated"), List.copyOf(deactivated.keySet()));
            assertEquals("Tu equipo A desactivado", deactivated.get("resources-team-changed").title());
            assertEquals("recursos.gestor ha desactivado tu equipo A (Team A): sus linemen quedan libres.", deactivated.get("resources-team-changed").body());
            NotificationFactory.NotificationDraft toTheManagers = deactivated.get("resources-team-deactivated");
            assertEquals(List.of(Audience.profile("mto-resources-manager"), Audience.profile("mto-resources-admin"), Audience.profile("mto-maintenance-manager"), Audience.profile("mto-position-chief-maintenance")),
                    toTheManagers.audiences());
            assertEquals(ActivitySeverity.WARNING, toTheManagers.severity(), "sin gravedad en la regla, la de la baja");
            assertEquals("Equipo A desactivado", toTheManagers.title());
            assertEquals("/recursos/organigrama/d0000000-0000-4000-8000-000000000003", toTheManagers.link());

            Map<String, NotificationFactory.NotificationDraft> construction = fired.apply(resourcesEnvelope("team", "d0000000-0000-4000-8000-000000000009", "deactivated",
                    Map.of("code", "OBR-1", "name", "Obra 1", "discipline", "CONSTRUCTION", "leader", Map.of("username", "recursos.gestor"))));
            assertEquals(List.of("resources-team-deactivated"), List.copyOf(construction.keySet()), "el jefe que lo desactiva no se avisa a si mismo");
            assertEquals(List.of(Audience.profile("mto-resources-manager"), Audience.profile("mto-resources-admin")), construction.get("resources-team-deactivated").audiences(),
                    "un equipo de construccion no es de mantenimiento");

            Map<String, NotificationFactory.NotificationDraft> outOfService = fired.apply(fixture("contracts/mto-resources/vehicle-updated.json"));
            assertEquals(List.of("resources-vehicle-unavailable"), List.copyOf(outOfService.keySet()));
            NotificationFactory.NotificationDraft unavailable = outOfService.get("resources-vehicle-unavailable");
            assertEquals(List.of(Audience.profile("mto-maintenance-manager"), Audience.profile("mto-position-chief-maintenance"), Audience.profile("mto-resources-manager"), Audience.profile("mto-resources-admin")),
                    unavailable.audiences());
            assertEquals(ActivitySeverity.WARNING, unavailable.severity());
            assertEquals("Vehiculo RR-07 no disponible", unavailable.title());
            assertEquals("recursos.gestor ha dejado en UNDER_REPAIR el vehiculo RR-07 (Unimog 7, Unimog road-rail): mientras no este disponible no entra en ningun turno.",
                    unavailable.body());
            assertEquals("/recursos/flota/f0000000-0000-4000-8000-000000000007", unavailable.link());
            assertEquals("Vehiculo RR-07 retirado",
                    fired.apply(fixture("contracts/mto-resources/vehicle-deactivated.json")).get("resources-vehicle-unavailable").title());

            for (String silent : List.of("person-created", "person-updated", "person-deactivated", "team-created", "vehicle-created")) {
                assertTrue(fired.apply(fixture("contracts/mto-resources/" + silent + ".json")).isEmpty(), silent + " se registra sin aviso");
            }
            assertTrue(fired.apply(resourcesEnvelope("vehicle", "f0000000-0000-4000-8000-000000000007", "updated",
                    Map.of("code", "RR-07", "name", "Unimog 7", "operationalStatus", "UNDER_REPAIR", "available", false, "availabilityChanged", false))).isEmpty(),
                    "una nota sobre un vehiculo que ya estaba en el taller no avisa otra vez");
        }

        @Test
        void theExpiryAndInstrumentExamplesCarryTheSeverityAndTheLabelOfTheFact() {
            when(ingestor.ingest(any())).thenReturn(Optional.empty());
            Map<String, ActivitySeverity> expected = new java.util.LinkedHashMap<>();
            expected.put("qualification-expiring", ActivitySeverity.WARNING);
            expected.put("qualification-expired", ActivitySeverity.CRITICAL);
            expected.put("vehicle-document-expiring", ActivitySeverity.WARNING);
            expected.put("vehicle-document-expired", ActivitySeverity.CRITICAL);
            expected.put("calibration-expiring", ActivitySeverity.WARNING);
            expected.put("calibration-expired", ActivitySeverity.CRITICAL);
            expected.put("instrument-created", ActivitySeverity.INFO);
            expected.put("instrument-updated", ActivitySeverity.INFO);
            expected.put("instrument-deactivated", ActivitySeverity.WARNING);
            Map<String, String> types = Map.of(
                    "qualification-expiring", ActivityTypes.RESOURCES_QUALIFICATION_EXPIRING,
                    "qualification-expired", ActivityTypes.RESOURCES_QUALIFICATION_EXPIRED,
                    "vehicle-document-expiring", ActivityTypes.RESOURCES_VEHICLE_DOCUMENT_EXPIRING,
                    "vehicle-document-expired", ActivityTypes.RESOURCES_VEHICLE_DOCUMENT_EXPIRED,
                    "calibration-expiring", ActivityTypes.RESOURCES_CALIBRATION_EXPIRING,
                    "calibration-expired", ActivityTypes.RESOURCES_CALIBRATION_EXPIRED,
                    "instrument-created", ActivityTypes.RESOURCES_INSTRUMENT_CREATED,
                    "instrument-updated", ActivityTypes.RESOURCES_INSTRUMENT_UPDATED,
                    "instrument-deactivated", ActivityTypes.RESOURCES_INSTRUMENT_DEACTIVATED);

            expected.keySet().forEach(name -> adapter.handle(fixture("contracts/mto-resources/" + name + ".json"), context));

            ArgumentCaptor<ActivityEventDraft> drafts = ArgumentCaptor.forClass(ActivityEventDraft.class);
            verify(ingestor, times(expected.size())).ingest(drafts.capture());
            Map<String, ActivityEventDraft> byName = new java.util.LinkedHashMap<>();
            int index = 0;
            for (String name : expected.keySet()) {
                byName.put(name, drafts.getAllValues().get(index++));
            }
            byName.forEach((name, draft) -> {
                assertEquals(types.get(name), draft.type(), name);
                assertTrue(ActivityTypes.isKnown(draft.type()), "en el catalogo: " + draft.type());
                assertEquals(ActivityCategory.RESOURCES, ActivityCategory.ofType(draft.type()), name);
                assertEquals(expected.get(name), draft.severity(), name);
                assertEquals("mto-resources", draft.sourceService(), name);
            });

            ActivityEventDraft expiring = byName.get("qualification-expiring");
            assertEquals(Subject.of("qualification", "a1000000-0000-4000-8000-000000000010", "PER-000010 Eli Katz · RAIL-DRIVER"), expiring.subject(),
                    "la fila de la cualificacion, con la persona y el codigo de la cualificacion");
            assertEquals(Actor.system(), expiring.actor(), "el vigilante diario no tiene persona detras");
            assertNull(expiring.correlationId(), "ni peticion");
            assertEquals("623b9ffc-7df4-3060-b23b-af02ec4da882", expiring.sourceEventId(), "una vez por fecha de caducidad: el operationId derivado");
            assertEquals("c0000000-0000-4000-8000-000000000010", expiring.payload().get("personId"));
            assertEquals("equipo.operario", expiring.payload().get("username"));
            assertEquals(30, ((Number) expiring.payload().get("daysLeft")).intValue());
            assertEquals("equipo.jefe", ((Map<?, ?>) expiring.payload().get("leader")).get("username"), "el jefe de su equipo, a quien tambien se avisa");

            ActivityEventDraft expired = byName.get("qualification-expired");
            assertEquals("PER-000003 Yossi Cohen · LIC-C", expired.subject().label());
            assertNull(expired.payload().get("leader"), "la persona es el jefe de su equipo: no hay otro jefe a quien avisar");
            assertEquals(-1, ((Number) expired.payload().get("daysLeft")).intValue(), "caducada ayer");

            assertEquals(Subject.of("vehicle-document", "a2000000-0000-4000-8000-000000000002", "RR-07 · ROAD_INSPECTION"),
                    byName.get("vehicle-document-expiring").subject(), "el documento, por el vehiculo y su tipo");
            assertEquals("f0000000-0000-4000-8000-000000000007", byName.get("vehicle-document-expiring").payload().get("vehicleId"));
            assertEquals("RR-07 · INSURANCE", byName.get("vehicle-document-expired").subject().label());
            assertEquals(Subject.of("calibration", "a3000000-0000-4000-8000-000000000012", "PT-012 Earthing pole 25 kV"),
                    byName.get("calibration-expiring").subject(), "la calibracion, por el instrumento: su id es el del instrumento");
            assertEquals("DT-03 Voltage detector 25 kV", byName.get("calibration-expired").subject().label());

            ActivityEventDraft created = byName.get("instrument-created");
            assertEquals(Subject.of("instrument", "a3000000-0000-4000-8000-000000000012", "PT-012 Earthing pole 25 kV"), created.subject());
            assertEquals(Actor.person("recursos.gestor", "6f1b1c8e-0000-4000-8000-000000000051"), created.actor());
            assertEquals("8c3b8c1a-1111-4222-8333-555555555555", created.correlationId());
            assertEquals("2027-03-31", created.payload().get("calibrationExpiresOn"));
            assertEquals("EP25-88412", created.payload().get("serialNumber"));
            assertEquals(Boolean.FALSE, byName.get("instrument-deactivated").payload().get("active"));

            assertEquals("PER-000010 · RAIL-DRIVER", ResourcesSourceAdapter.label("qualification",
                    PayloadReader.of(Map.of("personCode", "PER-000010", "qualificationCode", "RAIL-DRIVER"))), "sin nombre, el codigo de la persona");
            assertEquals("ROAD_INSPECTION", ResourcesSourceAdapter.label("vehicle-document", PayloadReader.of(Map.of("kind", "ROAD_INSPECTION"))));

            adapter.handle(resourcesEnvelope("instrument", "ab000000-0000-4000-8000-000000000001", "updated",
                    Map.of("code", "VD-03", "name", "Voltage detector 25 kV", "republished", true)), context);
            verify(ingestor, times(expected.size())).ingest(any());
        }

        @Test
        void theShippedExpiryRulesTellThePersonHerLeaderAndTheManagersAndMailWhatExpired() {
            List<NotificationFactory.NotificationDraft> created = new ArrayList<>();
            NotificationFactory factory = draft -> {
                created.add(draft);
                return Notification.builder().build();
            };
            ThrottleGate throttle = mock(ThrottleGate.class);
            when(throttle.tryAcquire(anyString(), anyString(), any())).thenReturn(true);
            RuleEngineImpl engine = new RuleEngineImpl(new YamlRuleRepository(new ClassPathResource("notification-rules.yml"), Map.of()),
                    new RuleExpressionEvaluator(), throttle, factory);
            java.util.function.Function<SourceEnvelope, Map<String, NotificationFactory.NotificationDraft>> fired = envelope -> {
                created.clear();
                ActivityEventDraft draft = draftOf(envelope);
                engine.evaluate(lineOf(draft), draft.payload());
                Map<String, NotificationFactory.NotificationDraft> byRule = new java.util.LinkedHashMap<>();
                created.forEach(notice -> byRule.put(notice.ruleKey(), notice));
                return byRule;
            };
            List<Audience> resourcesManagers = List.of(Audience.profile("mto-resources-manager"), Audience.profile("mto-resources-admin"));
            List<Audience> fleetManagers = List.of(Audience.profile("mto-resources-manager"), Audience.profile("mto-resources-admin"),
                    Audience.profile("mto-maintenance-manager"), Audience.profile("mto-position-chief-maintenance"));

            // Una cualificacion a punto de caducar: a la persona, al jefe de su equipo y a los responsables de recursos.
            Map<String, NotificationFactory.NotificationDraft> qualificationExpiring = fired.apply(fixture("contracts/mto-resources/qualification-expiring.json"));
            assertEquals(List.of("resources-qualification-expiring"), List.copyOf(qualificationExpiring.keySet()));
            NotificationFactory.NotificationDraft soon = qualificationExpiring.get("resources-qualification-expiring");
            assertEquals(List.of(Audience.user("equipo.operario"), Audience.user("equipo.jefe"), resourcesManagers.get(0), resourcesManagers.get(1)),
                    soon.audiences(), "la persona y el jefe de su equipo por su usuario, y los responsables por su perfil");
            assertEquals(List.of("inbox"), soon.channels(), "lo que aun no ha caducado no va al correo");
            assertEquals(ActivitySeverity.WARNING, soon.severity(), "sin gravedad en la regla, la de la linea");
            assertEquals("Cualificacion RAIL-DRIVER de Eli Katz a punto de caducar", soon.title());
            assertEquals("La cualificacion RAIL-DRIVER (Rail auxiliary vehicle driver) de PER-000010 Eli Katz (equipo A) caduca el 2026-11-15, en 30 dias. "
                    + "Con ella caducada no entra en ningun turno: hay que renovarla antes.", soon.body());
            assertEquals("/recursos/personal/c0000000-0000-4000-8000-000000000010", soon.link());
            assertEquals("qualification", soon.subjectType());

            // Caducada, y la persona es el jefe de su equipo: leader viene nulo y no se le avisa dos veces.
            Map<String, NotificationFactory.NotificationDraft> qualificationExpired = fired.apply(fixture("contracts/mto-resources/qualification-expired.json"));
            assertEquals(List.of("resources-qualification-expired"), List.copyOf(qualificationExpired.keySet()));
            NotificationFactory.NotificationDraft expired = qualificationExpired.get("resources-qualification-expired");
            assertEquals(List.of(Audience.user("equipo.jefe"), resourcesManagers.get(0), resourcesManagers.get(1)), expired.audiences(),
                    "la audiencia del jefe queda en blanco y se omite: el jefe es ella, una sola vez");
            assertEquals(List.of("inbox", "email"), expired.channels(), "lo caducado llega tambien al correo");
            assertEquals(ActivitySeverity.CRITICAL, expired.severity());
            assertEquals("Cualificacion LIC-C de Yossi Cohen caducada", expired.title());
            assertEquals("La cualificacion LIC-C (Driving licence C) de PER-000003 Yossi Cohen (equipo A) caduco el 2026-10-15: hasta que se renueve no entra en ningun turno.",
                    expired.body());
            assertEquals("/recursos/personal/c0000000-0000-4000-8000-000000000003", expired.link());

            Map<String, Object> sameUser = new java.util.LinkedHashMap<>();
            sameUser.put("personId", "c0000000-0000-4000-8000-000000000003");
            sameUser.put("personCode", "PER-000003");
            sameUser.put("fullName", "Yossi Cohen");
            sameUser.put("username", "equipo.jefe");
            sameUser.put("qualificationCode", "LIC-C");
            sameUser.put("expiresOn", "2026-10-16");
            sameUser.put("daysLeft", -1);
            sameUser.put("leader", Map.of("username", "equipo.jefe"));
            assertEquals(List.of(Audience.user("equipo.jefe"), resourcesManagers.get(0), resourcesManagers.get(1)),
                    fired.apply(resourcesEnvelope("qualification", "a0000000-0000-4000-8000-000000000002", "expired", sameUser))
                            .get("resources-qualification-expired").audiences(),
                    "aunque el jefe llegara con el mismo usuario, una audiencia repetida es una sola");

            Map<String, Object> withoutUser = new java.util.LinkedHashMap<>(sameUser);
            withoutUser.remove("username");
            withoutUser.put("fullName", "Noam Biton");
            withoutUser.put("daysLeft", 1);
            withoutUser.put("expiresOn", "2026-10-18");
            NotificationFactory.NotificationDraft noInbox = fired.apply(resourcesEnvelope("qualification", "a0000000-0000-4000-8000-000000000003", "expiring",
                    withoutUser)).get("resources-qualification-expiring");
            assertEquals(List.of(Audience.user("equipo.jefe"), resourcesManagers.get(0), resourcesManagers.get(1)), noInbox.audiences(),
                    "una persona sin usuario no tiene bandeja: avisa a su jefe y a los responsables");
            assertTrue(noInbox.body().contains("caduca el 2026-10-18, manana."), noInbox.body());

            // Un documento de un vehiculo: a los responsables de recursos y al de mantenimiento, que monta los turnos.
            NotificationFactory.NotificationDraft documentSoon = fired.apply(fixture("contracts/mto-resources/vehicle-document-expiring.json"))
                    .get("resources-vehicle-document-expiring");
            assertEquals(fleetManagers, documentSoon.audiences());
            assertEquals(List.of("inbox"), documentSoon.channels());
            assertEquals(ActivitySeverity.WARNING, documentSoon.severity());
            assertEquals("Documento ROAD_INSPECTION del vehiculo RR-07 a punto de caducar", documentSoon.title());
            assertEquals("El documento ROAD_INSPECTION ITV-2026-118 del vehiculo RR-07 (Unimog 7) caduca el 2026-11-01, en 16 dias. "
                    + "Con el caducado, el vehiculo no entra en ningun turno: hay que renovarlo antes.", documentSoon.body());
            assertEquals("/recursos/flota/f0000000-0000-4000-8000-000000000007", documentSoon.link());

            NotificationFactory.NotificationDraft documentExpired = fired.apply(fixture("contracts/mto-resources/vehicle-document-expired.json"))
                    .get("resources-vehicle-document-expired");
            assertEquals(fleetManagers, documentExpired.audiences());
            assertEquals(List.of("inbox", "email"), documentExpired.channels());
            assertEquals(ActivitySeverity.CRITICAL, documentExpired.severity());
            assertEquals("Documento INSURANCE del vehiculo RR-07 caducado", documentExpired.title());
            assertEquals("El documento INSURANCE POL-55120 del vehiculo RR-07 (Unimog 7) caduco el 2026-10-14: hasta que se renueve, el vehiculo no entra en ningun turno.",
                    documentExpired.body());
            assertEquals("/recursos/flota/f0000000-0000-4000-8000-000000000007", documentExpired.link());

            Map<String, Object> today = new java.util.LinkedHashMap<>();
            today.put("vehicleId", "f0000000-0000-4000-8000-000000000007");
            today.put("vehicleCode", "RR-07");
            today.put("vehicleName", "Unimog 7");
            today.put("kind", "INSURANCE");
            today.put("expiresOn", "2026-10-17");
            today.put("daysLeft", 0);
            assertEquals("El documento INSURANCE del vehiculo RR-07 (Unimog 7) caduca el 2026-10-17, hoy. Con el caducado, el vehiculo no entra en ningun turno: hay que renovarlo antes.",
                    fired.apply(resourcesEnvelope("vehicle-document", "ad000000-0000-4000-8000-000000000003", "expiring", today))
                            .get("resources-vehicle-document-expiring").body(), "sin referencia, y el ultimo dia");

            // La calibracion de un instrumento: a los mismos tres.
            NotificationFactory.NotificationDraft calibrationSoon = fired.apply(fixture("contracts/mto-resources/calibration-expiring.json"))
                    .get("resources-calibration-expiring");
            assertEquals(fleetManagers, calibrationSoon.audiences());
            assertEquals(List.of("inbox"), calibrationSoon.channels());
            assertEquals("Calibracion del instrumento PT-012 a punto de caducar", calibrationSoon.title());
            assertEquals("La calibracion del instrumento PT-012 (Earthing pole 25 kV, EARTHING_POLE, n/s EP25-88412) caduca el 2026-10-30, en 14 dias. "
                    + "Con la calibracion caducada, el instrumento no entra en ningun turno: hay que calibrarlo antes.", calibrationSoon.body());
            assertEquals("/recursos/instrumentos", calibrationSoon.link());

            NotificationFactory.NotificationDraft calibrationExpired = fired.apply(fixture("contracts/mto-resources/calibration-expired.json"))
                    .get("resources-calibration-expired");
            assertEquals(fleetManagers, calibrationExpired.audiences());
            assertEquals(List.of("inbox", "email"), calibrationExpired.channels());
            assertEquals(ActivitySeverity.CRITICAL, calibrationExpired.severity());
            assertEquals("Calibracion del instrumento DT-03 caducada", calibrationExpired.title());
            assertEquals("La calibracion del instrumento DT-03 (Voltage detector 25 kV, VOLTAGE_DETECTOR, n/s VD-7731) caduco el 2026-10-12: "
                    + "hasta que se calibre de nuevo, el instrumento no entra en ningun turno.", calibrationExpired.body());
            assertEquals("/recursos/instrumentos", calibrationExpired.link());

            for (String silent : List.of("instrument-created", "instrument-updated", "instrument-deactivated")) {
                assertTrue(fired.apply(fixture("contracts/mto-resources/" + silent + ".json")).isEmpty(), silent + " se registra sin aviso");
            }
        }

        private ActivityEventDraft draftOf(SourceEnvelope envelope) {
            ActivityIngestor recorder = mock(ActivityIngestor.class);
            when(recorder.ingest(any())).thenReturn(Optional.empty());
            new ResourcesSourceAdapter(recorder).handle(envelope, context);
            return ingested(recorder);
        }

        private ActivityEvent lineOf(ActivityEventDraft draft) {
            ActivityEvent event = line(draft.sourceService(), draft.type(), draft.actor(), draft.subject().type(), draft.subject().id(), draft.occurredAt());
            event.setSeverity(draft.severity());
            event.setSubjectLabel(draft.subject().label());
            event.setCorrelationId(draft.correlationId());
            return event;
        }

        private SourceEnvelope resourcesEnvelope(String entityName, String entityId, String eventName, Map<String, Object> values) {
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            if (entityName != null) {
                data.put("entityName", entityName);
            }
            data.put("entityId", entityId);
            data.put("eventName", eventName);
            data.put("values", values);
            return new SourceEnvelope(UUID.randomUUID(), "ref", "mto-resources", Instant.parse("2026-10-16T09:00:00Z"), "RESOURCES_X",
                    data, "hash", new SourceActor("6f1b1c8e-0000-4000-8000-000000000051", "recursos.gestor", "PERSON"), "req-1");
        }
    }

    @Nested
    class UsersCorrelation {

        private final ActivityEventRepository repository = mock(ActivityEventRepository.class);
        private final UsersChangeCorrelator correlator = new UsersChangeCorrelator(repository, properties());
        private final Instant at = Instant.parse("2026-09-28T10:00:00Z");
        private final ActivityEventDraft anyDraft = ActivityEventDraft.builder().source("x", "y").type(ActivityTypes.USERS_USER_UPDATED)
                .occurredAt(at).build();

        @Test
        void theKeycloakLineArrivingAfterTheOneOfUsersIsSupersededByTheClosestOne() {
            ActivityEvent keycloak = line("keycloak-admin", ActivityTypes.USERS_ADMIN_USER_UPDATED, Actor.service("mto-users-svc", "svc"), "user", USER_ID, at);
            ActivityEvent near = line("mto-users", ActivityTypes.USERS_USER_DISABLED, Actor.person("alice", "u1"), "user", USER_ID, at.minusSeconds(5));
            ActivityEvent far = line("mto-users", ActivityTypes.USERS_USER_UPDATED, Actor.person("alice", "u1"), "user", USER_ID, at.minusSeconds(100));
            when(repository.findLinesBySubject(eq(Set.of(ActivityTypes.USERS_USER_UPDATED, ActivityTypes.USERS_USER_ENABLED, ActivityTypes.USERS_USER_DISABLED)),
                    eq("user"), eq(USER_ID), eq(at.minus(Duration.ofMinutes(2))), eq(at.plus(Duration.ofMinutes(2))))).thenReturn(List.of(far, near));
            when(repository.supersede(any(), any())).thenReturn(1);

            correlator.afterIngested(keycloak, anyDraft);

            verify(repository).supersede(keycloak.getId(), near.getId());
            verify(repository, never()).supersede(eq(keycloak.getId()), eq(far.getId()));
        }

        @Test
        void theUsersLineArrivingAfterSupersedesEveryOpenKeycloakLineOfThatChange() {
            ActivityEvent users = line("mto-users", ActivityTypes.USERS_OFFLINE_SESSION_ALL_REVOKED, Actor.person("alice", "u1"), "user", USER_ID, at);
            ActivityEvent consent1 = line("keycloak-admin", ActivityTypes.USERS_ADMIN_CONSENT_REVOKED, Actor.service("mto-users-svc", "svc"), "user", USER_ID, at.minusSeconds(3));
            ActivityEvent consent2 = line("keycloak-admin", ActivityTypes.USERS_ADMIN_CONSENT_REVOKED, Actor.service("mto-users-svc", "svc"), "user", USER_ID, at.minusSeconds(2));
            when(repository.findUnsupersededLines(eq("keycloak-admin"), eq(ActorKind.SERVICE), eq(Set.of(ActivityTypes.USERS_ADMIN_CONSENT_REVOKED)),
                    eq("user"), eq(USER_ID), any(), any())).thenReturn(List.of(consent1, consent2));
            when(repository.supersede(any(), any())).thenReturn(1);

            correlator.afterIngested(users, anyDraft);

            verify(repository).supersede(consent1.getId(), users.getId());
            verify(repository).supersede(consent2.getId(), users.getId());
        }

        @Test
        void aSessionClosedFromTheApplicationMatchesTheKeycloakLineOfThatSessionInEitherOrder() {
            ActivityEvent users = line("mto-users", ActivityTypes.USERS_SESSION_REVOKED, Actor.person("alice", "u1"), "user", USER_ID, at);
            ActivityEventDraft withSession = ActivityEventDraft.builder().source("mto-users", "s").type(ActivityTypes.USERS_SESSION_REVOKED)
                    .occurredAt(at).payload(Map.of("session", "sess-1")).build();
            ActivityEvent keycloak = line("keycloak-admin", ActivityTypes.USERS_ADMIN_SESSION_DELETED, Actor.service("mto-users-svc", "svc"), "session", "sess-1", at.plusSeconds(3));
            when(repository.findUnsupersededLines(eq("keycloak-admin"), eq(ActorKind.SERVICE), eq(Set.of(ActivityTypes.USERS_ADMIN_SESSION_DELETED)),
                    eq("session"), eq("sess-1"), any(), any())).thenReturn(List.of(keycloak));
            when(repository.findLinesBySessionPayload(eq(Set.of(ActivityTypes.USERS_SESSION_REVOKED, ActivityTypes.USERS_OFFLINE_SESSION_REVOKED)),
                    eq("sess-1"), any(), any())).thenReturn(List.of(users));
            when(repository.supersede(any(), any())).thenReturn(1);

            correlator.afterIngested(users, withSession);
            correlator.afterIngested(keycloak, anyDraft);

            verify(repository, times(2)).supersede(keycloak.getId(), users.getId());
        }

        @Test
        void aChangeMadeOutsideTheApplicationAndAnythingThatIsNotAUsersChangeIsNeverFused() {
            correlator.afterIngested(line("keycloak-admin", ActivityTypes.USERS_ADMIN_USER_UPDATED, new Actor(ActorKind.PERSON, null, "admin-id"), "user", USER_ID, at), anyDraft);
            correlator.afterIngested(line("keycloak-admin", ActivityTypes.USERS_ADMIN_OTHER, Actor.service("mto-users-svc", "svc"), "realm-resource", "realm", at), anyDraft);
            correlator.afterIngested(event(ActivityTypes.ACCESS_LOGIN, ActivityCategory.ACCESS, ActivitySeverity.INFO, "alice", null), anyDraft);

            verifyNoInteractions(repository);
        }
    }

    /** El filtro de IP de {@code GET /access}: un literal, y nunca una consulta al DNS. */
    @Nested
    class AccessQueries {

        @Test
        void anIpFilterIsAnIpv4OrIpv6Literal() {
            assertEquals(InetAddress.ofLiteral("10.0.0.7"), ActivityQueryServiceImpl.parseIp(" 10.0.0.7 "));
            assertEquals(InetAddress.ofLiteral("::1"), ActivityQueryServiceImpl.parseIp("::1"));
            assertEquals(InetAddress.ofLiteral("10.0.0.7"), ActivityQueryServiceImpl.parseIp("::ffff:10.0.0.7"), "una IPv4 mapeada es esa IPv4");
            assertNull(ActivityQueryServiceImpl.parseIp(null));
            assertNull(ActivityQueryServiceImpl.parseIp("  "));
        }

        /**
         * Lo que la expresion deja pasar sin ser un literal (letras hexadecimales y puntos, un cuarteto
         * fuera de rango) es un 400 sin pasar por el DNS: getByName lo resolvia como un nombre.
         */
        @Test
        void anIpFilterThatIsNotALiteralIsRejectedWithoutAskingTheDns() {
            for (String notALiteral : List.of("dead.beef", "bad.cab", "999.1.1.1", "mto-gateway")) {
                ValidationException rejected = assertThrows(ValidationException.class, () -> ActivityQueryServiceImpl.parseIp(notALiteral),
                        notALiteral);
                assertEquals("ipAddress must be an IPv4 or IPv6 literal", rejected.getMessage());
                assertFalse(RecordingInetAddressResolverProvider.lookedUp(notALiteral), notALiteral + " no se resuelve");
            }
        }
    }
    /** Las DLQ para quien administra: los limites de una pasada, lo que cuenta de ella y el broker apagado. */
    @Nested
    class DeadLetters {

        private final DeadLetterQueues queues = mock(DeadLetterQueues.class);
        private final InboxMessageRepository inbox = mock(InboxMessageRepository.class);
        private final CurrentUserService currentUser = mock(CurrentUserService.class);
        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        private static final Instant NOW = Instant.parse("2026-11-12T22:15:00Z");
        private final DeadLetterQueueDepth depth = new DeadLetterQueueDepth("maintenance", "mto.notification.maintenance.queue",
                "mto.notification.maintenance.queue.dlq", 3L);

        private DeadLetterAdminServiceImpl service(DeadLetterQueues available) {
            @SuppressWarnings("unchecked") ObjectProvider<DeadLetterQueues> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(available);
            when(currentUser.getUsername()).thenReturn(Optional.of("ops.admin"));
            return new DeadLetterAdminServiceImpl(provider, inbox, currentUser, meters);
        }

        @Test
        void withTheBrokerSwitchedOffTheQueuesSaySoAndNothingIsReadFromThem() {
            DeadLetterAdminServiceImpl off = service(null);

            assertEquals(new DeadLetterQueuesResponse(false, List.of()), off.queues(), "apagado no es un fallo: se dice");
            ConflictException peek = assertThrows(ConflictException.class, () -> off.peek("maintenance", null));
            assertEquals("Source", peek.getAggregate(), "409 SRC-409");
            assertTrue(peek.getMessage().contains("app.rabbitmq.enabled=false"), peek.getMessage());
            assertThrows(ConflictException.class, () -> off.reprocess("maintenance", 5));

            when(queues.depths()).thenReturn(List.of(depth));
            assertEquals(new DeadLetterQueuesResponse(true, List.of(depth)), service(queues).queues());
        }

        @Test
        void aPeekSaysWhatTheInboxKnowsOfEveryMessageAndABatchIsBounded() {
            DeadLetter failedInInbox = deadLetter("op-1", "mto-maintenance", null);
            DeadLetter neverRecorded = deadLetter("op-2", "mto-maintenance", "it would be rejected because its signature does not match");
            DeadLetter withoutIdentifier = deadLetter(null, null, "no identifier");
            when(queues.depth("maintenance")).thenReturn(depth);
            when(queues.peek("maintenance", DeadLetterAdminServiceImpl.DEFAULT_BATCH)).thenReturn(List.of(failedInInbox, neverRecorded, withoutIdentifier));
            InboxMessage row = mock(InboxMessage.class);
            when(row.getStatus()).thenReturn(InboxMessageStatus.FAILED);
            when(row.getProcessingAttempts()).thenReturn(4);
            when(row.getFailedAt()).thenReturn(NOW);
            when(row.getFailureReason()).thenReturn("java.lang.IllegalStateException: boom");
            when(inbox.findByMessageIdAndSourceService("op-1", "mto-maintenance")).thenReturn(Optional.of(row));
            when(inbox.findByMessageIdAndSourceService("op-2", "mto-maintenance")).thenReturn(Optional.empty());

            DeadLetterPeekResponse peek = service(queues).peek("maintenance", null);

            assertEquals("maintenance", peek.source());
            assertEquals("mto.notification.maintenance.queue.dlq", peek.deadLetterQueue());
            assertEquals(3, peek.messages());
            assertEquals(new DeadLetterPeekResponse.InboxRecord(InboxMessageStatus.FAILED, 4, NOW, "java.lang.IllegalStateException: boom"),
                    peek.peeked().get(0).inbox(), "el adaptador fallo: el motivo esta en el inbox");
            assertNull(peek.peeked().get(1).inbox(), "lo paro la firma: nunca llego al inbox");
            assertNull(peek.peeked().get(2).inbox());
            assertEquals(failedInInbox, peek.peeked().get(0).message());

            DeadLetterAdminServiceImpl service = service(queues);
            for (Integer outOfRange : List.of(0, -1, DeadLetterAdminServiceImpl.MAX_BATCH + 1)) {
                assertThrows(ValidationException.class, () -> service.peek("maintenance", outOfRange), "max=" + outOfRange);
                assertThrows(ValidationException.class, () -> service.reprocess("maintenance", outOfRange), "max=" + outOfRange);
            }
            verify(queues, never()).reprocess(any(), anyInt(), any());
        }

        @Test
        void aReprocessCountsWhatHappenedToEveryMessageAndWhatIsLeft() {
            when(queues.reprocess("maintenance", 5, DeadLetterAdminServiceImpl.TIME_BUDGET)).thenReturn(new DeadLetterReprocessing(List.of(
                    new ReprocessedDeadLetter("op-1", "MAINTENANCE_ORDER_CREATED", "mto.maintenance.order.created", ReprocessedDeadLetter.Outcome.PROCESSED, null),
                    new ReprocessedDeadLetter("op-2", "MAINTENANCE_ORDER_CREATED", "mto.maintenance.order.created", ReprocessedDeadLetter.Outcome.FAILED, "still broken"),
                    new ReprocessedDeadLetter("op-3", "MAINTENANCE_ORDER_CREATED", "mto.maintenance.order.created", ReprocessedDeadLetter.Outcome.DUPLICATE, null),
                    new ReprocessedDeadLetter("op-4", "MAINTENANCE_ORDER_CREATED", "mto.maintenance.order.created", ReprocessedDeadLetter.Outcome.PROCESSED, null)),
                    DeadLetterReprocessing.StoppedBy.EMPTY));
            when(queues.depth("maintenance")).thenReturn(new DeadLetterQueueDepth("maintenance", "mto.notification.maintenance.queue",
                    "mto.notification.maintenance.queue.dlq", 1L));

            DeadLetterReprocessResponse response = service(queues).reprocess("maintenance", 5);

            assertEquals(5, response.requested());
            assertEquals(4, response.fetched());
            assertEquals(2, response.processed());
            assertEquals(1, response.duplicates());
            assertEquals(1, response.failed());
            assertEquals(1L, response.remaining(), "el que volvio a fallar sigue en la DLQ");
            assertEquals(DeadLetterReprocessing.StoppedBy.EMPTY, response.stoppedBy());
            assertEquals("still broken", response.results().get(1).reason());
            assertEquals(2.0, meters.counter(DeadLetterAdminServiceImpl.REPROCESSED_METER, "source", "maintenance", "result", "processed").count());
            assertEquals(1.0, meters.counter(DeadLetterAdminServiceImpl.REPROCESSED_METER, "source", "maintenance", "result", "duplicate").count());
            assertEquals(1.0, meters.counter(DeadLetterAdminServiceImpl.REPROCESSED_METER, "source", "maintenance", "result", "failed").count());
        }

        private DeadLetter deadLetter(String messageId, String sourceService, String problem) {
            return new DeadLetter(messageId, sourceService, "MAINTENANCE_ORDER_CREATED", "order", "42", "mto.maintenance.exchange",
                    "mto.maintenance.order.created", "rejected", 1L, NOW, 512, problem);
        }
    }
}
