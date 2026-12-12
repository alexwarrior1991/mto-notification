# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Proyecto

`mto-notification`: registro de actividad y notificaciones del dominio `MTO` (infraestructura
ferroviaria de catenaria). Una API **Spring Boot 4 / Java 25** que guarda, normalizado y
append-only, todo lo importante que pasa en el dominio (qué fue, quién, cuándo, desde qué servicio y
sobre qué entidad) y que, con unas reglas, decide qué merece un aviso, a quién (un usuario, un rol
de cliente o un perfil; más adelante un equipo o una zona para `mto-field`) y por qué canal (la
bandeja de la aplicación, con leídas y no leídas por persona, y el correo para lo urgente; más
adelante push). `README.md` es la referencia funcional y operativa; `docs/` va numerado y en orden
de lectura; `keycloak/README.md` explica el lado del realm.

⚠️ `mto-configuration`, `mto-stock`, `mto-maintenance`, `mto-users`, `mto-gateway` y
`mto-backoffice` son **repos hermanos independientes**. La infraestructura local (PostgreSQL,
RabbitMQ, Keycloak, Mailpit, el colector de trazas) la levanta `mto-platform`, cuyo
`keycloak/apply-partials.sh` aplica `keycloak/mto-notification-partial-import.json` **la primera**
(los perfiles de los demás nombran sus roles), concede a `mto-notification-svc` sus roles de
`realm-management` y activa los eventos del realm. `compose.yaml` aquí trae **solo la aplicación**.

Documentación en castellano, código en inglés, commits en castellano.

## Comandos

```bash
./mvnw compile
./mvnw test                                          # sin Docker: los tests con Postgres se saltan
./mvnw verify                                        # + KeycloakAuthorizationIT y KeycloakEventsIT (Keycloak 26.1 en Testcontainers; se saltan sin Docker)
./mvnw test -Dtest=ApiAuthorizationRulesTest         # una clase
TEST_DATABASE_URL=jdbc:postgresql://localhost:5432/mto_notification_test \
TEST_DATABASE_USERNAME=... TEST_DATABASE_PASSWORD=... ./mvnw verify   # sin Docker, con un Postgres a mano
./mvnw spring-boot:run                               # perfil dev: puerto 8086, Swagger abierto
```

Entorno local: `cd ../mto-platform && docker compose --profile all up -d && ./keycloak/apply-partials.sh`.
Hilos virtuales activos (`SPRING_THREADS_VIRTUAL_ENABLED`): el límite es el pool de conexiones
(`DATABASE_POOL_MAX_SIZE`, 10; una petición espera una conexión `DATABASE_POOL_CONNECTION_TIMEOUT`,
10000 ms, bajo los 15 s del gateway, y después es 503 `APP-503`), el circuito `keycloak` llama en un hilo virtual
(`KeycloakCircuitBreakerExecutorConfiguration`) y los `@Scheduled` corren en un pool de 4
(`SchedulingConfiguration`, `SPRING_TASK_SCHEDULING_POOL_SIZE`), virtuales o no, porque el
planificador de Boot con hilos virtuales corre todos los `fixedDelay` en un solo hilo y se esperarían.
Perfiles `dev` (por defecto), `test`, `prod`. Puerto **8086** (`dev`); el contenedor escucha en 8080
y `mto-platform` lo publica en 8086. Detrás del gateway el prefijo público es `/api/notifications`.

- Flyway corre al arrancar sobre `src/main/resources/db/migration`; Hibernate es `ddl-auto: validate`
  en todos los perfiles, así que un cambio de esquema es siempre una migración nueva.
- Swagger UI: `http://localhost:8086/swagger-ui.html` (`dev`); OpenAPI JSON: `/v3/api-docs`.

## Arquitectura

Las mismas tres capas que `mto-maintenance` bajo `com.alejandro.mtonotification`:

- `domain/model` — reglas sin framework: `ActivityTypes` (el catálogo de tipos; una regla que
  nombre uno que no existe impide arrancar), `ActivityCategory` (se deriva del tipo),
  `ActivityEventDraft` (el borrador que se ingiere: valida, descarta la IP fuera de `ACCESS` y pasa
  el payload por `PayloadSanitizer`), `Actor`, `Subject`, `Audience`/`AudienceKind`
  (`KIND:clave`), `DeliveryChannels`, `NotificationRule` + `EventTypeMatcher`, `Fingerprints`.
