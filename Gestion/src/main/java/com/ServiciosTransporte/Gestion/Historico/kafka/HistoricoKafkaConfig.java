package com.ServiciosTransporte.Gestion.Historico.kafka;

import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.Map;

@Configuration
public class HistoricoKafkaConfig {

    @Value("${spring.kafka.properties.schema.registry.url:http://localhost:8086}")
    private String schemaRegistryUrl;

    @Bean
    public KafkaAvroDeserializer reusableAvroDeserializer() {
        Map<String, Object> props = new HashMap<>();
        props.put(KafkaAvroDeserializerConfig.SCHEMA_REGISTRY_URL_CONFIG, schemaRegistryUrl);
        props.put(KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, "true");
        KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer();
        deserializer.configure(props, false);
        return deserializer;
    }
}
