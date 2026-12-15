package com.ServiciosTransporte.Gestion.Historico.kafka;

import com.ServiciosTransporte.Gestion.Excepciones.LimiteEscaneoExcedidoException;
import com.ServiciosTransporte.Gestion.Excepciones.ServicioTelemetriaNoDisponibleException;
import com.ServiciosTransporte.Gestion.Excepciones.TimeoutRecorridoException;
import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Pruebas del lector efímero con {@link KafkaConsumer} controlado: verifican el contrato real de
 * offsets, particiones y filtrado por clave, no solo que la llamada no explote.
 */
@SuppressWarnings("unchecked")
class LectorTelemetriaKafkaUnitTest {

    private static final String TOPIC = LectorTelemetriaKafka.TOPIC_TELEMETRIA;

    private LectorTelemetriaKafka lector;
    private KafkaConsumer<String, byte[]> consumer;
    private KafkaAvroDeserializer deserializer;
    private Properties lastProps;

    @BeforeEach
    void setUp() {
        deserializer = mock(KafkaAvroDeserializer.class);
        consumer = mock(KafkaConsumer.class);
        lastProps = null;
        lector = new LectorTelemetriaKafka("localhost:9094", deserializer, 120, 5000) {
            @Override
            protected KafkaConsumer<String, byte[]> crearConsumer(Properties props) {
                lastProps = props;
                return consumer;
            }
        };
    }

    private void topicConParticiones(int cantidad) {
        List<PartitionInfo> infos = new ArrayList<>();
        for (int i = 0; i < cantidad; i++) {
            infos.add(new PartitionInfo(TOPIC, i, null, null, null));
        }
        when(consumer.partitionsFor(TOPIC)).thenReturn(infos);
    }

    /** La primera llamada a offsetsForTimes es 'desde' y la segunda 'hasta'. */
    private void offsetsFijos(long startOffset, long endOffset, Long beginningOffset) {
        AtomicInteger llamada = new AtomicInteger();
        when(consumer.offsetsForTimes(anyMap())).thenAnswer(inv -> {
            Map<TopicPartition, Long> timestamps = inv.getArgument(0);
            long offset = llamada.getAndIncrement() == 0 ? startOffset : endOffset;
            Map<TopicPartition, OffsetAndTimestamp> resultado = new HashMap<>();
            timestamps.forEach((tp, ts) -> resultado.put(tp, new OffsetAndTimestamp(offset, ts)));
            return resultado;
        });
        Map<TopicPartition, Long> ends = new HashMap<>();
        Map<TopicPartition, Long> beginnings = new HashMap<>();
        when(consumer.endOffsets(anyCollection())).thenAnswer(inv -> {
            Collection<TopicPartition> particiones = inv.getArgument(0);
            for (TopicPartition tp : particiones) {
                ends.put(tp, endOffset);
            }
            return ends;
        });
        when(consumer.beginningOffsets(anyCollection())).thenAnswer(inv -> {
            Collection<TopicPartition> particiones = inv.getArgument(0);
            for (TopicPartition tp : particiones) {
                beginnings.put(tp, beginningOffset);
            }
            return beginnings;
        });
    }

    private ConsumerRecord<String, byte[]> record(String clave, int particion, long offset,
                                                  long recordTs, Instant payloadTs) {
        byte[] value = new byte[]{1, 2, 3};
        return new ConsumerRecord<>(TOPIC, particion, offset, recordTs,
                org.apache.kafka.common.record.TimestampType.LOG_APPEND_TIME, 0L,
                clave == null ? -1 : clave.length(), value.length, clave, value);
    }

    private void pollConRegistros(List<ConsumerRecord<String, byte[]>> registros) {
        Map<TopicPartition, List<ConsumerRecord<String, byte[]>>> porParticion = new HashMap<>();
        for (ConsumerRecord<String, byte[]> r : registros) {
            porParticion.computeIfAbsent(new TopicPartition(TOPIC, r.partition()), k -> new ArrayList<>()).add(r);
        }
        when(consumer.poll(any(Duration.class))).thenReturn(
                new ConsumerRecords<>(porParticion), ConsumerRecords.empty());
    }