- `application` — `dto` (un paquete por recurso; `common/PageResponse`, `error/ApiErrorResponse`,
  `messaging/SourceEnvelope`, `keycloak/*`), `service` + `service/impl` (impls package-private tras
  interfaces públicas), `mapper` (MapStruct, **entidad → respuesta solo**), `exception`.
  Las piezas de `service/impl`, en el orden en que pasa un evento: `SourceEventConsumer` (RabbitMQ)
  o `KeycloakEventsPollerImpl` → `InboxMessageServiceImpl` (`IdempotentSourceEventProcessor`) →
  `DispatchingSourceEventHandler` → un `ActivitySourceAdapter` por fuente de RabbitMQ
  (`MasterDataSourceAdapter`, `ConfigurationSourceAdapter`, `UsersSourceAdapter`,
  `MaintenanceSourceAdapter`, `StockSourceAdapter`, `FieldSourceAdapter`, `ResourcesSourceAdapter`,
  `ProductionSourceAdapter`; los de Keycloak,
  `KeycloakLoginEventAdapter` y `KeycloakAdminEventAdapter`, los llama el lector) →
  `ActivityIngestorImpl` (`insert ... on conflict do nothing`; si insertó: `RuleEngineImpl` y los
  `DerivedEventDetector`, hoy `FailedLoginStreakDetector` y `UsersChangeCorrelator`) →
  `NotificationFactoryImpl` (notificación, audiencias y una
  entrega `AUDIENCE` por canal que empuja) → `DeliveryDispatcherImpl` (fuera de transacción:
  reclama, expande con `KeycloakDirectoryAudienceResolver`, envía por el `DeliveryChannel`, marca
  a través de `DeliveryRelayServiceImpl`). Aparte: `BurstAggregatorImpl` (ráfagas y su cierre),
  `YamlRuleRepository` + `RuleExpressionEvaluator` (SpEL de solo lectura), `ThrottleGateImpl`,
  `SourceCursorServiceImpl`, `InboxQueryServiceImpl`, `ActivityQueryServiceImpl`,
  `AdminServiceImpl`, `DeadLetterAdminServiceImpl` (las DLQ para quien administra, sobre el puerto
  `DeadLetterQueues`), `RetentionPurgeImpl`.
- `infrastructure` — `persistence` (JPA, repositorios con SQL nativo condicional, specifications),
  `web` (`NotificationApiPaths`, controladores, `GlobalExceptionHandler`), `messaging/rabbitmq`
  (`SourceEventConsumer`, un `@RabbitListener` por fuente; `RabbitDeadLetterQueues`, mirar y reprocesar
  las DLQ), `keycloak` (`RestKeycloakEventsClient`,
  `RestKeycloakDirectoryClient` sobre `RestClient`, circuito `keycloak`), `mail` (`EmailChannel`).
- `configuration` — `security` (resource server de Keycloak, las mismas piezas que los hermanos;
  `CurrentUserService.getAudienceKeys()` da las claves de la bandeja), `web` (`CorrelationIdFilter`),
  auditoría JPA, OpenAPI, `rabbitmq` (`SourceRabbitProperties`: una fuente por clave;
  `ConsumerQueueProperties`: las colas de todas y sus DLQ, `classic` por defecto o `quorum` con
  `app.rabbitmq.queues.type`, como en OpenShift, con `x-delivery-limit` 5; con `classic` se declaran
  exactamente como antes, porque el broker rechaza un argumento nuevo en una cola que ya existe),
  `messaging` (firma), `keycloak` (`KeycloakProperties`, el cliente con la cuenta de servicio, el
  sondeo), `notification` (`NotificationProperties`), `mail`, `scheduling` (ráfagas, entregas,
  retención, y `SchedulingConfiguration`, el pool en el que corren).

### Seguridad

`SecurityConfiguration` es la de los hermanos (`KeycloakJwtAuthenticationConverter`: roles de
cliente de `mto-notification-api` → `ROLE_X` y `ROLE_CLIENT_X`, roles de realm **solo**
`ROLE_REALM_X`; `JwtAudienceValidator`; `CurrentUserService`; 401/403 por el advice), pero aquí el
permiso lo decide el **recurso**, no el verbo, y ninguno implica a otro (`ApiAuthorizationRulesTest`):

| Ruta bajo `/api/v1/notifications` | Rol |
|---|---|
| `/inbox/**` (todos los verbos: leer y marcar son el estado propio) | `notification-inbox` |
| `GET`/`HEAD /activity/**` | `notification-activity-read` |
| `GET`/`HEAD /access/**` (usuario e IP: permiso aparte) | `notification-access-read` |
| `/admin/**` | `notification-admin` |
| cualquier otra cosa bajo la API | **denegada**: un recurso nuevo declara su permiso o no existe |

