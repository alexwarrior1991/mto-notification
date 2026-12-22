# 01 · Arquitectura

## Stack

Java 25, Spring Boot 4.2, Spring Data JPA, Flyway, PostgreSQL, MapStruct, Lombok, Spring AMQP,
Spring Security (OAuth2 resource server + OAuth2 client para la cuenta de servicio saliente),
Spring `RestClient` + Spring Cloud CircuitBreaker (Resilience4j), springdoc,
Micrometer/OpenTelemetry, Testcontainers.

## Capas

```
com.alejandro.mtonotification
├── domain.model            tipos de evento, actor, audiencias, borrador, reglas, lista blanca, huellas (sin Spring, sin JPA)
├── application
│   ├── dto.<recurso>       records de peticion/respuesta con Bean Validation
│   ├── dto.common          PageResponse, PageMetadataResponse
│   ├── dto.error           ApiErrorResponse, ValidationError
│   ├── service             interfaces publicas
│   ├── service.impl        implementaciones package-private: inbox, adaptadores, ingesta, detectores,
│   │                       rafagas, reglas (YAML + SpEL), factoria, despachador, lector de Keycloak, purga
│   ├── mapper              MapStruct, entidad -> respuesta solo
│   └── exception           excepciones de negocio que traduce GlobalExceptionHandler
├── infrastructure
│   ├── persistence.entity | .repository | .specification
│   ├── web                 NotificationApiPaths, controladores, web.exception
│   ├── messaging.rabbitmq  consumidor por fuente sobre SourceEventConsumer, comando del inbox
│   ├── keycloak            RestKeycloakEventsClient y RestKeycloakDirectoryClient sobre RestClient
│   └── mail                EmailChannel
└── configuration           security, web (correlacion), auditoria JPA, OpenAPI, rabbitmq (fuentes),
                            messaging (firma), keycloak (cliente, sondeo), notification (properties),
                            mail, scheduling (rafagas, entregas, retencion)
```

Reglas que mantienen honestas las capas:

- Los controladores hablan con interfaces de servicio y devuelven DTO; las entidades nunca cruzan
  la API.
- Los repositorios con SQL nativo condicional (el inbox, el registro, las ráfagas, los throttles,
  las entregas, la marca de agua) son el único sitio donde se decide una idempotencia o una
  carrera, y siempre dentro de la sentencia que escribe.
- Lo que llega de fuera (un evento, una respuesta de Keycloak) pasa por una lista blanca antes de
  convertirse en una línea del registro.

## Integraciones

| Dirección | Par | Mecanismo |
|---|---|---|
| Entrante | `mto-configuration` (fase 2a); `mto-maintenance`, `mto-stock`, `mto-users` después; `mto-field` desde su fase 5; `mto-resources` desde su fase 4 | RabbitMQ, una cola propia por fuente con DLX/DLQ → inbox idempotente |
| Saliente | Keycloak (Admin API) | REST con la cuenta de servicio `mto-notification-svc`, circuito `keycloak`, marca de agua |
| Saliente | SMTP (Mailpit en local) | Correo para lo urgente |
| Entrante | `mto-gateway` / backoffice | JWT del realm `mto` con audiencia `mto-notification-api` |

## Transversal

- **Seguridad**: `SecurityConfiguration` asigna un permiso a cada recurso bajo
  `/api/v1/notifications/**` y deniega lo demás.
- **Errores**: `GlobalExceptionHandler` → `ApiErrorResponse` con un `errorCode` estable
  (`BusinessErrorCodeResolver`).
- **Correlación**: `CorrelationIdFilter` reutiliza o genera `X-Correlation-Id`, lo pone en el MDC y
  en cada error.
- **Auditoría**: `created_by`/`updated_by` a través de `AuditActorResolver`
  (`system` para los procesos de fondo, `unknown` para una petición sin usuario).
- **Ciclos rotos a propósito**: la factoría de notificaciones pide el despacho tras el commit a
  través de un `ObjectProvider<DeliveryDispatcher>` (el despachador ingiere eventos, que pasan por
  las reglas, que crean notificaciones), y el detector de rachas recibe el ingestor con `@Lazy`.
