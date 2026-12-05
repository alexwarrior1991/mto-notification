package com.alejandro.mtonotification.application.service.impl;

import com.alejandro.mtonotification.application.dto.messaging.SourceEnvelope;
import com.alejandro.mtonotification.application.dto.messaging.SourceEventContext;
import com.alejandro.mtonotification.application.service.ActivityIngestor;
import com.alejandro.mtonotification.application.service.ActivitySourceAdapter;
import com.alejandro.mtonotification.domain.model.ActivityCategory;
import com.alejandro.mtonotification.domain.model.ActivityEventDraft;
import com.alejandro.mtonotification.domain.model.ActivitySeverity;
import com.alejandro.mtonotification.domain.model.ActivityTypes;
import com.alejandro.mtonotification.domain.model.Subject;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Lo que mto-production cuenta de si mismo ({@code mto.production.<entidad>.<evento>},
 * {@code docs/06-messaging.md} de ese repositorio): un parte diario de un equipo de construccion enviado,
 * aprobado o rechazado, y una actividad que llega al 100 % en una via o en un paquete de ejecucion, con quien
 * lo hizo y la correlacion de la peticion. El tipo sale del nombre del evento; el sujeto es el parte por su
 * codigo, o el hito por su actividad y donde se alcanzo.
 *
 * <p>Del {@code values} se guarda todo, como con los demas productores: ya lo publica por lista blanca y sin
 * secretos, y el saneador del registro vuelve a pasarlo.</p>
 *
 * <p>La gravedad es la del hecho: un parte rechazado es {@code WARNING} (el equipo tiene que corregirlo); lo
 * demas es {@code INFO}. La regla decide a quien avisar.</p>
 */
@Service
@RequiredArgsConstructor
class ProductionSourceAdapter implements ActivitySourceAdapter {

    static final String SOURCE_ID = "production";
    static final String DEFAULT_ORIGIN = "mto-production";
    static final String MILESTONE = "milestone";
    static final String TRACK = "TRACK";

    private static final Logger LOGGER = LoggerFactory.getLogger(ProductionSourceAdapter.class);

    private final ActivityIngestor activityIngestor;

    @Override
    public String sourceId() {
        return SOURCE_ID;
    }

    @Override
    public void handle(SourceEnvelope envelope, SourceEventContext context) {
        DomainEventReader event = DomainEventReader.read(envelope, "Production");
        String type = event.type(ActivityCategory.PRODUCTION);
        if (!ActivityTypes.isKnown(type)) {
            LOGGER.warn("Production event without a rule in the catalogue, recorded anyway: {}", type);
        }
        PayloadReader values = event.values();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("entityName", event.entityName());
        payload.put("eventName", event.eventName());
        values.all().forEach((key, value) -> {
            if (value != null) {
                payload.put(key, value);
            }
        });

        activityIngestor.ingest(ActivityEventDraft.builder()
                .source(event.origin(DEFAULT_ORIGIN), event.sourceEventId())
                .type(type)
                .severity(ActivityTypes.PRODUCTION_DAILY_REPORT_REJECTED.equals(type) ? ActivitySeverity.WARNING : ActivitySeverity.INFO)
                .occurredAt(event.occurredAt())
                .actor(event.actor())
                .subject(Subject.of(event.entityName(), event.entityId(), label(event.entityName(), values)))
                .correlationId(event.correlationId())
                .payload(payload)
                .build());
    }

    /**
     * El parte por su codigo. El hito, por su actividad y donde se alcanzo: {@code FOUNDATION_CONCRETE via 52} o
     * {@code CONTACT_WIRE_STRINGING EP 5}.
     */
    static String label(String entityName, PayloadReader values) {
        if (!MILESTONE.equals(entityName)) {
            return values.string("code");
        }
        Object activity = values.all().get("activity");
        String code = activity instanceof Map<?, ?> map && map.get("code") != null ? String.valueOf(map.get("code")) : null;
        Object where = TRACK.equals(values.string("scope")) ? values.all().get("trackId") : values.all().get("executionPackageId");
        if (code == null || where == null) {
            return code;
        }
        return code + (TRACK.equals(values.string("scope")) ? " via " : " EP ") + where;
    }
}
