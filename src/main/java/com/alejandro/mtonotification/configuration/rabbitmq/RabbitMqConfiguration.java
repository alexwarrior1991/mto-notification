package com.alejandro.mtonotification.configuration.rabbitmq;

import com.alejandro.mtonotification.application.service.DeadLetterQueues;
import com.alejandro.mtonotification.application.service.SourceEventProcessor;
import com.alejandro.mtonotification.configuration.messaging.MessagePayloadSignatureVerifier;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.ConfigurationSourceConsumer;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.FieldSourceConsumer;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.MaintenanceSourceConsumer;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.MasterDataSourceConsumer;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.RabbitDeadLetterQueues;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.RabbitListenerContainerFactoryNames;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.ProductionSourceConsumer;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.ResourcesSourceConsumer;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.SourceRabbitMqNames;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.StockSourceConsumer;
import com.alejandro.mtonotification.infrastructure.messaging.rabbitmq.UsersSourceConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarable;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.JacksonJsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.boot.rabbitmq.autoconfigure.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Declara la topologia de cada fuente y cablea sus consumidores. Este servicio solo consume: no
 * publica nada y no necesita confirms (el reproceso de las DLQ tampoco publica). Cada exchange se redeclara con los atributos del emisor
 * (topic, durable, sin auto-delete): una diferencia hace que el broker cierre el canal y la cola se
 * quede sin binding, sin ningun error despues del arranque. Todo se apaga con
 * {@code app.rabbitmq.enabled=false}: sin estos beans nadie abre una conexion.
 */
@Configuration
@EnableConfigurationProperties({SourceRabbitProperties.class, ConsumerQueueProperties.class})
@ConditionalOnProperty(prefix = "app.rabbitmq", name = "enabled", havingValue = "true", matchIfMissing = true)
public class RabbitMqConfiguration {

    private static final Logger LOGGER = LoggerFactory.getLogger(RabbitMqConfiguration.class);

    private final SourceRabbitProperties properties;
    private final ConsumerQueueProperties queues;

    public RabbitMqConfiguration(SourceRabbitProperties properties, ConsumerQueueProperties queues) {
        this.properties = properties;
        this.queues = queues;
    }

    /**
     * Exchange, cola, binding, DLX, DLQ y su binding, por fuente; el {@code RabbitAdmin} de Boot los
     * declara. Las colas y sus DLQ son todas del tipo de {@link ConsumerQueueProperties}: clasicas, o
     * quorum en un RabbitMQ en cluster.
     */
    @Bean
    public Declarables sourceTopology() {
        List<Declarable> declarables = new ArrayList<>();
        for (Map.Entry<String, SourceRabbitProperties.Source> entry : properties.sources().entrySet()) {
            SourceRabbitProperties.Source source = entry.getValue();
            TopicExchange exchange = new TopicExchange(source.exchange(), true, false);
            Queue queue = queues.queue(source.queue(), source.deadLetterExchange(), source.deadLetterRoutingKey());
            DirectExchange deadLetterExchange = new DirectExchange(source.deadLetterExchange(), true, false);
            Queue deadLetterQueue = queues.deadLetterQueue(source.deadLetterQueue());
            declarables.add(exchange);
            declarables.add(queue);
            declarables.add(BindingBuilder.bind(queue).to(exchange).with(source.routingKey()));
            declarables.add(deadLetterExchange);
            declarables.add(deadLetterQueue);
            declarables.add(BindingBuilder.bind(deadLetterQueue).to(deadLetterExchange).with(source.deadLetterRoutingKey()));
            LOGGER.info("Source '{}': {} queue={} bound to {} with {}, dead letters to {} via {}", entry.getKey(),
                    queues.type(), source.queue(), source.exchange(), source.routingKey(), source.deadLetterQueue(),
                    source.deadLetterExchange());
        }
        return new Declarables(declarables);
    }

    /**
     * Parte del {@link JsonMapper} de la aplicacion sin fallar por propiedades desconocidas: un
     * emisor puede anadir claves sin coordinarse con cada consumidor. El tipo destino lo da el
     * metodo anotado, porque los emisores publican bytes sin {@code __TypeId__}.
     */
    @Bean
    public MessageConverter sourceMessageConverter(JsonMapper jsonMapper) {
        return new JacksonJsonMessageConverter(jsonMapper.rebuild()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .build());
    }

