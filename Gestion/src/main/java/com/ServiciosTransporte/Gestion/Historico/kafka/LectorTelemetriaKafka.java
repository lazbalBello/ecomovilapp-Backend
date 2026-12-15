package com.ServiciosTransporte.Gestion.Historico.kafka;

import com.ServiciosTransporte.Gestion.Excepciones.TimeoutRecorridoException;
import com.ServiciosTransporte.Gestion.Excepciones.ServicioTelemetriaNoDisponibleException;
import com.ServiciosTransporte.Gestion.Excepciones.LimiteEscaneoExcedidoException;
import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.utils.Utils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Slf4j
@Component
public class LectorTelemetriaKafka {

    public static final String TOPIC_TELEMETRIA = "vehiculos-entrada-telemetria";
    public static final int PARTICIONES_ESPERADAS = 6;
    public static final long LIMITE_MAXIMO_ESCANEADOS = 1_000_000L;

    private final String bootstrapServers;
    private final KafkaAvroDeserializer avroDeserializer;
    private final int margenPosteriorMin;
    private final long deadlineMs;

    public LectorTelemetriaKafka(
            @Value("${spring.kafka.bootstrap-servers:${spring.kafka.bootstrap-servers[0]:localhost:9094}}") String bootstrapServers,
            KafkaAvroDeserializer avroDeserializer,
            @Value("${historico.kafka.margen-posterior-min:120}") int margenPosteriorMin,
            @Value("${historico.kafka.deadline-ms:8000}") long deadlineMs) {
        this.bootstrapServers = bootstrapServers;
        this.avroDeserializer = avroDeserializer;
        this.margenPosteriorMin = margenPosteriorMin;
        this.deadlineMs = deadlineMs;
    }

    /**
     * Resultado de la lectura: registros agrupados por gpsId, si la lectura llegó al final de todas
     * las particiones asignadas, y (opcional) la marca del dato más antiguo disponible por gpsId
     * cuando la lectura empieza en el inicio del topic (corte de retención o topic joven) → PARCIAL.
     */
    public record ResultadoLectura(
            Map<String, List<RegistroCrudoTelemetria>> registrosPorGps,
            boolean lecturaCompleta,
            Map<String, Long> datosDesdeMsPorGps
    ) {}

    /**
     * Calcula la partición de un gpsId según el DefaultPartitioner de Kafka (Murmur2).
     */
    public int calcularParticion(String gpsId, int totalParticiones) {
        byte[] keyBytes = gpsId.getBytes(StandardCharsets.UTF_8);
        return Utils.toPositive(Utils.murmur2(keyBytes)) % totalParticiones;
    }