    private TelemetriaVehiculo evento(Instant payloadTs) {
        return TelemetriaVehiculo.newBuilder()
                .setVehicleId("GPS-A")
                .setLatitude(20.0)
                .setLongitude(-80.0)
                .setSpeed(10.0)
                .setTimestamp(payloadTs)
                .build();
    }

    private void posicionAlFinal() {
        when(consumer.position(any(TopicPartition.class))).thenReturn(1000L);
    }

    @Test
    @DisplayName("calcularParticion usa Murmur2 y es determinista")
    void testCalcularParticion() {
        byte[] claves = "GPS-1".getBytes(StandardCharsets.UTF_8);
        int esperado = org.apache.kafka.common.utils.Utils.toPositive(
                org.apache.kafka.common.utils.Utils.murmur2(claves)) % 6;
        assertEquals(esperado, lector.calcularParticion("GPS-1", 6));
        assertEquals(lector.calcularParticion("GPS-1", 6), lector.calcularParticion("GPS-1", 6));
        for (int i = 0; i < 50; i++) {
            int p = lector.calcularParticion("GPS-" + i, 6);
            assertTrue(p >= 0 && p < 6);
        }
    }

    @Test
    @DisplayName("Asigna únicamente la partición del gpsId y hace seek al offset de desde")
    void testAsignaSoloParticionCalculada() {
        topicConParticiones(6);
        offsetsFijos(42, 1000, 0L);
        posicionAlFinal();
        when(consumer.poll(any(Duration.class))).thenReturn(ConsumerRecords.empty());

        lector.leerTelemetria(Set.of("GPS-A"), Instant.now().minusSeconds(60), Instant.now());

        int esperada = lector.calcularParticion("GPS-A", 6);
        Set<TopicPartition> asignadas = new HashSet<>();
        verify(consumer).assign(argThat(lista -> {
            asignadas.addAll(lista);
            return lista.size() == 1 && lista.iterator().next().partition() == esperada;
        }));
        verify(consumer).seek(new TopicPartition(TOPIC, esperada), 42L);
        assertEquals(Set.of(new TopicPartition(TOPIC, esperada)), asignadas);
        assertNotNull(lastProps);
        assertEquals("gestion-historico-reader", lastProps.get(ConsumerConfig.CLIENT_ID_CONFIG));
        assertEquals("false", lastProps.get(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG));
        assertEquals(500, lastProps.get(ConsumerConfig.MAX_POLL_RECORDS_CONFIG));
    }

    @Test
    @DisplayName("Si el topic no tiene 6 particiones lee todas y filtra por clave")
    void testFallbackTodasLasParticiones() {
        topicConParticiones(3);
        offsetsFijos(0, 1000, 0L);
        posicionAlFinal();
        when(consumer.poll(any(Duration.class))).thenReturn(ConsumerRecords.empty());

        lector.leerTelemetria(Set.of("GPS-A"), Instant.now().minusSeconds(60), Instant.now());

        verify(consumer).assign(argThat(lista -> lista.size() == 3));
        verify(consumer, times(3)).seek(any(TopicPartition.class), anyLong());
    }

    @Test
    @DisplayName("offsetsForTimes recibe desde-10 min y hasta+120 min")
    void testMargenesDeBusqueda() {
        topicConParticiones(6);
        offsetsFijos(0, 1000, 0L);
        posicionAlFinal();
        when(consumer.poll(any(Duration.class))).thenReturn(ConsumerRecords.empty());

        Instant hasta = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant desde = hasta.minusSeconds(3600);
        lector.leerTelemetria(Set.of("GPS-A"), desde, hasta);

        org.mockito.ArgumentCaptor<Map<TopicPartition, Long>> captor =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(consumer, times(2)).offsetsForTimes(captor.capture());
        Map<TopicPartition, Long> primero = captor.getAllValues().get(0);
        Map<TopicPartition, Long> segundo = captor.getAllValues().get(1);
        assertTrue(primero.values().stream().allMatch(ts -> ts == desde.minus(10, ChronoUnit.MINUTES).toEpochMilli()));
        assertTrue(segundo.values().stream().allMatch(ts -> ts == hasta.plus(120, ChronoUnit.MINUTES).toEpochMilli()));
    }