    /**
     * Pasa por el configurer de Boot (sin el se descarta {@code spring.rabbitmq.listener.simple.*})
     * y no reencola nunca lo rechazado: con el valor por defecto un mensaje malo giraria sin fin.
     */
    @Bean(RabbitListenerContainerFactoryNames.SOURCES)
    public SimpleRabbitListenerContainerFactory sourceRabbitListenerContainerFactory(
            SimpleRabbitListenerContainerFactoryConfigurer configurer, ConnectionFactory connectionFactory,
            MessageConverter sourceMessageConverter) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        factory.setMessageConverter(sourceMessageConverter);
        factory.setDefaultRequeueRejected(false);
        return factory;
    }

    /**
     * Las DLQ para la administracion: mirar y reprocesar. Usa la conexion de Boot y el mismo
     * convertidor, el mismo procesador y el mismo verificador de firma que las escuchas, y no depende
     * de que la escucha de una fuente este encendida.
     */
    @Bean
    public DeadLetterQueues deadLetterQueues(ConnectionFactory connectionFactory, AmqpAdmin amqpAdmin,
                                             MessageConverter sourceMessageConverter, SourceEventProcessor processor,
                                             MessagePayloadSignatureVerifier signatureVerifier) {
        return new RabbitDeadLetterQueues(connectionFactory, amqpAdmin, properties, sourceMessageConverter, processor, signatureVerifier);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rabbitmq.sources.master-data", name = "listener-enabled", havingValue = "true", matchIfMissing = true)
    public MasterDataSourceConsumer masterDataSourceConsumer(SourceEventProcessor processor, MessagePayloadSignatureVerifier signatureVerifier) {
        LOGGER.info("Master data consumer enabled on {}", properties.source(SourceRabbitMqNames.MASTER_DATA_SOURCE).queue());
        return new MasterDataSourceConsumer(processor, signatureVerifier);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rabbitmq.sources.configuration", name = "listener-enabled", havingValue = "true", matchIfMissing = true)
    public ConfigurationSourceConsumer configurationSourceConsumer(SourceEventProcessor processor, MessagePayloadSignatureVerifier signatureVerifier) {
        LOGGER.info("Configuration events consumer enabled on {}", properties.source(SourceRabbitMqNames.CONFIGURATION_SOURCE).queue());
        return new ConfigurationSourceConsumer(processor, signatureVerifier);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rabbitmq.sources.users", name = "listener-enabled", havingValue = "true", matchIfMissing = true)
    public UsersSourceConsumer usersSourceConsumer(SourceEventProcessor processor, MessagePayloadSignatureVerifier signatureVerifier) {
        LOGGER.info("Users events consumer enabled on {}", properties.source(SourceRabbitMqNames.USERS_SOURCE).queue());
        return new UsersSourceConsumer(processor, signatureVerifier);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rabbitmq.sources.maintenance", name = "listener-enabled", havingValue = "true", matchIfMissing = true)
    public MaintenanceSourceConsumer maintenanceSourceConsumer(SourceEventProcessor processor, MessagePayloadSignatureVerifier signatureVerifier) {
        LOGGER.info("Maintenance events consumer enabled on {}", properties.source(SourceRabbitMqNames.MAINTENANCE_SOURCE).queue());
        return new MaintenanceSourceConsumer(processor, signatureVerifier);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rabbitmq.sources.stock", name = "listener-enabled", havingValue = "true", matchIfMissing = true)
    public StockSourceConsumer stockSourceConsumer(SourceEventProcessor processor, MessagePayloadSignatureVerifier signatureVerifier) {
        LOGGER.info("Stock events consumer enabled on {}", properties.source(SourceRabbitMqNames.STOCK_SOURCE).queue());
        return new StockSourceConsumer(processor, signatureVerifier);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rabbitmq.sources.field", name = "listener-enabled", havingValue = "true", matchIfMissing = true)
    public FieldSourceConsumer fieldSourceConsumer(SourceEventProcessor processor, MessagePayloadSignatureVerifier signatureVerifier) {
        LOGGER.info("Field events consumer enabled on {}", properties.source(SourceRabbitMqNames.FIELD_SOURCE).queue());
        return new FieldSourceConsumer(processor, signatureVerifier);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rabbitmq.sources.resources", name = "listener-enabled", havingValue = "true", matchIfMissing = true)
    public ResourcesSourceConsumer resourcesSourceConsumer(SourceEventProcessor processor, MessagePayloadSignatureVerifier signatureVerifier) {
        LOGGER.info("Resources events consumer enabled on {}", properties.source(SourceRabbitMqNames.RESOURCES_SOURCE).queue());
        return new ResourcesSourceConsumer(processor, signatureVerifier);
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.rabbitmq.sources.production", name = "listener-enabled", havingValue = "true", matchIfMissing = true)
    public ProductionSourceConsumer productionSourceConsumer(SourceEventProcessor processor, MessagePayloadSignatureVerifier signatureVerifier) {
        LOGGER.info("Production events consumer enabled on {}", properties.source(SourceRabbitMqNames.PRODUCTION_SOURCE).queue());
        return new ProductionSourceConsumer(processor, signatureVerifier);
    }
}
