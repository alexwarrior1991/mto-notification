# 02 · Modelo de dominio

El registro es **append-only** y todo lo demás se deriva de él. Lo que decide una carrera o una
idempotencia lo decide la base de datos dentro de la sentencia que escribe
([`03-database.md`](03-database.md)); lo que decide qué es un aviso lo decide una regla en YAML.

## Evento de actividad (`activity_event`)

La unidad del registro. Idempotente por `(source_service, source_event_id)`: dos entregas del mismo
evento dejan una sola línea, y `seq` es el orden de llegada.

| Campo | Qué |
|---|---|
| `sourceService` | Quién lo produjo: `mto-configuration`, `mto-maintenance`, `mto-stock`, `mto-users`, `mto-field`, `mto-resources`, `keycloak-login`, `keycloak-admin`, `mto-notification` (los derivados) |
| `sourceEventId` | El `operationId` del evento, la huella SHA-256 de un evento de Keycloak (que no trae `id`) o la clave de un derivado (`streak:username:alice:<ms>`, `burst:<uuid>`, `delivery-dead:<uuid>`) |
| `category` | `ACCESS`, `USERS`, `CONFIGURATION`, `MAINTENANCE`, `STOCK`, `FIELD`, `RESOURCES`, `PRODUCTION`, `SYSTEM`; se deriva del tipo |
| `type` | `<categoría>.<sujeto>.<evento>`, del catálogo de `ActivityTypes`: `access.login.failed`, `configuration.profile.updated`, `users.admin.user-updated`... Una regla que nombre un tipo que no existe impide arrancar |
| `severity` | `INFO`, `WARNING`, `CRITICAL` |
| `occurredAt` / `recordedAt` | Cuándo pasó (hora del origen) y cuándo se guardó |
| `actor` | `kind` (`PERSON`, `SERVICE`, `SYSTEM`), `username`, `id`. Una cuenta de servicio es `service-account-<cliente>` |
| `subject` | `type`, `id`, `label`: la entidad sobre la que pasó |
| `correlationId` | El `X-Correlation-Id` de la petición que lo causó, o el id del trabajo que lo produjo |
| `ipAddress` | Solo en `ACCESS`; el `CHECK` del esquema lo garantiza y el borrador la descarta antes |
| `eventCount` | Más de uno en una ráfaga agregada |
| `payload` | Un subconjunto normalizado por lista blanca (`PayloadSanitizer`): nunca una clave que contenga `password`, `secret`, `token`, `credential`, `otp`, `authorization`, `cookie` o `apikey`, a cualquier profundidad |
| `supersededBy` | El evento de `mto-users` que deja obsoleto a este evento de administración de Keycloak: el mismo cambio, contado con la persona (`UsersChangeCorrelator`). Las consultas lo esconden salvo `includeSuperseded=true` |

El vocabulario completo, por fuente, está en [`06-messaging.md`](06-messaging.md).

### Derivados

- **Racha de accesos fallidos** (`access.login.streak`, `CRITICAL`): `FailedLoginStreakDetector`
  corre tras ingerir cada `access.login.failed`, en su misma transacción, y cuenta los fallos del
  mismo usuario **o** de la misma IP en la ventana (`app.notification.access.streak`: 3 en 10 min).
  Al llegar al umbral ingiere un evento con `source_event_id = streak:<dimensión>:<valor>:<inicio
  de la ventana en ms>`: el cuarto y el quinto fallo calculan la misma clave y no vuelven a
  disparar, y dos instancias tampoco.
- **Ráfaga de datos maestros** (`configuration.<entidad>.<created|updated>` con `eventCount`): ver
  abajo.
- **Fusión de un cambio de usuarios** (no es un evento nuevo, es una marca): `UsersChangeCorrelator`
  corre tras ingerir cada línea `USERS` y, si el evento de administración de Keycloak y el de
  `mto-users` cuentan el mismo cambio (mismo usuario o misma sesión, acción equivalente, a menos de
  `app.notification.users.correlation-window`), marca el de Keycloak con `superseded_by`, llegue el
  que llegue primero. Detalle y tabla de equivalencias en [`06-messaging.md`](06-messaging.md).
- **Fuente parada** (`system.source.stalled`) cuando el lector de Keycloak lleva más de diez
  intervalos sin una pasada buena, contados desde la última buena o desde que esta instancia empezó a
  leer la fuente, lo que sea más reciente: el primer arranque (antes de que exista la cuenta de
  servicio) o un último éxito de antes de un reinicio no la dan por parada al primer fallo. Y
  **entrega muerta** (`system.delivery.dead`) cuando un correo agota sus intentos.

## Ráfaga (`activity_burst`)

Una importación de perfiles emite miles de eventos `profile` iguales. Cada uno hace un upsert en
la ráfaga abierta de su clave (`origen|entidad|operación|actor|correlationId`: contador,
`last_event_at` y una muestra de hasta 20 ids), y un planificador la cierra cuando lleva 30 s sin
eventos, escribiendo **una** línea con `event_count` y la muestra. Una ráfaga sin `correlationId`
se cierra además a los 10 min de abrirse (`max-window`); la de un trabajo, cuyos eventos llevan su
`jobId`, no se corta por tiempo, para que una importación de más de diez minutos siga siendo una
línea, y solo tiene un tope por si no parase nunca (`correlated-max-window`, 4 h). El índice único
parcial sobre las abiertas es lo que hace que solo un cerrador gane y que el siguiente evento abra
otra. No se agregan las bajas de vía, estación, perfil, seccionador y aislador ni el alta de un
paquete de ejecución (`app.notification.burst.direct-*`): esas son una línea cada una.

