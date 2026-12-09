package com.alejandro.mtonotification.application.service;

import com.alejandro.mtonotification.application.dto.delivery.Recipient;
import com.alejandro.mtonotification.infrastructure.persistence.entity.Delivery;
import com.alejandro.mtonotification.infrastructure.persistence.entity.Notification;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Las transacciones cortas del despachador, una por paso, para que el envio quede fuera.
 *
 * <p>Una entrega reclamada lleva el testigo de su reclamo en {@code nextAttemptAt} (hasta cuando es
 * invisible para los demas). Renovar y cerrar son condicionales a ese testigo: devuelven
 * {@code false}, sin escribir nada, cuando el reclamo ya no es de quien llama (vencio y otro
 * despachador, el de otra instancia o el otro de esta, la reclamo).</p>
 */
public interface DeliveryRelayService {

    /** Las entregas que tocan, reclamadas, ya fuera de la transaccion que las reclamo. */
    List<Delivery> claimDue(int batchSize);

    /**
     * Renueva el reclamo justo antes de trabajar la entrega: otro plazo de visibilidad entero desde
     * ahora, y el testigo nuevo queda en {@code delivery}. {@code false}: ya no es suya y no se envia.
     */
    boolean renewClaim(Delivery delivery);

    Optional<Notification> loadNotification(Delivery delivery);

    /**
     * Expande una AUDIENCE en filas RECIPIENT y la deja SENT; devuelve cuantas filas nuevas. Las
     * filas son idempotentes (una por notificacion, canal y direccion), asi que con el reclamo
     * perdido se insertan igual las que falten y la de audiencia la cierra su dueno.
     */
    int expand(Delivery audienceDelivery, List<Recipient> recipients);

    boolean markSent(Delivery delivery);

    boolean reschedule(Delivery delivery, Instant nextAttemptAt, String error);

    /** Agotados los intentos: FAILED, y una linea {@code system.delivery.dead} en el registro. */
    boolean markDead(Delivery delivery, String error);

    boolean markSkipped(Delivery delivery, String reason);

    boolean isOverHourlyLimit(String channel, String address, int maxPerHour);
}