    @Test
    @DisplayName("Solo deserializa registros cuya clave está en la consulta")
    void testFiltradoPorClaveAntesDeDeserializar() {
        topicConParticiones(6);
        offsetsFijos(0, 1000, 0L);
        posicionAlFinal();
        int part = lector.calcularParticion("GPS-A", 6);
        Instant payload = Instant.now().minusSeconds(60);
        pollConRegistros(List.of(
                record("OTRO-GPS", part, 0L, payload.toEpochMilli(), payload),
                record("GPS-A", part, 1L, payload.toEpochMilli(), payload)));
        when(deserializer.deserialize(anyString(), any(), any(byte[].class))).thenReturn(evento(payload));

        var lectura = lector.leerTelemetria(Set.of("GPS-A"), payload.minusSeconds(30), payload.plusSeconds(30));

        assertEquals(1, lectura.registrosPorGps().get("GPS-A").size());
        verify(deserializer, times(1)).deserialize(anyString(), any(), any(byte[].class));
    }

    @Test
    @DisplayName("PARCIAL: la marca es el timestamp del payload, no el LogAppendTime")
    void testSenalParcialUsaTimestampDelPayload() {
        topicConParticiones(6);
        offsetsFijos(0, 1000, 0L);
        posicionAlFinal();
        int part = lector.calcularParticion("GPS-A", 6);
        Instant payload = Instant.now().minusSeconds(600);
        long logAppend = payload.plusSeconds(300).toEpochMilli();
        pollConRegistros(List.of(record("GPS-A", part, 0L, logAppend, payload)));
        when(deserializer.deserialize(anyString(), any(), any(byte[].class))).thenReturn(evento(payload));

        var lectura = lector.leerTelemetria(Set.of("GPS-A"), payload.minusSeconds(60), payload.plusSeconds(60));

        assertEquals(1, lectura.registrosPorGps().get("GPS-A").size());
        assertNotNull(lectura.datosDesdeMsPorGps());
        assertEquals(payload.toEpochMilli(), lectura.datosDesdeMsPorGps().get("GPS-A"));
    }

    @Test
    @DisplayName("Sin PARCIAL cuando el inicio de lectura no coincide con el principio del topic")
    void testSinSenalParcial() {
        topicConParticiones(6);
        offsetsFijos(100, 1000, 0L);
        posicionAlFinal();
        Instant payload = Instant.now().minusSeconds(60);
        pollConRegistros(List.of(record("GPS-A", lector.calcularParticion("GPS-A", 6), 100L,
                payload.toEpochMilli(), payload)));
        when(deserializer.deserialize(anyString(), any(), any(byte[].class))).thenReturn(evento(payload));

        var lectura = lector.leerTelemetria(Set.of("GPS-A"), payload.minusSeconds(30), payload.plusSeconds(30));

        assertEquals(1, lectura.registrosPorGps().get("GPS-A").size());
        assertNull(lectura.datosDesdeMsPorGps());
    }

    @Test
    @DisplayName("Un evento sin timestamp de payload usa LogAppendTime como marca PARCIAL")
    void testParcialSinPayloadUsaLogAppendTime() {
        topicConParticiones(6);
        offsetsFijos(0, 1000, 0L);
        posicionAlFinal();
        int part = lector.calcularParticion("GPS-A", 6);
        long logAppend = Instant.now().minusSeconds(60).toEpochMilli();
        pollConRegistros(List.of(record("GPS-A", part, 0L, logAppend, null)));
        when(deserializer.deserialize(anyString(), any(), any(byte[].class))).thenReturn(evento(null));

        var lectura = lector.leerTelemetria(Set.of("GPS-A"),
                Instant.ofEpochMilli(logAppend).minusSeconds(30), Instant.ofEpochMilli(logAppend).plusSeconds(30));

        assertEquals(logAppend, lectura.datosDesdeMsPorGps().get("GPS-A"));
    }