- **Hilos**: `spring.threads.virtual.enabled` (`SPRING_THREADS_VIRTUAL_ENABLED`, `true`) pone en hilos
  virtuales Tomcat, los `@Scheduled` y los consumidores de RabbitMQ. Los `@Scheduled` (el lector, el
  cierre de ráfagas, el despachador y la purga) corren en un pool de `spring.task.scheduling.pool.size`
  (`SPRING_TASK_SCHEDULING_POOL_SIZE`, 4) de `SchedulingConfiguration`, de hilos virtuales con la
  bandera y de plataforma sin ella, para que ninguno espere a otro: el planificador de Boot con hilos
  virtuales corre todas las tareas `fixedDelay` en un solo hilo, así que un Keycloak o un SMTP lentos
  paraban el cierre de ráfagas y los reintentos del correo. Cada tarea sigue sin solaparse consigo
  misma. El circuito `keycloak`
  hace cada llamada en un hilo virtual propio (`KeycloakCircuitBreakerExecutorConfiguration`), porque
  el executor de Resilience4j es un pool de plataforma que la bandera no toca. El límite real pasa a
  ser el pool de conexiones, a la vista en `DATABASE_POOL_MAX_SIZE` (10). El despacho inmediato
  (`delivery-dispatch`) sigue siendo un solo hilo a propósito: funde las peticiones seguidas.
- **Plazos**: nada espera más de lo que el gateway espera por la petición entera (15 s).
  - *Una conexión del pool*: `spring.datasource.hikari.connection-timeout`
    (`DATABASE_POOL_CONNECTION_TIMEOUT`, 10000 ms; Hikari espera 30 s por defecto). Agotado, o con la
    base caída, la respuesta es 503 `APP-503` con `Retry-After: 1` (`GlobalExceptionHandler`:
    `CannotCreateTransactionException` y `DataAccessResourceFailureException`), no un 500.
  - *La conexión con el broker*: `spring.rabbitmq.connection-timeout`
    (`SPRING_RABBITMQ_CONNECTION_TIMEOUT`, 5 s; el cliente de RabbitMQ espera 60 s por defecto a un host
    que no enruta). El saludo AMQP de un broker que acepta la conexión y no contesta ya lo corta el
    cliente a los 10 s. Lo esperan los contenedores de listeners al reconectar y el reproceso de una
    DLQ, nunca una petición de la bandeja.
  - *El token de la cuenta de servicio*: el cliente de token por defecto de Spring Security no tiene
    plazo, y a un Keycloak que acepta la conexión y no contesta solo lo cortaba el `TimeLimiter` del
    circuito, a sus 15 s. `KeycloakHttpClients` (el mismo de `mto-resources`) repite el `RestClient`
    por defecto —el formulario, la respuesta de token y el manejador de errores de OAuth2— con
    `app.keycloak.http.token-connect-timeout` (2 s) y `token-read-timeout` (5 s). El plazo vencido sale
    como `OAuth2AuthorizationException`, que el circuito cuenta como fallo y quien llama ve como
    `DirectoryUnavailableException`.
  - *El JWK Set*: `NimbusJwtDecoder` lo descarga con `app.keycloak.http.jwk-set-connect-timeout` (2 s)
    y `jwk-set-read-timeout` (3 s) en vez de sus 30 s y 30 s, con los mismos validadores y la misma
    carga perezosa. Un plazo a cero o negativo impide arrancar (`KeycloakHttpProperties`). No se sirve
    el JWK Set cacheado cuando Keycloak no contesta: Spring Security 7.1 no da una API limpia para
    ello (habría que montar a mano el `JWKSource` de Nimbus, con su cliente, su caché y su selección
    de algoritmos).
  - *El circuito `keycloak` no cuenta los 404*: «ese rol, ese cliente o ese usuario no existe» es una
    respuesta de Keycloak, no una caída (`ignoreExceptions(HttpClientErrorException.NotFound)`), así
    que ni suma fallos ni éxitos. Contándolos, unas audiencias que nombran un rol borrado abrían el
    circuito y paraban también al lector de eventos.
  - *Sin `lock_timeout` global*: las esperas en cerrojos de este servicio son cortas y queridas (dos
    entregas del mismo mensaje esperan en el índice único del inbox a que la primera termine; el
    despachador y la purga no esperan: `skip locked`), y un plazo global convertiría la segunda
    entrega de un mensaje en un fallo que va a la DLQ.
- **Trazas**: `spring-boot-starter-opentelemetry` hacia el colector de `mto-platform`, incluida la
  traza que llega en las cabeceras de RabbitMQ.
