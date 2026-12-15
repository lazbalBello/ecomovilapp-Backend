package com.ServiciosTransporte.Gestion.Historico.servicio;

import com.ServiciosTransporte.Gestion.Excepciones.*;
import com.ServiciosTransporte.Gestion.Historico.dto.*;
import com.ServiciosTransporte.Gestion.Historico.kafka.LectorTelemetriaKafka;
import com.ServiciosTransporte.Gestion.Historico.kafka.RegistroCrudoTelemetria;
import com.ServiciosTransporte.Gestion.Historico.pipeline.DepuradorPuntos;
import com.ServiciosTransporte.Gestion.Historico.pipeline.DetectorDetenciones;
import com.ServiciosTransporte.Gestion.Historico.pipeline.GeneradorTramos;
import com.ServiciosTransporte.Gestion.Modelos.Vehiculo;
import com.ServiciosTransporte.Gestion.Repositorios.IRepositorioVehiculo;
import jakarta.persistence.EntityNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

@Slf4j
@Service
public class ServicioRecorridoHistorico {

    private static final String VERSION = "1.0.0";
    private static final long MAX_VENTANA_HORAS = 12L;
    private static final long MAX_DIAS_RETENCION = 13L;
    private static final int MAX_VEHICULOS_POR_CONSULTA = 5;
    private static final long TOLERANCIA_HASTA_FUTURO_MIN = 1L;
    private static final int DURACION_MINIMA_DETENCION_MIN_SEG = 5;
    private static final int DURACION_MINIMA_DETENCION_MAX_SEG = 3600;

    @Value("${historico.detenciones.duracion-minima-default-seg:60}")
    private int duracionMinimaDefaultSeg = 60;

    private final Semaphore semaforo = new Semaphore(1);
    private final IRepositorioVehiculo repositorioVehiculo;
    private final LectorTelemetriaKafka lectorKafka;
    private final DepuradorPuntos depuradorPuntos;
    private final DetectorDetenciones detectorDetenciones;
    private final GeneradorTramos generadorTramos;
    private final Executor historicoTaskExecutor;

    public ServicioRecorridoHistorico(
            IRepositorioVehiculo repositorioVehiculo,
            LectorTelemetriaKafka lectorKafka,
            DepuradorPuntos depuradorPuntos,
            DetectorDetenciones detectorDetenciones,
            GeneradorTramos generadorTramos,
            @Qualifier("historicoTaskExecutor") Executor historicoTaskExecutor) {
        this.repositorioVehiculo = repositorioVehiculo;
        this.lectorKafka = lectorKafka;
        this.depuradorPuntos = depuradorPuntos;
        this.detectorDetenciones = detectorDetenciones;
        this.generadorTramos = generadorTramos;
        this.historicoTaskExecutor = historicoTaskExecutor;
    }

    public CompletableFuture<RecorridosHistoricosResponse> consultarRecorridos(ConsultaRecorridoFiltro filtro, String adminId) {
        // 1. Validar parámetros de entrada (antes de tocar el semáforo ni la BD)
        validarParametros(filtro);

        Instant ahora = Instant.now();
        Instant desde = filtro.desde() != null ? filtro.desde() : ahora.minus(Duration.ofHours(filtro.ultimasHoras()));
        Instant hasta = filtro.hasta() != null ? filtro.hasta() : ahora;

        // 1b. Resolver duración mínima de detención efectiva (valida el parámetro)
        int duracionMinimaSeg = resolverDuracionMinimaDetencion(filtro);

        // 2. Resolver vehiculoId -> gpsId ANTES de adquirir el semáforo (no retenerlo en consultas a BD)
        Map<Long, String> mapVehiculoGps = resolverVehiculos(filtro.vehiculos());

        // 3. Adquirir semáforo (no bloqueante)
        if (!semaforo.tryAcquire()) {
            throw new ConsultaRecorridoConcurrenteException(
                    "Ya hay una consulta de recorridos en curso. Reintente en unos segundos.");
        }

        CompletableFuture<RecorridosHistoricosResponse> future;
        try {
            future = CompletableFuture.supplyAsync(() -> {
                try {
                    return ejecutarConsulta(adminId, mapVehiculoGps, desde, hasta, ahora, duracionMinimaSeg);
                } finally {
                    semaforo.release();
                }
            }, historicoTaskExecutor);
        } catch (RejectedExecutionException e) {
            // Executor sin capacidad: liberar el semáforo tomado y responder 429
            semaforo.release();
            throw new ConsultaRecorridoConcurrenteException(
                    "El servidor no tiene capacidad para procesar más consultas históricas en este momento. Reintente en unos segundos.");
        }

        return future.exceptionally(ex -> {
            Throwable causa = ex.getCause() != null ? ex.getCause() : ex;
            if (causa instanceof ConsultaRecorridoConcurrenteException ||
                causa instanceof ParametrosRecorridoInvalidosException ||
                causa instanceof VehiculoSinGpsException ||
                causa instanceof LimiteEscaneoExcedidoException ||
                causa instanceof TimeoutRecorridoException ||
                causa instanceof ServicioTelemetriaNoDisponibleException ||
                causa instanceof EntityNotFoundException) {
                throw (RuntimeException) causa;
            }
            log.error("Error inesperado procesando la consulta de recorridos (vehiculos={})",
                    filtro.vehiculos(), causa);
            throw new ServicioTelemetriaNoDisponibleException("Error procesando la consulta de recorridos", causa);
        });
    }