    @Test
    @DisplayName("Supera el límite de 1.000.000 de registros -> 422")
    void testLimiteEscaneo() {
        topicConParticiones(6);
        offsetsFijos(0, LectorTelemetriaKafka.LIMITE_MAXIMO_ESCANEADOS + 1, 0L);

        assertThrows(LimiteEscaneoExcedidoException.class,
                () -> lector.leerTelemetria(Set.of("GPS-A"), Instant.now().minusSeconds(60), Instant.now()));
        verify(consumer, never()).poll(any(Duration.class));
    }

    @Test
    @DisplayName("Deadline vencido con particiones pendientes -> 504")
    void testTimeout() {
        LectorTelemetriaKafka lectorRapido = new LectorTelemetriaKafka("localhost:9094", deserializer, 120, 1) {
            @Override
            protected KafkaConsumer<String, byte[]> crearConsumer(Properties props) {
                return consumer;
            }
        };
        topicConParticiones(6);
        offsetsFijos(0, 1000, 0L);
        when(consumer.position(any(TopicPartition.class))).thenReturn(0L);
        pollConRegistros(List.of());

        assertThrows(TimeoutRecorridoException.class,
                () -> lectorRapido.leerTelemetria(Set.of("GPS-A"), Instant.now().minusSeconds(60), Instant.now()));
    }

    @Test
    @DisplayName("Kafka caído -> 503 con KafkaException como causa")
    void testKafkaNoDisponible() {
        when(consumer.partitionsFor(TOPIC)).thenThrow(new KafkaException("Broker no disponible"));

        ServicioTelemetriaNoDisponibleException ex = assertThrows(
                ServicioTelemetriaNoDisponibleException.class,
                () -> lector.leerTelemetria(Set.of("GPS-A"), Instant.now().minusSeconds(60), Instant.now()));
        assertTrue(ex.getCause() instanceof KafkaException);
    }

    @Test
    @DisplayName("Topic sin particiones -> 503")
    void testTopicSinParticiones() {
        when(consumer.partitionsFor(TOPIC)).thenReturn(List.of());

        assertThrows(ServicioTelemetriaNoDisponibleException.class,
                () -> lector.leerTelemetria(Set.of("GPS-A"), Instant.now().minusSeconds(60), Instant.now()));
    }

    @Test
    @DisplayName("Kafka sin endOffsets -> 503 en vez de NPE")
    void testEndOffsetsNulos() {
        topicConParticiones(6);
        when(consumer.offsetsForTimes(anyMap())).thenReturn(Map.of());
        when(consumer.endOffsets(anyCollection())).thenReturn(null);

        assertThrows(ServicioTelemetriaNoDisponibleException.class,
                () -> lector.leerTelemetria(Set.of("GPS-A"), Instant.now().minusSeconds(60), Instant.now()));
    }

    @Test
    @DisplayName("Un registro Avro corrupto se omite sin abortar el resto del lote")
    void testDeserializacionFallidaNoAborta() {
        topicConParticiones(6);
        offsetsFijos(0, 1000, 0L);
        posicionAlFinal();
        int part = lector.calcularParticion("GPS-A", 6);
        Instant payload = Instant.now().minusSeconds(60);
        pollConRegistros(List.of(record("GPS-A", part, 0L, payload.toEpochMilli(), payload)));
        when(deserializer.deserialize(anyString(), any(), any(byte[].class)))
                .thenThrow(new RuntimeException("schema inválido"));

        var lectura = lector.leerTelemetria(Set.of("GPS-A"), payload.minusSeconds(30), payload.plusSeconds(30));

        assertTrue(lectura.registrosPorGps().get("GPS-A").isEmpty());
    }

    @Test
    @DisplayName("Sin gpsIds no se crea ningún consumer")
    void testSinGpsIds() {
        var lectura = lector.leerTelemetria(Set.of(), Instant.now().minusSeconds(60), Instant.now());

        assertTrue(lectura.registrosPorGps().isEmpty());
        assertNull(lastProps);
        verifyNoInteractions(consumer);
    }
}
