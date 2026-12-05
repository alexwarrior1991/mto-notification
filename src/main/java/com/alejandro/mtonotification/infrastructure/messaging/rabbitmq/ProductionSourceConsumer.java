package com.alejandro.mtonotification.infrastructure.messaging.rabbitmq;

import com.alejandro.mtonotification.application.dto.messaging.SourceEnvelope;
import com.alejandro.mtonotification.application.service.SourceEventProcessor;
import com.alejandro.mtonotification.configuration.messaging.MessagePayloadSignatureVerifier;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;

/**
 * El consumidor de la cola de mto-production: lo que el control de produccion de la obra cuenta desde su
 * outbox (un parte diario enviado, aprobado o rechazado, y una actividad que llega al 100 % en una via o en
 * un paquete), un evento por mensaje con quien lo hizo. Un {@code @Bean} de {@code RabbitMqConfiguration},
 * con la cola por placeholder y el mismo valor por defecto que la declaracion.
 */
public class ProductionSourceConsumer {

    private final SourceEventConsumer consumer;

    public ProductionSourceConsumer(SourceEventProcessor processor, MessagePayloadSignatureVerifier signatureVerifier) {
        this.consumer = new SourceEventConsumer(SourceRabbitMqNames.PRODUCTION_SOURCE, processor, signatureVerifier);
    }

    @RabbitListener(
            queues = "${app.rabbitmq.sources.production.queue:" + SourceRabbitMqNames.PRODUCTION_QUEUE + "}",
            containerFactory = RabbitListenerContainerFactoryNames.SOURCES)
    public void onProductionEvent(SourceEnvelope envelope, Message rawMessage) {
        consumer.consume(envelope, rawMessage);
    }
}