    private int resolverDuracionMinimaDetencion(ConsultaRecorridoFiltro filtro) {
        Integer solicitada = filtro.duracionMinimaDetencionSeg();
        if (solicitada == null) {
            return duracionMinimaDefaultSeg;
        }
        if (solicitada < DURACION_MINIMA_DETENCION_MIN_SEG || solicitada > DURACION_MINIMA_DETENCION_MAX_SEG) {
            throw new ParametrosRecorridoInvalidosException(
                    "'duracionMinimaDetencionSeg' debe estar entre " + DURACION_MINIMA_DETENCION_MIN_SEG +
                            " y " + DURACION_MINIMA_DETENCION_MAX_SEG + " segundos.");
        }
        return solicitada;
    }

    private Map<Long, String> resolverVehiculos(List<Long> vehiculoIds) {
        Map<Long, String> mapVehiculoGps = new LinkedHashMap<>();
        for (Long vehiculoId : vehiculoIds) {
            Vehiculo vehiculo = repositorioVehiculo.findById(vehiculoId)
                    .orElseThrow(() -> new EntityNotFoundException(
                            "Vehículo con ID " + vehiculoId + " no encontrado."));
            if (vehiculo.getGpsId() == null || vehiculo.getGpsId().isBlank()) {
                throw new VehiculoSinGpsException(
                        "El vehículo " + vehiculoId + " no tiene un dispositivo GPS asignado.");
            }
            mapVehiculoGps.put(vehiculoId, vehiculo.getGpsId());
        }
        return mapVehiculoGps;
    }

    private void validarParametros(ConsultaRecorridoFiltro filtro) {
        if (filtro.vehiculos() == null || filtro.vehiculos().isEmpty()) {
            throw new ParametrosRecorridoInvalidosException("Debe especificar al menos un vehículo.");
        }
        if (filtro.vehiculos().size() > MAX_VEHICULOS_POR_CONSULTA) {
            throw new ParametrosRecorridoInvalidosException(
                    "Máximo " + MAX_VEHICULOS_POR_CONSULTA + " vehículos por consulta.");
        }
        // IDs duplicados o no positivos
        Set<Long> idsUnicos = new HashSet<>();
        for (Long id : filtro.vehiculos()) {
            if (id == null || id <= 0) {
                throw new ParametrosRecorridoInvalidosException(
                        "El ID de vehículo " + id + " no es válido (debe ser un número positivo).");
            }
            if (!idsUnicos.add(id)) {
                throw new ParametrosRecorridoInvalidosException(
                        "ID de vehículo duplicado: " + id + ".");
            }
        }

        boolean tieneRangoExplicito = filtro.desde() != null && filtro.hasta() != null;
        boolean tieneUltimasHoras = filtro.ultimasHoras() != null;

        if (tieneRangoExplicito && tieneUltimasHoras) {
            throw new ParametrosRecorridoInvalidosException(
                    "No se pueden especificar 'desde'/'hasta' y 'ultimasHoras' simultáneamente.");
        }
        if (!tieneRangoExplicito && !tieneUltimasHoras) {
            throw new ParametrosRecorridoInvalidosException(
                    "Debe especificar un rango temporal con 'desde'/'hasta' o con 'ultimasHoras'.");
        }

        Instant ahora = Instant.now();

        // 'hasta' no puede estar en el futuro (salvo pequeña tolerancia de desfase de reloj)
        if (filtro.hasta() != null && filtro.hasta().isAfter(ahora.plus(Duration.ofMinutes(TOLERANCIA_HASTA_FUTURO_MIN)))) {
            throw new ParametrosRecorridoInvalidosException("'hasta' no puede ser posterior al momento actual.");
        }

        if (tieneUltimasHoras) {
            if (filtro.ultimasHoras() < 1 || filtro.ultimasHoras() > MAX_VENTANA_HORAS) {
                throw new ParametrosRecorridoInvalidosException(
                        "'ultimasHoras' debe estar entre 1 y " + MAX_VENTANA_HORAS + ".");
            }
        }

        if (tieneRangoExplicito) {
            if (filtro.desde().isAfter(filtro.hasta())) {
                throw new ParametrosRecorridoInvalidosException("'desde' no puede ser posterior a 'hasta'.");
            }
            Duration ventana = Duration.between(filtro.desde(), filtro.hasta());
            if (ventana.compareTo(Duration.ofHours(MAX_VENTANA_HORAS)) > 0) {
                throw new ParametrosRecorridoInvalidosException(
                        "La ventana temporal no puede superar " + MAX_VENTANA_HORAS + " horas.");
            }
            Instant limiteAntiguo = ahora.minus(Duration.ofDays(MAX_DIAS_RETENCION));
            if (filtro.desde().isBefore(limiteAntiguo)) {
                throw new LimiteEscaneoExcedidoException(
                        "El parámetro 'desde' supera el límite de retención de " + MAX_DIAS_RETENCION +
                                " días. Solo se pueden consultar datos dentro de los últimos " + MAX_DIAS_RETENCION + " días.");
            }
        }
    }