## Regla (`notification-rules.yml`)

Vive en un YAML versionado con el código (`app.notification.rules-location` para sobrescribirlo
por entorno) y se valida al arrancar: clave repetida, tipo desconocido, audiencia o canal
desconocidos impiden arrancar.

| Clave | Qué |
|---|---|
| `key` | Identificador estable, en kebab-case; queda en la notificación (`rule_key`) |
| `event` / `events` | Tipo exacto, lista o comodín final (`configuration.*`) |
| `when` | SpEL de solo lectura sobre `event` (la línea), `payload` y `vars`; una clave que falta vale `null`, no rompe. Si falla, la regla se salta y se registra |
| `severity` | Si falta, la del evento |
| `audiences` | `KIND:clave`, con la clave como plantilla (`USER:#{event.actorUsername}`); una que queda en blanco se omite |
| `channels` | `inbox` (siempre implícito en la bandeja) y `email`; `push` más adelante |
| `title`, `body`, `link` | Plantillas `#{...}`; el enlace es una ruta del backoffice |
| `throttle` | `window` y `key` (plantilla): un disparo por regla, clave y ventana, decidido con un upsert en `rule_throttle` |

`variables` del YAML (sobrescribibles con `app.notification.rules.variables.*`) llegan a `when`
como `vars['nombre']`. El valor que pisa a una variable toma el tipo de la que sustituye: lo que llega
de una variable de entorno es texto, y donde el YAML declara un número se convierte a número; si no
lo es, la aplicación no arranca y dice qué variable.

## Notificación, audiencia y bandeja

Una notificación nace de una regla (o de un aviso manual, `manual-broadcast`) y lleva una o varias
audiencias: `USER:<usuario>`, `USER_ID:<id de Keycloak>` (para lo que una fuente solo sabe decir
por id: `mto-users` no siempre sabe el nombre del usuario objetivo), `PROFILE:<rol de realm>`,
`CLIENT_ROLE:<cliente>:<rol>`; `TEAM` y
`ZONE` quedan reservados para `mto-field`. **A quién le toca se resuelve al leer, con el token**
(`CurrentUserService.getAudienceKeys()`: la persona, cada rol de `realm_access` y cada rol de
`resource_access`), sin expandir miembros al crearla. Leída o no leída es un estado por persona
(`notification_receipt`); «marcar todas» fija `inbox_state.all_read_until` a la **más reciente
visible**, no a «ahora», para que una notificación en vuelo con `created_at` anterior no nazca
leída. El recibo gana a la marca. El contador de no leídas está acotado (`{count, capped}`).

## Entrega (`delivery`)

Los canales que empujan (`email`; `push` después) dejan una fila por notificación, canal y
**audiencia** en la misma transacción que la notificación. El despachador, fuera de esa
transacción, reclama las que vencen (`for update skip locked`, con un tiempo de visibilidad),
expande cada audiencia en filas por **destinatario** con las direcciones del directorio de
Keycloak, envía, y marca `SENT`, reprograma con espera exponencial o, agotados los intentos,
`FAILED` (y registra `system.delivery.dead`). Sin dirección o por encima del tope de correos por
hora y dirección, `SKIPPED` con su motivo. Los índices únicos parciales por audiencia y por
destinatario son la idempotencia: reintentar no manda dos veces. Keycloak caído solo retrasa el
correo.

**El reclamo tiene un testigo.** Un lote (50) se reclama entero, con un plazo de visibilidad
(`claim-visibility-timeout`, 5 min), y se trabaja de una en una; y en cada instancia corren dos
despachadores (el planificado y el inmediato), más los de las demás instancias. Una entrega que espera
su turno detrás de un Keycloak o un SMTP lentos puede ver vencer su reclamo: otro despachador la
reclama, y sin más el primero la enviaba también al llegarle el turno. El testigo es el
`next_attempt_at` que el reclamo deja en la fila `IN_PROGRESS` (hasta cuándo es invisible, recortado
a microsegundos, que es lo que guarda PostgreSQL), como en el outbox de los hermanos:

- justo antes de trabajar cada entrega (expandir o enviar) el despachador **renueva** su reclamo con
  un `UPDATE` condicionado al testigo (`DeliveryRepository.renewClaim`): un plazo entero desde ahora,
  nunca más corto. 0 filas: ya no es suya, y **ni se expande ni se envía**; si no se puede saber (la
  base no contesta), tampoco;
- el resultado (`SENT`, reprogramada, `FAILED`, `SKIPPED`) se escribe **con la misma condición**: el
  que perdió el reclamo no cierra ni devuelve a `PENDING` la entrega que otro está enviando, y una
  entrega que no es suya no deja su `system.delivery.dead`;
- una enviada cuya marca no se pudo escribir no se reprograma (sería pedir el segundo envío): vuelve
  al vencer su reclamo. Es el «al menos una vez» que queda: un envío que dura más que el plazo recién
  renovado, o una base que cae entre el envío y la marca;
- las filas por destinatario de una audiencia son idempotentes, así que se insertan aunque el reclamo
  de la audiencia se haya perdido entre resolverla y expandirla; la de audiencia la cierra su dueño.

El resumen de cada lote cuenta las perdidas (`lost`), y cada una deja un WARN.
