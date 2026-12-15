package com.ServiciosTransporte.Gestion.Historico.kafka;

import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;
import io.confluent.kafka.schemaregistry.client.MockSchemaRegistryClient;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroDeserializerConfig;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import io.confluent.kafka.serializers.KafkaAvroSerializerConfig;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.test.EmbeddedKafkaBroker;
import org.springframework.kafka.test.context.EmbeddedKafka;
import org.springframework.kafka.test.utils.KafkaTestUtils;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static com.ServiciosTransporte.Gestion.Historico.kafka.LectorTelemetriaKafka.TOPIC_TELEMETRIA;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Kafka real embebido: comprueba particionamiento Murmur2, LogAppendTime, deserialización Avro
 * con schema registry simulado y la marca PARCIAL calculada desde el payload.
 */
@EmbeddedKafka(partitions = 6, topics = TOPIC_TELEMETRIA,
        brokerProperties = {"message.timestamp.type=LogAppendTime", "auto.create.topics.enable=false"})
@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = LectorTelemetriaKafkaEmbeddedTest.Config.class)
class LectorTelemetriaKafkaEmbeddedTest {

    @Autowired private EmbeddedKafkaBroker broker;

    private KafkaProducer<String, TelemetriaVehiculo> productor;
    private LectorTelemetriaKafka lector;
    private Instant base;

    @Configuration
    static class Config {
        @Bean
        KafkaAvroDeserializer reusableAvroDeserializer(MockSchemaRegistryClient registry) {
            KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer(registry);
            Map<String, Object> props = new HashMap<>();
            props.put(KafkaAvroDeserializerConfig.SCHEMA_REGISTRY_URL_CONFIG, "mock://historico-test");
            props.put(KafkaAvroDeserializerConfig.SPECIFIC_AVRO_READER_CONFIG, true);
            deserializer.configure(props, false);
            return deserializer;
        }

        @Bean
        MockSchemaRegistryClient mockSchemaRegistryClient() {
            return new MockSchemaRegistryClient();
        }
    }

    @BeforeEach
    void setUp(@Autowired KafkaAvroDeserializer deserializer, @Autowired MockSchemaRegistryClient registry) {
        Map<String, Object> props = new HashMap<>(KafkaTestUtils.producerProps(broker));
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(KafkaAvroSerializerConfig.SCHEMA_REGISTRY_URL_CONFIG, "mock://historico-test");
        props.put(KafkaAvroSerializerConfig.AUTO_REGISTER_SCHEMAS, true);
        KafkaAvroSerializer serializer = new KafkaAvroSerializer(registry);
        serializer.configure(props, false);
        productor = new KafkaProducer<>(props, new StringSerializer(), (org.apache.kafka.common.serialization.Serializer) serializer);

        lector = new LectorTelemetriaKafka(broker.getBrokersAsString(), deserializer, 120, 8000);
        base = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(120);
    }

    private TelemetriaVehiculo evento(String gps, Instant instante, double lat) {
        return TelemetriaVehiculo.newBuilder()
                .setVehicleId(gps)
                .setLatitude(lat)
                .setLongitude(-80.1234)
                .setSpeed(20.0)
                .setTimestamp(instante)
                .build();
    }

    private void enviar(String gps, int i, Instant instante) throws Exception {
        int particion = lector.calcularParticion(gps, 6);
        productor.send(new ProducerRecord<>(TOPIC_TELEMETRIA, particion, gps,
                evento(gps, instante, 20.653 + i * 0.0001))).get(10, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("Lee solo las claves pedidas, deserializa Avro real y marca PARCIAL desde el payload")
    void testLecturaRealConAvro() throws Exception {
        Instant t1 = base, t2 = base.plusSeconds(30), t3 = base.plusSeconds(60);
        enviar("GPS-REAL-A", 0, t1);
        enviar("GPS-REAL-A", 1, t2);
        enviar("GPS-REAL-A", 2, t3);
        enviar("GPS-OTRO", 3, t1);
        productor.flush();

        var resultado = lector.leerTelemetria(Set.of("GPS-REAL-A"),
                base.minusSeconds(300), base.plusSeconds(60));

        assertTrue(resultado.lecturaCompleta());
        List<TelemetriaVehiculo> eventos = resultado.registrosPorGps().get("GPS-REAL-A").stream()
                .map(RegistroCrudoTelemetria::evento)
                .toList();
        assertEquals(List.of(t1, t2, t3), eventos.stream().map(TelemetriaVehiculo::getTimestamp).toList());
        assertTrue(eventos.stream().allMatch(e -> "GPS-REAL-A".equals(e.getVehicleId().toString())));
        assertFalse(resultado.registrosPorGps().containsKey("GPS-OTRO"),
                "El filtro por clave debe aplicarse antes de deserializar");

        assertNotNull(resultado.datosDesdeMsPorGps());
        assertEquals(t1.toEpochMilli(), resultado.datosDesdeMsPorGps().get("GPS-REAL-A"),
                "La marca PARCIAL debe usar el timestamp del payload, no LogAppendTime");
    }

    @Test
    @DisplayName("Con LogAppendTime el rango se resuelve por hora deKafka y el payload se conserva")
    void testLogAppendTimeSeparadoDelPayload() throws Exception {
        Instant payloadAntiguo = base.minusSeconds(600);
        enviar("GPS-LOGAPP", 0, payloadAntiguo);
        productor.flush();

        var resultado = lector.leerTelemetria(Set.of("GPS-LOGAPP"),
                base.minusSeconds(60), base.plusSeconds(60));

        assertEquals(1, resultado.registrosPorGps().get("GPS-LOGAPP").size());
        RegistroCrudoTelemetria unico = resultado.registrosPorGps().get("GPS-LOGAPP").get(0);
        assertEquals(payloadAntiguo.toEpochMilli(), unico.evento().getTimestamp().toEpochMilli());
        assertTrue(unico.recordTimestamp() > payloadAntiguo.toEpochMilli(),
                "El broker debe haber aplicado LogAppendTime");
        assertEquals(payloadAntiguo.toEpochMilli(), resultado.datosDesdeMsPorGps().get("GPS-LOGAPP"));
    }
}