Un rol nuevo va a `SecurityRoles` **y** a `keycloak/mto-notification-partial-import.json` (y a
`mto-platform/keycloak/mto-ops-cross-service.json` si es un `ops-*`).

### Errores y paginación

`ApiErrorResponse(timestamp, status, error, message, path, method, errorCode, correlationId,
validationErrors[{field, message}])`, el mismo de `mto-maintenance`, que el backoffice ya lee.
Códigos comunes `REQ-VALIDATION`, `REQ-400`, `REQ-415`, `REQ-405`, `AUTH-401`, `AUTH-403`,
`HTTP-404`, `APP-409`, `APP-500`; propios por agregado (`NTF-404`, `ACT-404`, `DLV-404`...) en
`BusinessErrorCodeResolver`. Paginación `PageResponse<T>{content, page{number, size, totalElements,
totalPages, first, last}}` vía `PageMapper`; un `sort` desconocido es 400 `REQ-400`.

### Reglas que no se rompen

- **Nunca contraseñas, tokens ni secretos** en el registro: los detalles de Keycloak pasan por la
  lista blanca de `KeycloakLoginEventAdapter`, la representación de un evento de administración se
  descarta salvo los nombres de rol, y `PayloadSanitizer` tira cualquier clave que huela a
  credencial a cualquier profundidad. El JSON crudo solo vive en el inbox (7 días).
- **Los accesos (`ACCESS`) nunca salen por `/activity`**: tienen su endpoint y su permiso, y la IP
  solo vive en esa categoría (`CHECK` del esquema y el borrador).
- **La idempotencia es de la base**, no del código: el inbox por `(message_id, source_service)`, el
  registro por `(source_service, source_event_id)`, las ráfagas por el índice único parcial de las
  abiertas, las entregas por audiencia y por destinatario, los frenos por `(rule_key, dimension_key)`
  y el arrendamiento del lector por recuento de filas; nunca leer-y-escribir. Un derivado lleva una
  clave calculable (`streak:<dimensión>:<valor>:<inicio de ventana>`, `burst:<id>`) para que dos
  instancias o dos pasadas no lo dupliquen.
- **A quién le toca se resuelve al leer, con el token** (`USER:`, `USER_ID:` por el `sub`,
  `PROFILE:` por cada rol de realm, `CLIENT_ROLE:` por cada rol de cliente); nada se expande al
  crear. «Marcar todas» va hasta la más reciente visible, no hasta ahora; el recibo gana a la marca.
  `USER_ID` existe porque `mto-users` no siempre sabe el nombre del usuario objetivo (roles,
  perfiles, sesiones) y un adaptador no puede preguntarlo a Keycloak: corre dentro de la
  transacción del inbox.
- **Los eventos propios de un servicio son `DomainEvent`** (`entityName`, `entityId`, `eventName`,
  `values`) y el tipo de la línea sale de ahí (`<categoría>.<entityName>.<eventName>`), como la
  clave de enrutado; `users.admin.*` es de Keycloak y un productor que lo use va a la DLQ. Los
  ejemplos que cada productor versiona (`docs/messaging/examples/` de `mto-configuration`,
  `mto-users`, `mto-maintenance`, `mto-stock`, `mto-field`, `mto-resources` y `mto-production`) están copiados en
  `src/test/resources/contracts/<productor>/` y son lo que `BusinessLayerTest` y
  `MessagingLayerTest` hacen pasar por los adaptadores: un cambio de contrato se copia aquí en el
  mismo cambio. `MaintenanceSourceAdapter`, `StockSourceAdapter`, `FieldSourceAdapter` y
  `ResourcesSourceAdapter` guardan el
  `values` entero (el productor ya lo publica por lista blanca y sin secretos) y ponen la gravedad
  por el hecho (urgente, crítico, inseguro, un desalojo ordenado, un equipo que no lo acusa a tiempo
  o que dice que no → `CRITICAL`; bajo mínimo, una reserva tocada por alguien distinto de quien la
  creó, un ajuste negativo, una posesión cerrada a la fuerza, una baja de personal, equipo, vehículo o
  instrumento, un vehículo que deja de estar disponible, una cualificación, un documento de vehículo o
  una calibración a punto de caducar → `WARNING`; caducados → `CRITICAL`); lo que `mto-resources`
  republica (`republished: true`) no se registra; las reglas leen
  `payload.type`, `payload.to`, `payload.assignedUser`, `payload.stockErrorCode`,
  `payload.createdBy`, `payload.direction`, `payload.accepted`, `payload.allClear`,
  `payload.teamLeaderUsername`, `payload.leader?.username`, `payload.availabilityChanged`,
  `payload.username`, `payload.personId`, `payload.vehicleId`, `payload.daysLeft`... y
  las variables `maintenance-service-account` y `large-adjustment-threshold`. Una audiencia
  repetida en una regla se funde en una: una caducidad avisa una vez a la persona aunque sea el jefe.