    private RecorridosHistoricosResponse ejecutarConsulta(
            String adminId, Map<Long, String> mapVehiculoGps, Instant desde, Instant hasta, Instant ahora,
            int duracionMinimaDetencionSeg) {

        long inicioMs = System.currentTimeMillis();

        Set<String> gpsIds = new HashSet<>(mapVehiculoGps.values());

        // 2. Leer de Kafka
        LectorTelemetriaKafka.ResultadoLectura lectura = lectorKafka.leerTelemetria(gpsIds, desde, hasta);
        Map<String, List<RegistroCrudoTelemetria>> datosCrudos = lectura.registrosPorGps();
        Map<String, Long> datosDesdeMsPorGps = lectura.datosDesdeMsPorGps();

        // 3. Procesar cada vehículo a través del pipeline
        List<RecorridoVehiculoResponse> respuestas = new ArrayList<>();

        for (Map.Entry<Long, String> entry : mapVehiculoGps.entrySet()) {
            Long vehiculoId = entry.getKey();
            String gpsId = entry.getValue();
            List<RegistroCrudoTelemetria> registros = datosCrudos.getOrDefault(gpsId, List.of());

            // Pipeline: Depurar
            DepuradorPuntos.ResultadoDepuracion depurado = depuradorPuntos.depurar(registros, desde, hasta);

            Long datosDesdeMs = datosDesdeMsPorGps != null ? datosDesdeMsPorGps.get(gpsId) : null;
            Long datosDesdeSeg = datosDesdeMs != null ? datosDesdeMs / 1000L : null;
            boolean datosDesdeDentroDeVentana = datosDesdeSeg != null
                    && datosDesdeSeg > desde.getEpochSecond()
                    && datosDesdeSeg <= hasta.getEpochSecond();

            if (registros.isEmpty() || depurado.puntos().isEmpty()) {
                respuestas.add(new RecorridoVehiculoResponse(
                        vehiculoId,
                        EstadoRecorrido.SIN_DATOS,
                        depurado.intervaloReporteSeg(),
                        0,
                        0.0,
                        new ResumenRecorridoDto(0, 0, 0, 0, 0),
                        List.of(),
                        List.of(),
                        datosDesdeSeg
                ));
                continue;
            }

            // Pipeline: Detectar detenciones y colapsar nubes
            DetectorDetenciones.ResultadoDetenciones detenciones =
                    detectorDetenciones.detectar(depurado.puntos(), depurado.intervaloReporteSeg(),
                            duracionMinimaDetencionSeg);

            // Pipeline: Generar tramos y resumen
            GeneradorTramos.ResultadoTramos tramos = generadorTramos.generar(
                    detenciones.puntosColapsados(),
                    detenciones.detenciones(),
                    depurado.intervaloReporteSeg(),
                    depurado.puntos().size()
            );

            EstadoRecorrido estado = datosDesdeDentroDeVentana ? EstadoRecorrido.PARCIAL : EstadoRecorrido.COMPLETO;

            respuestas.add(new RecorridoVehiculoResponse(
                    vehiculoId,
                    estado,
                    depurado.intervaloReporteSeg(),
                    depurado.puntosConHoraCorregida(),
                    depurado.porcentajeHoraCorregida(),
                    tramos.resumen(),
                    tramos.tramos(),
                    detenciones.detenciones(),
                    datosDesdeSeg
            ));
        }

        long duracionMs = System.currentTimeMillis() - inicioMs;
        int totalPuntos = respuestas.stream()
                .mapToInt(r -> r.resumen() != null ? r.resumen().puntosTotales() : 0)
                .sum();

        log.info("AUDIT_HISTORICO: admin={}, vehiculos={}, desde={}, hasta={}, puntosRetornados={}, duracionMs={}",
                adminId != null ? adminId : "desconocido", mapVehiculoGps.keySet(), desde, hasta, totalPuntos, duracionMs);

        return new RecorridosHistoricosResponse(
                VERSION,
                ahora.getEpochSecond(),
                desde.getEpochSecond(),
                hasta.getEpochSecond(),
                "KAFKA",
                respuestas
        );
    }
}
