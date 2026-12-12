# 06 · Mensajería y fuentes

## Las fuentes

| Fuente | Transporte | Estado |
|---|---|---|
| Datos maestros de `mto-configuration` | `mto.master-data.exchange`, `mto.master-data.#` → cola propia `mto.notification.master-data.queue` | Fase 2a |
| Accesos y administración de Keycloak | Admin API, sondeo cada 20 s con marca de agua | Fase 2a |
| Trabajos de `mto-configuration` (`job.finished`) | `mto.configuration.exchange`, `mto.configuration.#` → `mto.notification.configuration.queue` | Fase 2d |
| `mto-users` | `mto.users.exchange`, `mto.users.#` → `mto.notification.users.queue` | Fase 2d |
| `mto-maintenance` | `mto.maintenance.exchange`, `mto.maintenance.#` → `mto.notification.maintenance.queue` | Fase 3b |
| `mto-stock` | `mto.stock.exchange`, `mto.stock.#` → `mto.notification.stock.queue` | Fase 4b |
| `mto-field` | `mto.field.exchange`, `mto.field.#` → `mto.notification.field.queue` | Fase 5 de `mto-field` |
| `mto-resources` | `mto.resources.exchange`, `mto.resources.#` → `mto.notification.resources.queue` | Fase 4 de `mto-resources` |

Cada cola lleva su DLX/DLQ (`<cola>.dlx`, `<cola>.dlq`), como las de `mto-stock` y
`mto-maintenance`, y este servicio es su dueño; el exchange se declara en los dos lados con los
mismos argumentos porque es el contrato del productor. Las fuentes se configuran en
`app.rabbitmq.sources.<fuente>.*` y cada una tiene su `listener-enabled`; `app.rabbitmq.enabled=false`
arranca sin broker. La firma se comprueba sobre los bytes recibidos antes de nada
(`app.messaging.signature.mode`: `DISABLED`, `OPTIONAL`, `REQUIRED`; el secreto es el mismo que en
`mto-configuration`).

**Clásicas o quorum.** `app.rabbitmq.queues.type` (`ConsumerQueueProperties`) lo dice para las ocho
colas y sus DLQ a la vez: `classic` por defecto y en local (un solo nodo), `quorum` donde RabbitMQ
corre en clúster, como en OpenShift (`APP_RABBITMQ_QUEUES_TYPE=quorum`), para que una cola sobreviva a
la caída de un nodo. Con `classic` cada cola se declara exactamente como antes, sin `x-queue-type`:
añadirle el argumento a una cola que ya existe sería otra declaración y el broker la rechazaría. Una
cola quorum lleva `x-delivery-limit` (`app.rabbitmq.queues.delivery-limit`, 5): aquí nada rechazado se
reencola (los reintentos ocurren dentro de una entrega y luego el mensaje va a la DLQ), así que el
contador del broker solo sube cuando un mensaje vuelve sin ack porque el consumidor murió o perdió la
conexión; cinco deja pasar un par de reinicios normales y para el mensaje que tumba al consumidor cada
vez. Las DLQ son quorum también, sin límite. Cambiar el tipo de una cola que ya existe exige borrarla
antes (parar el consumidor, dejar que se vacíe, borrarla y volver a desplegar).

## El sobre

El de `mto-configuration` (`README_MESSAGING.md` de ese repositorio): `operationId`, `referenceId`,
`origin`, `creationDate`, `eventType`, `data{entityName, entityId, operation, values}`,
`messageHash`, con las cabeceras `messageSignature`, `messageSignatureAlgorithm`, `sequenceNumber`
y `traceparent`. Los productores nuevos añaden dos claves, `actor{id, username, kind}` y
`correlationId`; `SourceEnvelope` ya las lee y las tolera ausentes. Solo se añaden claves: el
contrato es de cada productor y este servicio lee lo que reconoce e ignora lo demás. Los eventos
propios de un servicio (`mto.configuration.exchange`, `mto.users.exchange`,
`mto.maintenance.exchange`, `mto.stock.exchange`, `mto.field.exchange`, `mto.resources.exchange`) llevan `data` en la forma `DomainEvent` (`entityName`, `entityId`,
`eventName`, `values`), y el tipo de la línea sale de ahí: `<categoría>.<entityName>.<eventName>`,
igual que la clave de enrutado. Un mensaje sin
`data`, sin `entityName`, sin `eventName` (los eventos propios) o con una operación que no es
`CREATED`/`UPDATED`/`DELETED` (los datos maestros) va a la DLQ. Los ejemplos que cada productor
versiona en su repositorio (`docs/messaging/examples/`) están copiados tal cual en
`src/test/resources/contracts/<productor>/` y son lo que los tests hacen pasar por los adaptadores.

## Inbox y reparto