- **`mto-production` cuenta el avance de la obra** (`ProductionSourceAdapter`, categoría `PRODUCTION`, `V6`):
  un parte diario enviado, aprobado o rechazado, y una actividad que llega al 100 % en una vía o en un
  paquete. Guarda el `values` entero; un parte rechazado es `WARNING` y lo demás `INFO`. Sus reglas leen
  `payload.team?.code`, `payload.leader?.username`, `payload.rejectionReason`, `payload.scope`,
  `payload.activity?.name`, `payload.trackId` y `payload.executionPackageId`: el enviado avisa a
  `mto-production-manager`, el rechazado al jefe de su equipo, y el aprobado a nadie.
- **Un cambio hecho desde `mto-users` se registra una vez con nombre**: su evento (con la persona)
  y el de administración de Keycloak del mismo cambio (con `mto-users-svc`) se funden marcando el
  de Keycloak con `superseded_by` (`UsersChangeCorrelator`, ventana
  `app.notification.users.correlation-window`, cualquier orden de llegada, actualización
  condicional). El de Keycloak con actor `PERSON` (consola, `kcadm`) nunca se funde: es el «cambio
  fuera de la aplicación» que sí avisa. Las consultas esconden lo fundido salvo `includeSuperseded`.
- **Las reglas se validan al arrancar** (`YamlRuleRepository`): clave repetida, tipo fuera de
  `ActivityTypes`, audiencia o canal desconocidos impiden arrancar. Una regla que falla al
  evaluarse se salta y se registra; las demás siguen. Un tipo nuevo va a `ActivityTypes` antes que
  a una regla.
- **Lo que recibe `mto-maintenance-manager` lo recibe `mto-position-chief-maintenance`**, el perfil de
  puesto del jefe de mantenimiento (de `mto-platform`; los siete `mto-position-*` llevan
  `notification-inbox`), **y lo que recibe `mto-production-manager`, `mto-position-chief-construction`**,
  el del jefe de construcción: una regla que nombre a uno nombra al otro, con la misma condición
  (`RulesConfigurationTest`). Ningún otro puesto es audiencia por su perfil: trabajan por EP, y eso
  espera a las audiencias por equipo o zona (`docs/06-messaging.md`, *Las reglas de esta fase*).
- **Una entrega se envía solo con su reclamo vigente.** El testigo del reclamo es el `next_attempt_at`
  de la fila `IN_PROGRESS`. Un lote se reclama entero y se trabaja de una en una, con dos despachadores
  por instancia (el planificado y el inmediato) y los de las demás: justo antes de expandir o enviar
  cada entrega se renueva su reclamo condicionado al testigo (`DeliveryRelayService.renewClaim`; 0 filas
  o no poder saberlo = no es suya, no se envía), y el resultado (`markSent`, `reschedule`, `settle`) se
  escribe con la misma condición. Una enviada que no se pudo marcar nunca se reprograma. Una escritura
  nueva sobre una entrega reclamada lleva el testigo en su `where` (`docs/02-domain-model.md`, *Entrega*;
  `NotificationInboxDataJpaTest`, `BusinessLayerTest`).
- **Nada espera a Keycloak sin plazo, y un 404 no es una caída.** El token de la cuenta de servicio y
  el JWK Set se piden con los plazos de `app.keycloak.http.*` (`KeycloakHttpProperties`,
  `KeycloakHttpClients`, las mismas clases que `mto-resources`): `setRestClient` sustituye el cliente de
  token entero, así que lleva los dos conversores y el manejador de errores de OAuth2 del de por
  defecto. El circuito `keycloak` ignora `HttpClientErrorException.NotFound` (un rol, un cliente o un
  usuario que no existe es una respuesta); lo demás, también el plazo del token, cuenta
  (`KeycloakEventsClientTest`, `SecurityLayerTest`).
