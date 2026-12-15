package com.ServiciosTransporte.Ecomoviles_Ingestor_Reactivo.Kafka.Config;

import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;

import java.util.HashMap;
import java.util.Map;

@Configuration
public class KafkaTopicConfig {

    @Value("${spring.kafka.bootstrap-servers}")
    private String bootstrapServers;

    @Bean
    public KafkaAdmin kafkaAdmin() {
        Map<String, Object> configs = new HashMap<>();
        configs.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        KafkaAdmin admin = new KafkaAdmin(configs);
        admin.setModifyTopicConfigs(true);
        return admin;
    }

    @Bean
    public NewTopic vehiculosTelemetriaValidadaTopic() {
        return TopicBuilder.name("vehiculos-entrada-telemetria")
                .partitions(6)
                .replicas(1)
                .config("retention.ms", "1209600000") // 14 días
                .config("segment.ms", "86400000")    // 1 día
                .config("cleanup.policy", "delete")
                .config("message.timestamp.type", "LogAppendTime")
                .build();
    }

    @Bean
    public NewTopic flotaDispositivosAutorizadosTopic() {
        return TopicBuilder.name("flota-dispositivos-autorizados")
                .partitions(3)
                .replicas(1)
                .compact()
                .build();
    }
}