`SourceEventConsumer` → `IdempotentSourceEventProcessor` → `InboxMessageService` →
`DispatchingSourceEventHandler` → el `ActivitySourceAdapter` de la fuente (`sourceId()`; dos con el
mismo id impiden arrancar). Idempotencia por `(message_id, source_service)` con el mismo
`inbox_message` que sus hermanos: `message_id` es el `operationId` del sobre (o el `message_id`
AMQP) y, para un evento de Keycloak, su huella SHA-256. El adaptador corre dentro de la transacción
del inbox; un fallo transitorio deja el mensaje `FAILED` con su motivo y lo devuelve al broker, uno
permanente (`UnprocessableSourceEventException`) lo manda a la DLQ. Lo que hay en una DLQ se mira y
se vuelve a procesar desde la administración ([*Las DLQ*](#las-dlq-mirar-y-reprocesar)).

### Datos maestros

`MasterDataSourceAdapter` decide entre línea directa y ráfaga: las bajas de vía, estación, perfil,
seccionador y aislador y el alta de un paquete de ejecución son una línea cada una
(`configuration.<entidad>.<operación>`, `WARNING` la baja), y lo demás entra en `activity_burst`
por `origen|entidad|operación|actor|correlationId`. Con el `correlationId = jobId` de la fase 2b,
una importación entera es **una** línea con `eventCount`, también la de perfiles, que dura más de
diez minutos: la ráfaga de un trabajo solo se cierra cuando deja de recibir eventos (30 s), con un
tope de 4 h (`app.notification.burst.correlated-max-window`), y el corte a los 10 min
(`max-window`) queda para las que no traen `correlationId`. Las reglas: una ráfaga de 50 o más avisa
a `mto-maintenance-manager` y `mto-ops`; una baja de infraestructura, además por correo; un
paquete nuevo, a mantenimiento y almacén. El punto de acceso a la vía (`track-access-point`, `V28` de
`mto-configuration`, la novena entidad del canal) se registra como las demás, por ráfaga, también su
baja: lo consume `mto-resources`, y aquí no tiene regla propia.

### Trabajos de `mto-configuration`

`ConfigurationSourceAdapter` escucha `mto.configuration.#`. Hoy llega un evento, `job.finished`
(`README_ASYNC_JOBS.md` §12 y `README_MESSAGING.md` §2.6 de ese repositorio): una línea
`configuration.job.finished` por trabajo, con `jobId`, `type`, `status`, `createdBy`, las fechas,
los recuentos (`totalItems`, `processedItems`, `successfulItems`, `failedItems`), `fileName`,
`trackId` y `mapperType` en el payload (el detalle de errores por elemento no viaja: para eso está
el trabajo, al que el aviso enlaza). `occurredAt` es `finishedAt`; el sujeto, `job`/`jobId` con el
tipo como etiqueta; `WARNING` si acabó `FAILED` o `COMPLETED_WITH_ERRORS`. El actor es quien lo
lanzó (el sobre lo trae; si no, `createdBy`), y la correlación es el propio `jobId`, la misma con la
que los datos maestros de esa importación forman **una** ráfaga. Un evento de ese exchange que este
servicio aún no conoce se registra igualmente con su tipo y sin valores.

### `mto-users`

`UsersSourceAdapter` escucha `mto.users.#` (`README.md` de `mto-users`, *Eventos hacia
mto-notification*): una línea por acción administrativa, con la persona que la hizo, y el tipo
sale del nombre del evento: `users.user.created/updated/enabled/disabled/deleted`,
`users.user.password-reset`, `users.user.actions-email-sent`, `users.session.revoked/all-revoked`,
`users.offline-session.revoked/all-revoked`, `users.credential.deleted`,
`users.client-roles.added/removed`, `users.profile.assigned/removed` (`users.admin.*` es de los
eventos de Keycloak y un mensaje que lo use va a la DLQ). El sujeto es siempre el usuario objetivo
(`user`/`targetUserId`, con `targetUsername` de etiqueta cuando `mto-users` lo sabe: en roles,
perfiles y sesiones no lo sabe, y por eso las reglas avisan a la persona afectada por su id,
`USER_ID`). Del `values` se guardan `enabled`, `requiredActions`, `fields`, `temporary`,
`actions`, `clientId`, `client`, `roles`, `profile`, `session`, `sessions` y `type`;
`temporaryCredential` se guarda como `temporaryAccess` y el id de una credencial retirada no se
guarda, porque el saneador del registro tira cualquier clave que suene a credencial. Bajas,
desactivaciones, contraseñas, credenciales y sesiones son `WARNING`.

### `mto-maintenance`

`MaintenanceSourceAdapter` escucha `mto.maintenance.#` (`docs/06-messaging.md` de `mto-maintenance`,
*Published events*): lo que ese servicio publica desde su outbox, con la persona que lo hizo y el
`X-Correlation-Id` de la petición (o el id del mensaje de datos maestros que la provocó), y el
tipo sale del nombre del evento: `maintenance.order.created/status-changed/reassigned`,
`maintenance.defect.created/status-changed`, `maintenance.inspection.created/item-failed/defect-created/corrective-order-created`,
`maintenance.shift.started/closed/cancelled`, `maintenance.material.rejected/failed/in-doubt`,
`maintenance.asset.disabled` y `maintenance.preventive.due-soon`. El sujeto es la entidad con su
código de etiqueta (`order`/`MO-000123`, `defect`/`DEF-000045`, `inspection`, `shift`, `asset`; la
línea de material, por su orden y su material; los preventivos, por su fecha). Del `values` se
guarda todo: es el contrato del productor, que ya lo publica por lista blanca y rechaza cualquier
clave que huela a secreto, y el saneador del registro vuelve a pasarlo, así que una clave nueva
allí no exige nada aquí. La gravedad es la del hecho: una orden urgente, un defecto crítico y una
inspección insegura son `CRITICAL`; un defecto grave, una inspección con defecto mayor, un punto
en `DEFECT`, una orden cancelada, un turno cancelado (la posesión que no se hizo, o que se dejó a
medias), un material que el almacén rechaza o no contesta, un activo desactivado y unos
preventivos ya vencidos son `WARNING`. El aviso diario de preventivos llega con
actor `SYSTEM` y sin correlación, y su `operationId` sale de la fecha: el segundo del mismo día es
un duplicado en el inbox. Un evento de ese exchange que este servicio aún no conoce se registra
igualmente con su tipo y sus valores.

### `mto-stock`

`StockSourceAdapter` escucha `mto.stock.#` (`docs/06-messaging.md` de `mto-stock`, *Published
events*): los cuatro eventos de su outbox, con la persona que lo hizo (o la cuenta de servicio de
`mto-maintenance`, `service-account-mto-maintenance-svc`, que reserva y libera material en el
almacén) y la correlación de la petición. `stock.material.below-minimum` es el disponible total de
un material (la suma de sus almacenes) que acaba de cruzar por debajo de su mínimo, solo al cruzar;
`stock.reservation.cancelled` y `stock.reservation.released` llevan `createdBy`, quien creó la
reserva; `stock.adjustment.registered` lleva la dirección del ajuste y lo que escribió el operario.
El sujeto es el material por su código, la reserva por su material y su proyecto, el ajuste por su
material; del `values` se guarda todo, con las mismas claves de material, almacén y proyecto en los
cuatro eventos. La gravedad: un material bajo mínimo, una reserva tocada por alguien distinto de
quien la creó (`createdBy` frente al actor del sobre) y un ajuste negativo son `WARNING`; lo demás,
`INFO`. Las entradas, las salidas, las transferencias y las reservas consumidas no publican:
`mto-maintenance` ya cuenta lo que consume. Un evento de ese exchange que este servicio aún no
conoce se registra igualmente.

### `mto-field`

`FieldSourceAdapter` escucha `mto.field.#` (`docs/06-messaging.md` de `mto-field`, *Published
events*): lo que la consola en directo de una posesión de vía nocturna publica desde su outbox, los
seis eventos de un solo agregado, `possession`: `field.possession.opened` y `closed`,
`evacuation-issued` (el responsable ordena el desalojo de la vía), `evacuation-acknowledged` (un
equipo acusa, con `accepted` y, si dice que no, su `reason`), `evacuation-unacknowledged` (el
vigilante de `mto-field`: un desalojo con equipos sin acusar pasado el plazo, una sola vez por
orden, con `pendingTeams` y `overdueSeconds`) y `clear-of-track` (un equipo sale de la vía, con
`earthingRemoved` y `allClear`). El actor es el del token de la llamada gRPC: quien abre, cierra y
ordena es el responsable; quien acusa o sale de la vía, el técnico del dispositivo; el vigilante no
tiene persona detrás (`SYSTEM`). La correlación es el código de la posesión (`PO-000012`), que
agrupa la noche entera, como un trabajo de `mto-configuration` agrupa sus eventos bajo su `jobId`.
El sujeto es siempre la posesión por su id, con su código de etiqueta y, en lo que hace un equipo,
el código del equipo detrás (`PO-000012 EQ-NORTE`). Del `values` se guarda todo, con lo común de la
posesión en cada evento (`code`, `status`, `shiftDate`, `endsAt`, `teamCodes`, `shifts` con el id
de cada turno de `mto-maintenance`, que es a lo que enlazan las reglas). La gravedad: un desalojo
ordenado, un equipo que no acusa a tiempo y un acuse que dice que no son `CRITICAL`; una posesión
cerrada a la fuerza con equipos aún en la vía es `WARNING`; lo demás, `INFO`. Los mensajes del
responsable a los equipos, los cambios de ventana, los `EventResult` y las tareas que empiezan y
acaban no se publican: de las tareas ya cuenta `mto-maintenance`, y lo demás es del canal en
directo. Un evento de ese exchange que este servicio aún no conoce se registra igualmente.

### `mto-production`

`ProductionSourceAdapter` escucha `mto.production.#` (`docs/06-messaging.md` de `mto-production`): un parte
diario de un equipo de construcción `submitted`, `approved` o `rejected` (`daily-report`), y una actividad
que llega al 100 % en una vía o en un paquete de ejecución (`milestone.reached`, que el productor publica una
sola vez por hito), con la categoría `PRODUCTION` (`V6`). El actor es el del token de la petición y la
correlación, su `X-Correlation-Id`. El sujeto es el parte por su id, con su código (`PR-000042`), o el hito por
su clave, con su actividad y dónde se alcanzó (`FOUNDATION_CONCRETE via 52`, `CONTACT_WIRE_STRINGING EP 5`).
Del `values` se guarda todo. Un parte rechazado es `WARNING`; lo demás, `INFO`.

Sus reglas (donde dice `mto-production-manager` léase también `mto-position-chief-construction`, el jefe de
construcción): `production-report-submitted` (a `mto-production-manager`, que lo aprueba o lo rechaza),
`production-report-rejected` (al jefe del equipo, `USER:` con `payload.leader?.username`: ha vuelto a
borrador) y `production-milestone-reached-track` y `-package` (a `mto-production-manager`, con el enlace a la vía o al panel:
dos reglas y no una con el enlace calculado, para que cada enlace sea una ruta comprobable).
Un parte aprobado se registra y no avisa a nadie. Los enlaces son rutas de las dos aplicaciones web:
`/produccion/partes/{id}`, `/produccion/vias/{trackId}` y `/produccion`.

### `mto-resources`

`ResourcesSourceAdapter` escucha `mto.resources.#` (`docs/06-messaging.md` de `mto-resources`,
*Published events*): el alta, el cambio y la baja (`created`, `updated`, `deactivated`) de una
`person`, de un `team`, de un `vehicle` y de un `instrument` (fase 4, bloque C), con la categoría
`RESOURCES` (`V3`). El actor es el del token de la petición y la correlación, su `X-Correlation-Id`.
El sujeto es la persona, el equipo, el vehículo o el instrumento por su id, con su código y su nombre
de etiqueta (`PER-000003 Yossi Cohen`, `A Team A`, `RR-07 Unimog 7`, `VD-03 Voltage detector 25 kV`).
Del `values` se guarda todo (nunca trae el teléfono): el de un equipo lleva su `leader`, su
`supervisor`, su `chiefSupervisor` y sus `members`, cada uno con su `username`, que es lo que leen las
reglas; el de un vehículo, su `type` (con `requiredDriverQualification`), su `operationalStatus`,
`available`, `availabilityChanged`, sus `documents` y cuándo no está disponible (`unavailable`, las
reparaciones que lo inmovilizan); el de una persona, sus `qualifications` y cuándo no está (`unavailable`,
los periodos de sus ausencias, sin la clase: `mto-resources` no la publica); el de un
instrumento, su `kind`, su `serialNumber` y su calibración (`calibratedOn`, `calibrationExpiresOn`).
Lo que trae `republished: true` no se registra: es lo que `POST /actuator/republish` de
`mto-resources` vuelve a contar para poner al día a un consumidor, y nada ha cambiado.

Además, las caducidades que cuenta el vigilante diario de `mto-resources` (`ExpiryWatchService`), sin
persona detrás (actor `SYSTEM`, sin correlación) y una sola vez por fecha de caducidad (su
`operationId` sale de la fila y de esa fecha): a punto de caducar (`expiring`, cuando faltan 30 días o
menos) y ya caducado (`expired`, desde el día siguiente).

| Evento | Sujeto (etiqueta) | Lo que leen las reglas |
|---|---|---|
| `qualification.expiring`, `qualification.expired` | la fila de la cualificación de la persona (`PER-000010 Eli Katz · RAIL-DRIVER`) | `personId`, `personCode`, `fullName`, `username`, `qualificationCode`, `qualificationName`, `expiresOn`, `daysLeft`, `teamCode` y `leader` (el jefe de su equipo con su `username`, o nada si ella es el jefe) |
| `vehicle-document.expiring`, `vehicle-document.expired` | el documento (`RR-07 · ROAD_INSPECTION`) | `vehicleId`, `vehicleCode`, `vehicleName`, `kind`, `reference`, `expiresOn`, `daysLeft` |
| `calibration.expiring`, `calibration.expired` | el instrumento, por su id (`VD-03 Voltage detector 25 kV`) | `instrumentId`, `code`, `name`, `kind`, `serialNumber`, `calibrationExpiresOn`, `daysLeft` |

`daysLeft` es negativo en una caducada. La gravedad: una baja (también la de un instrumento), un
vehículo que ese cambio deja sin disponibilidad (`availabilityChanged` y `available == false`) y lo
que está a punto de caducar son `WARNING`; lo caducado es `CRITICAL`, porque ya no entra en ningún
turno de mantenimiento; lo demás, `INFO`. Un evento de ese exchange que este servicio aún no
conoce se registra igualmente.

### El correlador de usuarios

Un cambio hecho desde `mto-users` llega dos veces: por su evento, con la persona, y por el evento de
administración de Keycloak, con la cuenta de servicio `mto-users-svc`. `UsersChangeCorrelator` es
un `DerivedEventDetector`: tras ingerir cada línea `USERS`, busca su pareja —mismo usuario objetivo
(o misma sesión: Keycloak nombra la sesión y `mto-users` la lleva en `payload.session`), acción
equivalente y a menos de `app.notification.users.correlation-window` (2 min) una de otra— y marca
la de Keycloak con `superseded_by` apuntando a la de `mto-users`, **en cualquier orden de
llegada** (lo habitual es que la de `mto-users` llegue primero: el lector sondea cada 20 s). La
marca es una actualización condicional (`where superseded_by is null`), así que dos instancias no
se pisan. `GET /activity` esconde lo fundido salvo `includeSuperseded=true`. Un evento de Keycloak
con actor `PERSON` (la consola, `kcadm`) nunca se funde: es justo lo que la regla
`users-change-outside-application` enseña.

| Keycloak (`users.admin.*`) | `mto-users` |
|---|---|
| `user-created` | `users.user.created` |
| `user-updated` | `users.user.updated`, `users.user.enabled`, `users.user.disabled` |
| `user-deleted` | `users.user.deleted` |
| `password-reset` | `users.user.password-reset` |
| `actions-email-sent` | `users.user.actions-email-sent` |
| `logout` | `users.session.all-revoked` |
| `session-deleted` (sujeto `session`) | `users.session.revoked`, `users.offline-session.revoked` (por `payload.session`) |
| `consent-revoked` | `users.offline-session.all-revoked` (uno por cliente, todos fundidos) |
| `credential-deleted` | `users.credential.deleted` |
| `client-roles-added/removed` | `users.client-roles.added/removed` |
| `realm-roles-added/removed` | `users.profile.assigned/removed` |

## Las DLQ: mirar y reprocesar

Qué acaba en la DLQ de una fuente, y qué sabe el inbox de ello:

| Por qué | Cuándo va a la DLQ | En el inbox |
|---|---|---|
| La firma no casa (o no se puede comprobar con `REQUIRED`), el cuerpo no es el sobre, no trae `data` o no trae identificador | En la primera entrega, sin reintentos | Nada: no llegó a registrarse; el motivo está en el log |
| El adaptador dice que no lo entiende (`UnprocessableSourceEventException`: sin entidad, un tipo reservado como `users.admin.*`, una operación desconocida) | En la primera entrega | `FAILED` con el motivo |
| El adaptador o la base fallan (transitorio) | Tras los reintentos de la entrega (`spring.rabbitmq.listener.simple.retry`, 3) | `FAILED` con el motivo y sus intentos |
| El consumidor muere con el mensaje en vuelo `delivery-limit` veces (solo colas quorum) | Lo manda el broker (`deathReason: delivery_limit`) | Lo que hubiera: nada, `PROCESSING` o incluso `PROCESSED` |

Hasta ahora una DLQ solo se podía mirar y vaciar desde la consola del broker. `notification-admin`
tiene tres rutas ([`04-rest-api.md`](04-rest-api.md)): `GET /admin/dead-letters` (cuántos mensajes
guarda cada una), `GET /admin/dead-letters/{source}` (los primeros, sin sacarlos, con el motivo del
broker, lo que el inbox sabe de cada uno y, si no llegaría al inbox, por qué) y
`POST /admin/dead-letters/{source}/reprocess` (volver a pasarlos por el consumidor).

**Cómo reprocesa** (`RabbitDeadLetterQueues`). No republica nada a la cola de trabajo: este servicio
solo consume, sin confirms, y un mensaje movido entre colas se puede perder a medio camino. Saca los
mensajes de la DLQ con `basic.get` **sin confirmarlos**, en un canal propio, y pasa cada uno por el
`SourceEventConsumer` de su fuente, el mismo de la escucha, con el mismo convertidor:

- **La puerta es la misma.** La firma se vuelve a comprobar sobre los bytes (el descarte no toca ni el
  cuerpo ni las cabeceras del emisor): el mensaje que murió por su firma vuelve a morir por ella, y
  solo entra cuando el secreto de los dos lados casa. Después, el identificador, el inbox y el
  adaptador.
- **Idempotente.** Decide el inbox, por `(message_id, source_service)`: uno que estaba `FAILED` (o que
  nunca se registró, o cuya fila ya se purgó) se aplica y sale `PROCESSED`; uno que ya estaba aplicado
  sale `DUPLICATE` sin ejecutar nada. En los dos casos se confirma y deja la DLQ. Detrás del inbox,
  el registro sigue teniendo su `(source_service, source_event_id)`.
- **Nada gira.** Un mensaje sin confirmar no se vuelve a entregar en ese canal, así que una pasada ve
  cada mensaje una sola vez; el que falla otra vez queda `FAILED` y vuelve a la DLQ **al terminar la
  pasada** (un solo `nack` de lo pendiente), no antes, porque devolverlo en el momento lo pondría otra
  vez el primero. Nada lo reintenta solo: la siguiente pasada es otra llamada de quien administra.
- **Nada se pierde.** Se confirma un mensaje solo después de que el inbox lo haya aplicado y su
  transacción haya terminado. Si el proceso muere a mitad, el broker devuelve a la DLQ lo no
  confirmado, y el que ya se aplicó sale la próxima vez como `DUPLICATE`.
- **Acotado.** Una fuente por llamada, `max` mensajes (20; como mucho 100) y 10 s por pasada, por debajo
  de lo que el gateway espera a un servicio; lo que no entra ni se saca de la cola (`stoppedBy`).
- **Sin transacción abierta.** Hablar con el broker no retiene ninguna conexión de la base: la del
  inbox empieza y termina dentro de cada mensaje, y lo que el inbox sabe de un mensaje mirado se lee
  con el canal ya cerrado.

Mirar es lo mismo sin procesar: saca, describe y lo devuelve todo. No enseña el cuerpo (el JSON crudo
solo vive en el inbox, y un mensaje descartado por su firma puede traer cualquier cosa); para un
`FAILED`, `inbox.failureReason` dice por qué. El inbox guarda el exchange, la clave de enrutado y la
cola **originales**, que se leen de `x-death`, no los del DLX.

Lo que hay que saber al operarlo:

- Solo se alcanza **la cabeza** de la cola: `max` mensajes desde el más antiguo. Si los primeros son
  veneno, se sube `max` (hasta 100) para llegar a los de detrás; lo que no va a entrar nunca se borra
  desde la consola del broker, que aquí no se ofrece.
- No depende de que la escucha de la fuente esté encendida (`listener-enabled`) y no compite con ella:
  nadie más consume una DLQ. Dos pasadas a la vez sobre la misma DLQ se reparten los mensajes.
- En una DLQ **quorum**, cada vez que un mensaje vuelve a la cola (mirarlo, o reprocesarlo y que falle)
  cuenta como una entrega para el broker. Las DLQ se declaran sin `x-delivery-limit`; en RabbitMQ 4.4
  un mensaje mirado más de treinta veces seguía en su sitio, pero si el broker tiene una política con
  `delivery-limit` que alcance a las DLQ, mirar muchas veces acabaría tirando el mensaje.
- Con `app.rabbitmq.enabled=false` la lista responde `enabled: false` y las otras dos, 409 `SRC-409`.
- Cada pasada deja una línea INFO con quién la pidió y sus recuentos, y cuenta en
  `mto_notification_dead_letters_reprocessed_total{source, result}` (`processed`, `duplicate`, `failed`).

## El lector de Keycloak

Lo que la Admin API de Keycloak 26.1 da y no da (comprobado contra uno real en `KeycloakEventsIT`):
`GET /events` y `GET /admin-events` devuelven los eventos siempre por `time` descendente, paginados
con `first`/`max` a cualquier profundidad (sin `max`, 100); **no hay orden ascendente** (`direction`
se ignora); `dateFrom`/`dateTo` solo admiten un día (`yyyy-MM-dd`; un instante es un 400); los eventos
no traen `id`, y varios pueden compartir milisegundo. Keycloak fecha cada evento al construirlo y lo
persiste al final de la petición. Por eso la marca se cruza paginando, y:

1. `KeycloakEventsPoller` reclama un arrendamiento por fuente en `source_cursor` (`KEYCLOAK_LOGIN`,
   `KEYCLOAK_ADMIN`; `lease-ttl` 2 min): una instancia a la vez. Una pasada larga lo renueva sola
   (y sube la marca a lo ya procesado) cada tercio del plazo y entre tramo y tramo; si al renovarlo
   ya es de otra instancia, para sin tocar nada.
2. Reintenta los fallidos del inbox a los que les toca (abajo).
3. Lee de lo más nuevo hacia atrás hasta cruzar `marca − overlap` (2 min); sin marca,
   `initial-lookback` (1 h). Lo anterior lo tiene Keycloak 7 días. Si cabe en un tramo
   (`page-size` × `max-pages-per-poll`, 5.000 eventos), lo procesa y la marca queda en el más nuevo.
4. **Si no cabe** (una ráfaga de accesos, una importación de usuarios, el lector parado un rato),
   nada de lo leído se procesa, porque son los más nuevos y procesarlos sería saltarse los de
   debajo. Busca a qué profundidad está la marca (por bisección, con peticiones de un evento: la
   lista está ordenada) y lee el tramo que queda justo encima de ella —el más antiguo— hacia atrás
   hasta cruzarla. La marca sube al más nuevo de ese tramo y se repite hasta alcanzar la cabeza o
   agotar `max-pass-duration` (1 min); la pasada siguiente sigue desde la marca. Leer hacia atrás
   mientras entran eventos por la cabeza solo repite eventos, nunca se salta ninguno, y lo repetido
   lo para el inbox. En memoria hay un tramo cada vez (más lo que haya en el solape).
5. Procesa cada tramo del más antiguo al más nuevo (una racha se detecta en el orden en que pasó):
   cada evento entra por el inbox con `message_id` = huella SHA-256 de sus campos (`time`, `type`,
   `realmId`, `clientId`, `userId`, `sessionId`, `ipAddress`, `error`, `details`), así que el
   solape no repite nada. La marca sube con cada evento atendido: es siempre un prefijo ya
   procesado, y como lo que se relee incluye el milisegundo de la marca, los eventos que lo
   comparten ni se pierden ni se duplican.
6. Keycloak ordena solo por `time`: dos eventos del mismo milisegundo pueden salir en otro orden en
   la consulta de la página siguiente, y uno no saldría en ninguna de las dos. Cuando la frontera
   entre dos páginas cae dentro de un milisegundo, ese milisegundo se vuelve a pedir entero en una
   sola respuesta.
7. Suelta el arrendamiento con la marca en lo procesado (nunca hacia atrás) y, si la pasada falló,
   guarda el error; más de diez intervalos sin una pasada buena registran
   `system.source.stalled`, una vez por fuente y hora. Se cuentan desde la última pasada buena o
   desde que esta instancia empezó a leer la fuente, lo que sea más reciente: al primer arranque de un
   stack el lector pregunta antes de que `apply-partials.sh` cree `mto-notification-svc`, y eso no es
   una fuente parada mientras no dure los diez intervalos.

### Un evento que falla

| Qué pasa | Qué hace el lector | La marca |
|---|---|---|
| El adaptador no entiende el evento, o la ingesta lanza (un evento envenenado, o un fallo pasajero de la base) | Lo deja `FAILED` en el inbox con su JSON y su motivo y sigue con los demás | Pasa: el evento ya está guardado y lo lleva el reintento |
| Keycloak deja de responder a mitad (la lista, o el cliente por el que pregunta el adaptador de administración) | Para la pasada con el error; ningún evento queda `FAILED` | Se queda en el último procesado; la pasada siguiente lo relee |
| Ni siquiera se puede apuntar el fallo (la base no responde) | Para la pasada con el error | Se queda antes de ese evento |

Un `FAILED` de Keycloak se reintenta **desde el JSON del inbox**, sin volver a pedirlo a Keycloak (que
lo caduca a los 7 días) y sin depender de la marca: al empezar cada pasada, con el arrendamiento, se
vuelven a aplicar los que ya esperaron (`retry.backoff`, 1 min tras el primer fallo y el doble tras
cada uno, hasta `retry.max-backoff`), hasta `retry.batch-size` por pasada. Con `retry.max-attempts`
(5) fallos queda `FAILED` para siempre: se ve en `GET /admin/sources`, cuenta en la métrica y se purga
a los 30 días (`app.notification.retention.inbox-failed`), como los `FAILED` de RabbitMQ, cuyo mensaje
está en su DLQ y se reprocesa desde ella (*Las DLQ*). Releerlo por el solape no cuenta como intento: un `FAILED` solo lo toca el reintento.

`mto_notification_keycloak_events_total{source, result}` (Prometheus) cuenta por fuente los eventos
`ingested`, los `failed` (un fallo que se va a reintentar), los `recovered` (un reintento que entró) y
los `terminal` (agotó sus intentos): un `terminal` que sube es un evento que no va a entrar solo.

Todo el HTTP corre fuera de transacción, con la cuenta de servicio `mto-notification-svc`
(`client_credentials`, `view-events`) y el circuito `keycloak`. El token se pide con plazo
(`app.keycloak.http.token-*`: 2 s de conexión, 5 s de respuesta) y un 404 no cuenta en el circuito
(`docs/01-architecture.md`, *Plazos*).

| Evento de Keycloak | Tipo | Notas |
|---|---|---|
| `LOGIN`, `LOGOUT` | `access.login`, `access.logout` | `INFO` |
| `LOGIN_ERROR`, `LOGOUT_ERROR` | `access.login.failed`, `access.logout.failed` | `WARNING`, con `error` y `username` |
| `UPDATE_PASSWORD`, `RESET_PASSWORD`, `SEND_RESET_PASSWORD` | `access.password.changed`, `.reset`, `.reset-requested` | |
| `UPDATE_TOTP`, `REMOVE_TOTP`, `UPDATE_CREDENTIAL`, `REMOVE_CREDENTIAL` | `access.totp.*`, `access.credential.*` | |
| `USER_DISABLED_BY_TEMPORARY_LOCKOUT`, `..._PERMANENT_LOCKOUT` | `access.lockout` | `CRITICAL`, `payload.permanent` |
| `IMPERSONATE`, `UPDATE_PROFILE`, `UPDATE_EMAIL`, `EXECUTE_ACTIONS`, `EXECUTE_ACTION_TOKEN` | `access.impersonation`, `.profile.updated`, `.email.updated`, `.actions.executed` | |
| `CLIENT_LOGIN`, `CODE_TO_TOKEN`, `REFRESH_TOKEN`, `INTROSPECT_TOKEN`, `USER_INFO_REQUEST`... | _(ignorados)_ | Ruido de máquina, tampoco activados en el realm |
| Cualquier otro | `access.other` | |

Los eventos de administración se clasifican por `operationType`, `resourceType` y `resourcePath`:
`users.admin.user-created/updated/deleted`, `password-reset`, `logout`, `session-deleted`,
`credential-deleted`, `client-roles-added/removed`, `realm-roles-added/removed`,
`consent-revoked`, `actions-email-sent`, `other`. `authDetails.clientId` trae el **id interno** del
cliente (un UUID), no su `clientId`: el adaptador lo resuelve en el directorio del realm
(`GET /clients/{id}`, recordado sin caducidad) y un cliente que no está en el realm (la consola de
`master`, `kcadm`) se queda con su UUID; `payload.authRealmId` dice de qué realm vino la
credencial. El actor es `SERVICE` cuando el cliente resuelto es `mto-users-svc`
(`app.keycloak.events.users-service-client-id`) y `PERSON` en cualquier otro caso; la regla
`users-change-outside-application` avisa de estos últimos (consola, `kcadm`) a `mto-users-admin` y
`mto-ops`, con freno de 5 min por actor.

## Las reglas de esta fase

**Los perfiles de puesto.** Los `mto-position-*` de `mto-platform`
(`keycloak/mto-positions-cross-service.json`) dicen qué puede hacer en todo el dominio quien ocupa un
puesto de la organización de `mto-resources`, y los siete llevan `notification-inbox`, así que tienen
bandeja. Como audiencia son un `PROFILE:` más (un rol de realm). El **jefe de mantenimiento**
(`mto-position-chief-maintenance`) recibe todo lo que reciben los responsables de mantenimiento: donde
la tabla dice `mto-maintenance-manager` léase también `mto-position-chief-maintenance`, con la misma
condición y los mismos canales. Su puesto es «todo el mantenimiento», con los mismos permisos de
`mto-maintenance-api` que ese perfil y sin límite de EP, y quien lo ocupa no lleva por fuerza el perfil
del servicio (los puestos listan sus roles uno a uno, sin anidar perfiles); sin esto no le llegaba
ningún aviso. Lo mismo el **jefe de construcción** (`mto-position-chief-construction`) con
`mto-production-manager`. `RulesConfigurationTest` exige que una regla que nombre a uno nombre al otro. Quien
tenga los dos perfiles recibe un solo aviso y un solo correo. Los demás puestos no son audiencia de
ninguna regla por su perfil: un supervisor, un jefe de equipo o un operario trabajan en los EP de sus
equipos, y avisar a `PROFILE:mto-position-supervisor` sería avisar a todos los supervisores de cada
posesión; les llega lo que va a su usuario (la orden asignada, su turno, su equipo, sus
cualificaciones) y lo demás espera a las audiencias por equipo o zona
([`05-development-roadmap.md`](05-development-roadmap.md), *Siguiente*).

| Regla | Dispara | A quién | Canales |
|---|---|---|---|
| `access-login-streak` | `access.login.streak` | `mto-users-admin`, `mto-ops` | bandeja, correo; freno 30 min por dimensión y valor |
| `access-lockout` | `access.lockout` | `mto-users-admin`, `mto-ops` | bandeja, correo |
| `access-impersonation` | `access.impersonation` | `mto-users-admin`, `mto-ops` | bandeja, correo |
| `access-password-reset` | `access.password.reset` | el propio usuario | bandeja |
| `configuration-large-burst` | `configuration.*` con `eventCount >= vars['large-burst-threshold']` (50) | `mto-maintenance-manager`, `mto-ops` | bandeja |
| `configuration-infrastructure-deleted` | bajas de vía, estación, perfil, seccionador, aislador | `mto-maintenance-manager` | bandeja, correo |
| `configuration-package-created` | `configuration.execution-package.created` | `mto-maintenance-manager`, `mto-warehouse-admin` | bandeja |
| `configuration-job-finished` | `configuration.job.finished` | quien lanzó el trabajo (`USER:#{payload.createdBy}`) | bandeja; `WARNING` si acabó `FAILED` o con errores |
| `users-user-created`, `users-user-disabled` | `users.user.created`, `users.user.disabled` | `mto-users-admin` | bandeja |
| `users-user-deleted` | `users.user.deleted` | `mto-users-admin` | bandeja, correo |
| `users-credential-deleted` | `users.credential.deleted` | `mto-users-admin` y la persona (`USER_ID`) | bandeja |
| `users-sessions-revoked` | las cuatro de sesiones | `mto-users-admin` | bandeja; freno 5 min por usuario objetivo («sacar a la persona» son tres llamadas y un aviso) |
| `users-profile-changed`, `users-client-roles-changed` | perfiles y roles de cliente | `mto-users-admin` y la persona (`USER_ID`) | bandeja |
| `users-password-reset` | `users.user.password-reset` | la persona (`USER_ID`) | bandeja |
| `users-change-outside-application` | `users.admin.*` con `payload.clientId != vars['users-service-client-id']` | `mto-users-admin`, `mto-ops` | bandeja, correo; freno 5 min por actor |
| `maintenance-order-urgent` | `maintenance.order.created` con `type == URGENT` | `mto-maintenance-manager` | bandeja, correo; `CRITICAL` |
| `maintenance-order-assigned` | `maintenance.order.status-changed` con `to == ASSIGNED`, y `maintenance.order.reassigned` | la persona asignada (`USER:#{payload.assignedUser}`) | bandeja |
| `maintenance-order-closed` | `maintenance.order.status-changed` con `to` `COMPLETED` o `CANCELLED` | `mto-maintenance-manager` | bandeja |
| `maintenance-defect-critical`, `maintenance-defect-high` | `maintenance.defect.created` con `severity` `CRITICAL` / `HIGH` | `mto-maintenance-manager` | bandeja y correo el crítico; bandeja el grave |
| `maintenance-inspection-unsafe`, `maintenance-inspection-defect` | `maintenance.inspection.created` con `result` `UNSAFE` / `MAJOR_DEFECT` o `MINOR_DEFECT` | `mto-maintenance-manager` | bandeja y correo la insegura; bandeja las otras |
| `maintenance-inspection-corrective-order` | `maintenance.inspection.corrective-order-created` | `mto-maintenance-manager` | bandeja |
| `maintenance-shift` | `maintenance.shift.started`, `maintenance.shift.closed`, `maintenance.shift.cancelled` | `mto-maintenance-manager` | bandeja; el cancelado, `WARNING` |
| `maintenance-shift-team-leader` | los mismos, con `teamLeaderUsername` (un turno con dotación de `mto-resources`) y hechos por otra persona | `USER:#{payload.teamLeaderUsername}`, el jefe del turno | bandeja |
| `maintenance-material-no-stock` | `maintenance.material.rejected` con `stockErrorCode == STK-001` | `mto-maintenance-manager`, `mto-warehouse-admin` | bandeja |
| `maintenance-material-rejected` | `maintenance.material.rejected` con otro código | `mto-maintenance-manager` | bandeja |
| `maintenance-material-stock-unavailable` | `maintenance.material.failed`, `maintenance.material.in-doubt` | `mto-maintenance-manager` | bandeja; freno 1 h por orden |
| `maintenance-asset-disabled` | `maintenance.asset.disabled` | `mto-maintenance-manager` | bandeja |
| `maintenance-preventive-due-soon` | `maintenance.preventive.due-soon` (uno al día) | `mto-maintenance-manager` | bandeja, correo |
| `stock-material-below-minimum` | `stock.material.below-minimum` | `mto-warehouse-admin` | bandeja, correo; freno 24 h por material |
| `stock-reservation-touched-by-someone-else` | `stock.reservation.cancelled` o `released` de una reserva creada por `service-account-mto-maintenance-svc` (`vars['maintenance-service-account']`) por alguien que no es esa cuenta | `mto-maintenance-manager` | bandeja, correo |
| `stock-large-negative-adjustment` | `stock.adjustment.registered` con `direction == NEGATIVE` y `quantity >= vars['large-adjustment-threshold']` (100) | `mto-warehouse-admin` | bandeja, correo |
| `field-possession-opened`, `field-possession-closed` | `field.possession.opened`, `field.possession.closed` (el título dice «a la fuerza» y la gravedad es la del hecho) | `mto-field-supervisor`, `mto-maintenance-manager` | bandeja |
| `field-evacuation-issued` | `field.possession.evacuation-issued` | `mto-field-supervisor`, `mto-maintenance-manager` | bandeja, correo; `CRITICAL` |
| `field-evacuation-refused` | `field.possession.evacuation-acknowledged` con `accepted == false` | `mto-field-supervisor`, `mto-maintenance-manager` | bandeja, correo; `CRITICAL`; enlaza al turno del equipo |
| `field-evacuation-complete` | `field.possession.evacuation-acknowledged` con `allAcknowledged` | `mto-field-supervisor` | bandeja |
| `field-evacuation-unacknowledged` | `field.possession.evacuation-unacknowledged` (el vigilante de `mto-field`, una vez por orden) | `mto-field-supervisor`, `mto-maintenance-manager` | bandeja, correo; `CRITICAL` |
| `field-all-clear` | `field.possession.clear-of-track` con `allClear` | `mto-field-supervisor`, `mto-maintenance-manager` | bandeja |
| `resources-team-changed` | `resources.team.updated`, `resources.team.deactivated` hechos por otra persona que el jefe | `USER:#{payload.leader?.username}`, el jefe del equipo | bandeja; enlaza a su unidad del organigrama |
| `resources-team-deactivated` | `resources.team.deactivated` | `mto-resources-manager`, `mto-resources-admin` y, si es de `MAINTENANCE`, `mto-maintenance-manager` | bandeja |
| `resources-vehicle-unavailable` | `resources.vehicle.updated` o `deactivated` con `availabilityChanged` y `available == false` | `mto-maintenance-manager`, `mto-resources-manager`, `mto-resources-admin` | bandeja; enlaza a la ficha del vehículo |
| `resources-qualification-expiring` | `resources.qualification.expiring` | la persona (`USER:#{payload.username}`), el jefe de su equipo (`USER:#{payload.leader?.username}`), `mto-resources-manager`, `mto-resources-admin` | bandeja; `WARNING`; enlaza a la ficha de la persona (`/recursos/personal/{personId}`) |
| `resources-qualification-expired` | `resources.qualification.expired` | los mismos | bandeja, correo; `CRITICAL`; la misma ficha |
| `resources-vehicle-document-expiring` | `resources.vehicle-document.expiring` | `mto-resources-manager`, `mto-resources-admin`, `mto-maintenance-manager` | bandeja; `WARNING`; enlaza a la ficha del vehículo (`/recursos/flota/{vehicleId}`) |
| `resources-vehicle-document-expired` | `resources.vehicle-document.expired` | los mismos | bandeja, correo; `CRITICAL`; la misma ficha |
| `resources-calibration-expiring` | `resources.calibration.expiring` | `mto-resources-manager`, `mto-resources-admin`, `mto-maintenance-manager` | bandeja; `WARNING`; enlaza a `/recursos/instrumentos` |
| `resources-calibration-expired` | `resources.calibration.expired` | los mismos | bandeja, correo; `CRITICAL`; la misma lista |
| `system-source-stalled`, `system-delivery-dead` | los eventos del propio servicio | `mto-ops` | bandeja, correo |

Registro sin aviso: `access.login`, `access.logout`, las ráfagas pequeñas, `users.user.updated`,
`users.user.enabled`, `users.user.actions-email-sent`, los eventos de administración de Keycloak
de un cambio hecho desde `mto-users` (fundidos con el de `mto-users`, que es el que avisa), y de
mantenimiento las transiciones ordinarias de una orden (planificar, iniciar), los defectos leves o
medios y sus transiciones, las inspecciones `OK`, un punto de checklist en `DEFECT` y el defecto
que genera una inspección (`maintenance.inspection.defect-created`: el propio defecto ya avisa), y
de almacén una reserva cancelada o liberada por quien la creó y un ajuste positivo o negativo por
debajo del umbral, y de recursos las altas, los cambios de una persona (también sus
cualificaciones), los de un vehículo que no cambian su disponibilidad (también sus documentos) y el
alta, el cambio y la baja de un instrumento: lo que avisa es lo que caduca.

Una caducidad de una cualificación avisa una sola vez a cada persona. El jefe nunca es la propia
persona: si ella es el jefe de su equipo, `leader` llega nulo y esa audiencia queda en blanco y se
omite, y aunque llegara con el mismo usuario, las audiencias repetidas de una regla se funden en una.
Quien además tenga uno de los perfiles de la regla ve una sola notificación en su bandeja (una
notificación con varias audiencias) y recibe un solo correo (una entrega por destinatario). Una
persona sin usuario (`username` nulo) no tiene bandeja: avisa a su jefe y a los responsables.

## Correo

`EmailChannel` manda un correo por destinatario con asunto `[MTO][SEVERIDAD] título`, texto plano
y HTML escapado, y el enlace absoluto (`app.notification.email.link-base-url` + `link`). El
despachador (`app.notification.delivery.*`) corre cada 15 s y además justo después de confirmar
una notificación; reintenta con espera exponencial (30 s a 1 h, con jitter) hasta 8 intentos, y
no manda más de `max-per-hour` (20) correos a una misma dirección. En local el SMTP es el Mailpit
de `mto-platform` (http://localhost:8025).