- **Todo el HTTP hacia Keycloak corre fuera de transacción** (el lector: arrendamiento → HTTP →
  una transacción por evento → avance de la marca; el despachador: reclamar → resolver → enviar →
  marcar). Keycloak caído solo retrasa el correo y deja la marca donde estaba.
- **El lector de Keycloak no se salta ningún evento, haya los que haya** (`KeycloakEventsPollerImpl`,
  `docs/06-messaging.md`). La Admin API solo pagina del más nuevo al más antiguo (ni orden
  ascendente ni fecha con hora: `KeycloakEventsIT` lo comprueba), así que lo que no cabe en un tramo
  (`page-size` × `max-pages-per-poll`) **no se procesa empezando por arriba**: se busca la marca por
  bisección y se lee por tramos desde el más antiguo. La marca solo sube sobre un prefijo ya
  procesado, y lo que se relee incluye su milisegundo. Una frontera de página dentro de un
  milisegundo se vuelve a pedir entera (Keycloak ordena solo por `time`). Una pasada larga renueva su
  arrendamiento (`SourceCursorService.advance`) y para si ya no es suyo.
- **Un evento de Keycloak que falla no para a los demás ni se pierde**: queda `FAILED` en el inbox con
  su JSON y su motivo, la marca pasa, y se reintenta **desde el inbox** con espera doblada y un tope
  de intentos (`app.keycloak.events.retry.*`); una relectura por el solape no lo toca. Solo paran la
  pasada, con la marca antes del evento, Keycloak caído (`DirectoryUnavailableException`) y no poder
  ni apuntar el fallo (la base caída). Los `FAILED` se purgan con su retención
  (`retention.inbox-failed`) y se cuentan en `mto_notification_keycloak_events_total{result}`.
- **Una DLQ se reprocesa por la misma puerta, sin republicar y sin girar** (`/admin/dead-letters`,
  `RabbitDeadLetterQueues`, `docs/06-messaging.md`, *Las DLQ*). Los mensajes se sacan con `basic.get`
  sin confirmar y pasan por `SourceEventConsumer` (la firma otra vez, el inbox, el adaptador): se
  confirma solo lo que el inbox aplicó o ya tenía aplicado, y lo que falla vuelve a la DLQ con un
  único `nack` al terminar la pasada, nunca antes (volvería a salir el primero) y nunca un `nack` de
  algo ya confirmado (cierra el canal). Una fuente, `max` mensajes y 10 s por llamada; nada lo repite
  solo. Ni `DeadLetterAdminServiceImpl` ni `RabbitDeadLetterQueues` son transaccionales: el broker
  nunca se toca con una transacción de la base abierta. Mirar no devuelve el cuerpo.
- **Lo que corre solo se apaga en los tests** (`application-test.yml`: lector, despachador, cierre
  de ráfagas, purga, correo) y cada test enciende lo que prueba llamándolo. `MtoNotificationApplicationTests`
  y `KeycloakEventsIT` ponen esas properties a mano porque corren con el perfil por defecto.
- **El registro y los accesos se listan por `seq,desc` si no se pide otro orden**, y un filtro de texto
  sobre el registro compara lo que su índice guarda (`docs/03-database.md`, `V5`): `type` y
  `subject_type` están siempre en minúsculas y se comparan con la columna tal cual; el usuario, con
  `lower(actor_username)`. Un `lower(columna)` nuevo en un filtro sin su índice de expresión es
  recorrer el registro entero.
- **El `X-Correlation-Id`** lo pone `CorrelationIdFilter` en el MDC y en cada error; es la referencia
  que ata una línea del registro a la petición que la causó.

## Tests