    /**
     * Lee de Kafka los registros correspondientes a los gpsIds solicitados en el rango [desde, hasta].
     * Aplica 10 min de margen anterior y {value #margenPosteriorMin} minutos de margen posterior
     * (configurable) para capturar reenvíos de GPS que estuvieron sin cobertura.
     */
    public ResultadoLectura leerTelemetria(
            Set<String> gpsIds, Instant desde, Instant hasta) {

        if (gpsIds == null || gpsIds.isEmpty()) {
            return new ResultadoLectura(Collections.emptyMap(), true, null);
        }

        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class.getName());
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.CLIENT_ID_CONFIG, "gestion-historico-reader");
        props.put(ConsumerConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5000);
        props.put(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, 4000);
        props.put(ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG, 2097152); // 2 MB
        props.put(ConsumerConfig.FETCH_MAX_BYTES_CONFIG, 4194304);          // 4 MB
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 500);             // acota memoria por poll

        KafkaConsumer<String, byte[]> consumer = null;
        try {
            consumer = crearConsumer(props);

            // Tamaño real del topic (defensa contra particiones creadas/eliminadas tras el despliegue)
            List<PartitionInfo> partitionInfos = consumer.partitionsFor(TOPIC_TELEMETRIA);
            if (partitionInfos == null || partitionInfos.isEmpty()) {
                throw new ServicioTelemetriaNoDisponibleException(
                        "El topic " + TOPIC_TELEMETRIA + " no está disponible en Kafka", null);
            }
            int totalParticionesReales = partitionInfos.size();
            boolean usarTodasLasParticiones = totalParticionesReales != PARTICIONES_ESPERADAS;
            if (usarTodasLasParticiones) {
                log.warn("El topic {} tiene {} particiones (se esperaban {}). Leyendo todas las particiones y filtrando por clave.",
                        TOPIC_TELEMETRIA, totalParticionesReales, PARTICIONES_ESPERADAS);
            }

            // 1. Mapear cada gpsId a su partición (o a todas si el topic no tiene el tamaño esperado)
            Map<Integer, Set<String>> particionAClavesGps = new HashMap<>();
            List<TopicPartition> topicPartitions;
            if (usarTodasLasParticiones) {
                topicPartitions = partitionInfos.stream()
                        .map(pi -> new TopicPartition(TOPIC_TELEMETRIA, pi.partition()))
                        .toList();
                Set<String> todasLasClaves = new HashSet<>(gpsIds);
                for (TopicPartition tp : topicPartitions) {
                    particionAClavesGps.put(tp.partition(), todasLasClaves);
                }
            } else {
                for (String gpsId : gpsIds) {
                    int partition = calcularParticion(gpsId, totalParticionesReales);
                    particionAClavesGps.computeIfAbsent(partition, k -> new HashSet<>()).add(gpsId);
                }
                topicPartitions = particionAClavesGps.keySet().stream()
                        .map(p -> new TopicPartition(TOPIC_TELEMETRIA, p))
                        .toList();
            }

            consumer.assign(topicPartitions);

            Instant desdeMargen = desde.minus(Duration.ofMinutes(10));
            Instant hastaMargen = hasta.plus(Duration.ofMinutes(margenPosteriorMin));

            Map<TopicPartition, Long> timestampsDesde = topicPartitions.stream()
                    .collect(Collectors.toMap(tp -> tp, tp -> desdeMargen.toEpochMilli()));
            Map<TopicPartition, Long> timestampsHasta = topicPartitions.stream()
                    .collect(Collectors.toMap(tp -> tp, tp -> hastaMargen.toEpochMilli()));

            Map<TopicPartition, OffsetAndTimestamp> offsetsDesde = consumer.offsetsForTimes(timestampsDesde);
            Map<TopicPartition, OffsetAndTimestamp> offsetsHasta = consumer.offsetsForTimes(timestampsHasta);
            Map<TopicPartition, Long> endOffsets = consumer.endOffsets(topicPartitions);
            Map<TopicPartition, Long> beginningOffsets = consumer.beginningOffsets(topicPartitions);
            if (endOffsets == null || topicPartitions.stream().anyMatch(tp -> endOffsets.get(tp) == null)) {
                throw new ServicioTelemetriaNoDisponibleException(
                        "Kafka no devolvió los offsets finales de todas las particiones asignadas", null);
            }

            long totalRegistrosAEscanear = 0;
            Map<TopicPartition, Long> startOffsetsPorParticion = new HashMap<>();
            Map<TopicPartition, Long> endOffsetsPorParticion = new HashMap<>();

            for (TopicPartition tp : topicPartitions) {
                OffsetAndTimestamp oatDesde = offsetsDesde.get(tp);
                long startOffset = (oatDesde != null) ? oatDesde.offset() : endOffsets.get(tp);

                OffsetAndTimestamp oatHasta = offsetsHasta.get(tp);
                long endOffset = (oatHasta != null) ? oatHasta.offset() : endOffsets.get(tp);

                if (startOffset > endOffset) {
                    startOffset = endOffset;
                }

                startOffsetsPorParticion.put(tp, startOffset);
                endOffsetsPorParticion.put(tp, endOffset);
                totalRegistrosAEscanear += (endOffset - startOffset);
            }

            if (totalRegistrosAEscanear > LIMITE_MAXIMO_ESCANEADOS) {
                throw new LimiteEscaneoExcedidoException(
                        "El rango solicitado involucra escanear " + totalRegistrosAEscanear +
                                " registros, superando el límite seguro de " + LIMITE_MAXIMO_ESCANEADOS +
                                ". Reduzca la ventana de tiempo o la cantidad de vehículos.");
            }

            // Posicionar cada partición en su offset inicial
            for (TopicPartition tp : topicPartitions) {
                consumer.seek(tp, startOffsetsPorParticion.get(tp));
            }

            Map<String, List<RegistroCrudoTelemetria>> resultado = new HashMap<>();
            for (String gpsId : gpsIds) {
                resultado.put(gpsId, new ArrayList<>());
            }

            long deadline = System.currentTimeMillis() + deadlineMs;
            Set<TopicPartition> particionesPendientes = new HashSet<>(topicPartitions);
            // Datos más antiguos disponibles por gpsId (solo si la partición empieza al principio del topic)
            Map<String, Long> datosDesdeMsPorGps = new HashMap<>();

            while (System.currentTimeMillis() < deadline && !particionesPendientes.isEmpty()) {
                long restante = deadline - System.currentTimeMillis();
                ConsumerRecords<String, byte[]> records = consumer.poll(Duration.ofMillis(Math.min(300, Math.max(1, restante))));

                for (ConsumerRecord<String, byte[]> record : records) {
                    TopicPartition tp = new TopicPartition(record.topic(), record.partition());
                    long finOffset = endOffsetsPorParticion.get(tp);

                    if (record.offset() >= finOffset) {
                        particionesPendientes.remove(tp);
                        continue;
                    }

                    Set<String> targetKeys = particionAClavesGps.get(record.partition());
                    if (targetKeys != null && targetKeys.contains(record.key()) && record.value() != null) {
                        try {
                            TelemetriaVehiculo evento = (TelemetriaVehiculo) avroDeserializer.deserialize(
                                    record.topic(), record.headers(), record.value());
                            RegistroCrudoTelemetria reg = new RegistroCrudoTelemetria(
                                    record.timestamp(), record.offset(), evento);
                            List<RegistroCrudoTelemetria> lista = resultado.get(record.key());
                            if (lista != null) {
                                lista.add(reg);
                                // Señal PARCIAL: la lectura de esta clave empezó en el inicio del topic
                                Long inicio = startOffsetsPorParticion.get(tp);
                                Long comienzo = beginningOffsets != null ? beginningOffsets.get(tp) : null;
                                if (inicio != null && comienzo != null && inicio.equals(comienzo)
                                        && lista.size() == 1
                                        && !datosDesdeMsPorGps.containsKey(record.key())) {
                                    long marcaMs = evento.getTimestamp() != null
                                            ? evento.getTimestamp().toEpochMilli()
                                            : reg.recordTimestamp();
                                    datosDesdeMsPorGps.put(record.key(), marcaMs);
                                }
                            }
                        } catch (Exception e) {
                            log.warn("Error deserializando evento Avro para clave {}: {}", record.key(), e.getMessage());
                        }
                    }
                }

                Iterator<TopicPartition> it = particionesPendientes.iterator();
                while (it.hasNext()) {
                    TopicPartition tp = it.next();
                    long currentPos = consumer.position(tp);
                    if (currentPos >= endOffsetsPorParticion.get(tp)) {
                        consumer.pause(Collections.singleton(tp));
                        it.remove();
                    }
                }

                if (records.isEmpty() && particionesPendientes.isEmpty()) {
                    break;
                }
            }

            if (!particionesPendientes.isEmpty()) {
                throw new TimeoutRecorridoException(
                        "Tiempo de espera agotado leyendo telemetría de Kafka (" + deadlineMs +
                                " ms). Particiones pendientes: " + particionesPendientes);
            }

            return new ResultadoLectura(
                    resultado,
                    true,
                    datosDesdeMsPorGps.isEmpty() ? null : datosDesdeMsPorGps
            );

        } catch (LimiteEscaneoExcedidoException e) {
            throw e;
        } catch (KafkaException e) {
            log.error("Fallo de comunicación con Kafka al consultar telemetría histórica: {}", e.getMessage(), e);
            throw new ServicioTelemetriaNoDisponibleException("No se pudo consultar el topic de telemetría de Kafka", e);
        } catch (TimeoutRecorridoException e) {
            throw e;
        } catch (LinkageError e) {
            log.error("Faltan bibliotecas nativas para descomprimir la telemetría (compresión Snappy de Kafka). " +
                    "El runtime debe incluir gcompat/libstdc++ (Alpine) o usar una imagen base glibc.", e);
            throw new ServicioTelemetriaNoDisponibleException("Faltan bibliotecas nativas para leer la telemetría de Kafka", e);
        } catch (Exception e) {
            log.error("Error inesperado leyendo telemetría de Kafka: {}", e.getMessage(), e);
            throw new ServicioTelemetriaNoDisponibleException("Error interno consultando datos de telemetría", e);
        } finally {
            if (consumer != null) {
                try {
                    consumer.close(Duration.ofSeconds(1));
                } catch (Exception e) {
                    log.warn("Error cerrando KafkaConsumer efímero: {}", e.getMessage());
                }
            }
        }
    }

    /**
     * Punto de extensión para pruebas: permite inyectar un KafkaConsumer de prueba.
     */
    protected KafkaConsumer<String, byte[]> crearConsumer(Properties props) {
        return new KafkaConsumer<>(props);
    }
}