Una clase por capa; se añaden métodos, no clases: `DomainModelTest`, `RulesConfigurationTest` (el
YAML real carga; una regla rota impide arrancar), `BusinessLayerTest` (motor, ingesta, detector de
rachas, datos maestros, los trabajos de configuración, las acciones de `mto-users` y los eventos de
`mto-maintenance`, de `mto-stock`, de `mto-field`, de `mto-resources` y de `mto-production` con los ejemplos de `src/test/resources/contracts`,
las reglas de mantenimiento, de almacén, de campo y de recursos enviadas pasando por el motor real, el correlador, adaptadores y lector
de Keycloak, despachador y resolutor, el filtro de IP de los accesos, que nunca consulta el DNS, y las DLQ de la
administración: sus límites, sus recuentos y el broker apagado;
con dobles), `MessagingLayerTest` (el JSON literal de `mto-configuration`
y los ejemplos de cada productor, consumidor, inbox, firma y topología de las ocho fuentes con
`ApplicationContextRunner`; y las DLQ sobre un `Channel` simulado: qué se confirma, qué se devuelve
y en qué orden), `KeycloakEventsClientTest` (`MockRestServiceServer`; el circuito real ante los 404 y los 500, y el token con plazo contra un Keycloak mudo y uno que contesta OAuth2),
`MailLayerTest` (GreenMail), `MapperLayerTest`, `DtoValidationTest`, `JpaEntityModelTest`,
`RestControllerLayerTest` (`@WebMvcTest` de los cuatro controladores con la cadena real y
`jwt()`), `GlobalExceptionHandlerTest`, `SecurityLayerTest`, `ApiAuthorizationRulesTest`
(controladores sonda), `ApiDocsExposureTest`, `CorrelationIdFilterTest`,
`OpenApiDocumentationConfigurationTest`; contra PostgreSQL, `InboxMessageRepositoryDataJpaTest`,
`ActivityRegistryDataJpaTest` (idempotencia, `CHECK`s, rachas, la fusión del evento de Keycloak con
el de `mto-users` en los dos órdenes, ráfagas con su cierre en carrera y la de un trabajo que pasa de los diez minutos sin partirse, frenos, arrendamiento y su renovación, los fallidos del inbox a los que les toca reintento, purga (también la de los `FAILED`), las líneas de campo y de recursos guardadas, consultadas y purgadas con su categoría, cada enumerado de Java con los valores de su tipo de PostgreSQL, y el índice parcial de `superseded_by` (`V4`: una clave ajena hacia una tabla que se purga lleva su índice, o cada fila borrada recorre la tabla entera), y los filtros de texto del registro con el índice que usa cada uno (`V5`: `type` y `subject_type`, siempre en minúsculas, se comparan directos; el usuario, con `lower(actor_username)`, la expresión de su índice)) y `NotificationInboxDataJpaTest` (factoría, bandeja, recibos, marca, el contador de la campana, que cuenta ids sin cargar notificaciones,
entregas), los tres `@DataJpaTest` que recogen los servicios package-private con una
`@TestConfiguration` anidada y `@ComponentScan` por nombre; `MtoNotificationApplicationTests`
(contexto completo contra un PostgreSQL real, sin mocks: cada servicio nuevo añade aquí su bean;
y los hilos virtuales con su pool, los `@Scheduled` que corren a la vez con hilos virtuales y sin
ellos, y el circuito `keycloak` llamando en uno);
y en `verify`, `KeycloakAuthorizationIT` y `KeycloakEventsIT` (Keycloak 26.1 en Testcontainers con
`src/test/resources/keycloak/mto-notification-test-realm.json`, la misma forma que `keycloak/`,
con la cuenta de servicio, copiado en el contenedor como `mto-realm.json` porque `DirImportProvider`
saca el nombre del realm del nombre del fichero y, con otro, la cuenta de servicio muere con
«Session not bound to a realm»; el segundo activa los eventos del realm por la Admin API al
arrancar, como `apply-partials.sh`, hace un acceso, tres fallos y un cambio desde la consola y
comprueba el registro, la racha, los avisos y que la segunda pasada no repite nada). `support/RecordingInetAddressResolverProvider` (registrado en
`META-INF/services`) apunta cada nombre que resuelve la JVM de los tests y delega en el de la JDK.
`support/PostgreSQLTestContainer` levanta `postgres:17-alpine` o usa
`TEST_DATABASE_URL/USERNAME/PASSWORD`; sin ninguna de las dos cosas la clase se omite, no falla.
**Cada clase con PostgreSQL trabaja en su propio esquema** (`test_<clase>`,
`registerPostgreSQLProperties(registry, LaClase.class)`), que se borra y se vuelve a crear al arrancar
su contexto y que Flyway migra entero: estos tests cuentan con las tablas vacías (la purga, las marcas
del lector, el reclamo de entregas y los recuentos por fuente son de la tabla entera), y
`KeycloakEventsIT` confirma lo que escribe, así que con un esquema compartido y una base fija la
segunda ejecución fallaba. El orden de las clases no importa y `./mvnw verify` se repite sobre la
misma base; solo se borran esquemas `test_*` que migró Flyway (uno con ese nombre que no lo sea para
el test sin tocarlo), nunca `public`. Una consulta de catálogo en un test filtra por `current_schema()`.
