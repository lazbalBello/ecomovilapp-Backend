package com.ServiciosTransporte.Gestion.Historico.servicio;

import com.ServiciosTransporte.Gestion.Excepciones.ConsultaRecorridoConcurrenteException;
import com.ServiciosTransporte.Gestion.Excepciones.GlobalExceptionHandler;
import com.ServiciosTransporte.Gestion.Excepciones.LimiteEscaneoExcedidoException;
import com.ServiciosTransporte.Gestion.Excepciones.ParametrosRecorridoInvalidosException;
import com.ServiciosTransporte.Gestion.Excepciones.ServicioTelemetriaNoDisponibleException;
import com.ServiciosTransporte.Gestion.Excepciones.TimeoutRecorridoException;
import com.ServiciosTransporte.Gestion.Excepciones.VehiculoSinGpsException;
import com.ServiciosTransporte.Gestion.Historico.dto.ConsultaRecorridoFiltro;
import com.ServiciosTransporte.Gestion.Historico.dto.EstadoRecorrido;
import com.ServiciosTransporte.Gestion.Historico.dto.RecorridosHistoricosResponse;
import com.ServiciosTransporte.Gestion.Historico.kafka.LectorTelemetriaKafka;
import com.ServiciosTransporte.Gestion.Historico.kafka.RegistroCrudoTelemetria;
import com.ServiciosTransporte.Gestion.Historico.pipeline.DetectorDetenciones;
import com.ServiciosTransporte.Gestion.Historico.pipeline.DepuradorPuntos;
import com.ServiciosTransporte.Gestion.Historico.pipeline.GeneradorTramos;
import com.ServiciosTransporte.Gestion.Modelos.Vehiculo;
import com.ServiciosTransporte.Gestion.Repositorios.IRepositorioVehiculo;
import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.WebRequest;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Pruebas de integración y casos borde del flujo de consulta de recorridos históricos:
 * valida el acoplamiento Servicio + Pipeline + GlobalExceptionHandler sin requerir infraestructura real.
 */
@ExtendWith(MockitoExtension.class)
class HistoricoIntegrationTest {

    private static final double LAT_BASE = 20.65300;
    private static final double LON_BASE = -80.12340;

    @Mock
    private IRepositorioVehiculo repositorioVehiculo;
    @Mock
    private LectorTelemetriaKafka lectorTelemetria;
    @Mock
    private WebRequest webRequest;

    private ServicioRecorridoHistorico servicio;
    private GlobalExceptionHandler handler;
    private Instant base;

    @BeforeEach
    void setUp() {
        DepuradorPuntos depuradorPuntos = new DepuradorPuntos();
        ReflectionTestUtils.setField(depuradorPuntos, "minLat", 19.8);
        ReflectionTestUtils.setField(depuradorPuntos, "maxLat", 23.5);
        ReflectionTestUtils.setField(depuradorPuntos, "minLon", -85.0);
        ReflectionTestUtils.setField(depuradorPuntos, "maxLon", -74.0);

        // Executor directo para determinismo: el CompletableFuture se ejecuta en el hilo de la prueba
        servicio = new ServicioRecorridoHistorico(
                repositorioVehiculo, lectorTelemetria, depuradorPuntos,
                new DetectorDetenciones(), new GeneradorTramos(), Runnable::run);
        handler = new GlobalExceptionHandler();
        base = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS).minusSeconds(1800);
        lenient().when(webRequest.getDescription(false)).thenReturn("uri=/api/v1/admin/recorridos");
    }

    private Vehiculo vehiculo(Long id, String gpsId) {
        Vehiculo v = new Vehiculo();
        v.setId(id);
        v.setMatricula("B00" + id);
        v.setGpsId(gpsId);
        return v;
    }

    private RegistroCrudoTelemetria registro(long recordTsMs, double lat, double lon) {
        TelemetriaVehiculo evento = TelemetriaVehiculo.newBuilder()
                .setVehicleId("GPS-TEST")
                .setLatitude(lat)
                .setLongitude(lon)
                .setSpeed(0.0)
                .build();
        return new RegistroCrudoTelemetria(recordTsMs, 0L, evento);
    }

    private Map<String, List<RegistroCrudoTelemetria>> trazaVehiculo(String gpsId, int cantidad) {
        List<RegistroCrudoTelemetria> registros = new java.util.ArrayList<>();
        for (int i = 0; i < cantidad; i++) {
            registros.add(registro(base.plusSeconds(i * 60L).toEpochMilli(),
                    LAT_BASE + i * 50.0 / 111_320.0, LON_BASE));
        }
        return Map.of(gpsId, registros);
    }

    @AfterEach
    void tearDown() {
    }

    @Test
    @DisplayName("1. Caso borde hasta = ahora: resuelve endOffsets sin NPE y responde SIN_DATOS")
    void testHastaIgualAhoraSinNpe() {
        when(repositorioVehiculo.findById(1L)).thenReturn(java.util.Optional.of(vehiculo(1L, "GPS-A")));
        when(lectorTelemetria.leerTelemetria(anySet(), any(), any()))
                .thenReturn(new LectorTelemetriaKafka.ResultadoLectura(Collections.emptyMap(), true, null));

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base, Instant.now(), null);

        RecorridosHistoricosResponse response = servicio.consultarRecorridos(filtro, "admin-test").join();

        assertEquals(1, response.vehiculos().size());
        assertEquals(EstadoRecorrido.SIN_DATOS, response.vehiculos().get(0).estado());
        assertEquals("KAFKA", response.fuente());
    }

    @Test
    @DisplayName("2. Caso borde desde fuera de rango (15 días) -> HTTP 422")
    void testDesdeFueraDeRango422() {
        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base.minusSeconds(15L * 24 * 3600), base.minusSeconds(15L * 24 * 3600).plusSeconds(6 * 3600), null);

        LimiteEscaneoExcedidoException ex = assertThrows(LimiteEscaneoExcedidoException.class,
                () -> servicio.consultarRecorridos(filtro, "admin-test"));
        ResponseEntity<?> respuesta = handler.handleLimiteEscaneo(ex, webRequest);
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, respuesta.getStatusCode());
    }

    @Test
    @DisplayName("3. Vehículo sin GPS -> HTTP 422")
    void testVehiculoSinGps422() {
        when(repositorioVehiculo.findById(1L)).thenReturn(java.util.Optional.of(vehiculo(1L, null)));

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base, base.plusSeconds(600), null);

        VehiculoSinGpsException ex = assertThrows(VehiculoSinGpsException.class,
                () -> servicio.consultarRecorridos(filtro, "admin-test"));

        ResponseEntity<?> respuesta = handler.handleVehiculoSinGps(ex, webRequest);
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, respuesta.getStatusCode());
    }

    @Test
    @DisplayName("4. Vehículo inexistente (9999) -> HTTP 404")
    void testVehiculoInexistente404() {
        when(repositorioVehiculo.findById(9999L)).thenReturn(java.util.Optional.empty());

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(9999L), base, base.plusSeconds(600), null);

        jakarta.persistence.EntityNotFoundException ex = assertThrows(
                jakarta.persistence.EntityNotFoundException.class,
                () -> servicio.consultarRecorridos(filtro, "admin-test"));

        ResponseEntity<?> respuesta = handler.handlerEntityNotfoundException(ex, webRequest);
        assertEquals(HttpStatus.NOT_FOUND, respuesta.getStatusCode());
    }

    @Test
    @DisplayName("5. Exclusión mutua de parámetros: ultimasHoras y desde/hasta -> HTTP 400")
    void testExclusionMutua400() {
        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base, base.plusSeconds(600), 6);

        ParametrosRecorridoInvalidosException ex = assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtro, "admin-test"));
        ResponseEntity<?> respuesta = handler.handleParametrosInvalidos(ex, webRequest);
        assertEquals(HttpStatus.BAD_REQUEST, respuesta.getStatusCode());
    }

    @Test
    @DisplayName("6. Múltiples vehículos: 3 vehículos procesados en una sola pasada")
    void testMultiplesVehiculosUnaSolaPasada() {
        when(repositorioVehiculo.findById(1L)).thenReturn(java.util.Optional.of(vehiculo(1L, "GPS-A")));
        when(repositorioVehiculo.findById(2L)).thenReturn(java.util.Optional.of(vehiculo(2L, "GPS-B")));
        when(repositorioVehiculo.findById(3L)).thenReturn(java.util.Optional.of(vehiculo(3L, "GPS-C")));
        when(lectorTelemetria.leerTelemetria(anySet(), any(), any())).thenAnswer(inv -> {
            Set<String> gpsIds = inv.getArgument(0);
            Map<String, List<RegistroCrudoTelemetria>> datos = new HashMap<>();
            gpsIds.forEach(gps -> datos.put(gps, List.of(
                    registro(base.toEpochMilli(), LAT_BASE, LON_BASE),
                    registro(base.plusSeconds(60).toEpochMilli(), LAT_BASE + 50.0 / 111_320.0, LON_BASE))));
            return new LectorTelemetriaKafka.ResultadoLectura(datos, true, null);
        });

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L, 2L, 3L), base, base.plusSeconds(600), null);

        RecorridosHistoricosResponse response = servicio.consultarRecorridos(filtro, "admin-test").join();

        assertEquals(3, response.vehiculos().size());
        assertEquals(1L, response.vehiculos().get(0).vehiculoId());
        assertEquals(2L, response.vehiculos().get(1).vehiculoId());
        assertEquals(3L, response.vehiculos().get(2).vehiculoId());
        response.vehiculos().forEach(v -> assertEquals(EstadoRecorrido.COMPLETO, v.estado()));
    }

    @Test
    @DisplayName("7. Concurrencia: segunda consulta en curso -> HTTP 429 con Retry-After: 5")
    void testConcurrenciaSemáforo429() throws Exception {
        Executor executorUnHilo = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "historico-test");
            t.setDaemon(true);
            return t;
        });
        ServicioRecorridoHistorico servicioConcurrencia = new ServicioRecorridoHistorico(
                repositorioVehiculo, lectorTelemetria, new DepuradorPuntos(),
                new DetectorDetenciones(), new GeneradorTramos(), executorUnHilo);

        CountDownLatch lectorEnEjecucion = new CountDownLatch(1);
        CountDownLatch liberar = new CountDownLatch(1);
        when(repositorioVehiculo.findById(1L)).thenReturn(java.util.Optional.of(vehiculo(1L, "GPS-A")));
        when(lectorTelemetria.leerTelemetria(anySet(), any(), any())).thenAnswer(inv -> {
            lectorEnEjecucion.countDown();
            assertTrue(liberar.await(5, TimeUnit.SECONDS));
            return new LectorTelemetriaKafka.ResultadoLectura(Collections.emptyMap(), true, null);
        });

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base, base.plusSeconds(600), null);
        java.util.concurrent.CompletableFuture<RecorridosHistoricosResponse> primera =
                servicioConcurrencia.consultarRecorridos(filtro, "admin-test");

        assertTrue(lectorEnEjecucion.await(5, TimeUnit.SECONDS),
                "La primera consulta debe estar en curso (ocupando el semáforo)");

        ConsultaRecorridoConcurrenteException ex = assertThrows(ConsultaRecorridoConcurrenteException.class,
                () -> servicioConcurrencia.consultarRecorridos(filtro, "admin-test"));

        ResponseEntity<?> respuesta = handler.handleConsultaConcurrente(ex, webRequest);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, respuesta.getStatusCode());
        assertEquals("5", respuesta.getHeaders().getFirst("Retry-After"));

        liberar.countDown();
        primera.join();
    }

    @Test
    @DisplayName("8. Liberación de semáforo tras timeout de Kafka: la siguiente consulta procede")
    void testLiberacionSemaforoTrasTimeout() {
        when(repositorioVehiculo.findById(1L)).thenReturn(java.util.Optional.of(vehiculo(1L, "GPS-A")));
        when(lectorTelemetria.leerTelemetria(anySet(), any(), any()))
                .thenThrow(new ServicioTelemetriaNoDisponibleException(
                        "Simulated timeout", new RuntimeException()))
                .thenReturn(new LectorTelemetriaKafka.ResultadoLectura(Collections.emptyMap(), true, null));

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base, base.plusSeconds(600), null);

        CompletionException ce = assertThrows(CompletionException.class,
                () -> servicio.consultarRecorridos(filtro, "admin-test").join());
        assertTrue(ce.getCause() instanceof ServicioTelemetriaNoDisponibleException);

        ResponseEntity<?> respuesta = handler.handleTelemetriaNoDisponible(
                (ServicioTelemetriaNoDisponibleException) ce.getCause(), webRequest);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, respuesta.getStatusCode());

        // El semáforo debe quedar libre: el reintento se procesa sin 429
        RecorridosHistoricosResponse reintento = servicio.consultarRecorridos(filtro, "admin-test").join();
        assertEquals(1, reintento.vehiculos().size());
        assertEquals(EstadoRecorrido.SIN_DATOS, reintento.vehiculos().get(0).estado());
    }

    @Test
    @DisplayName("9. 'hasta' en el futuro -> HTTP 400 (sin tocar Kafka ni el semáforo)")
    void testHastaEnFuturo400() {
        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base, Instant.now().plusSeconds(2L * 3600), null);

        ParametrosRecorridoInvalidosException ex = assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtro, "admin-test"));
        ResponseEntity<?> respuesta = handler.handleParametrosInvalidos(ex, webRequest);
        assertEquals(HttpStatus.BAD_REQUEST, respuesta.getStatusCode());
    }

    @Test
    @DisplayName("10. IDs de vehículo duplicados -> HTTP 400")
    void testIdsDuplicados400() {
        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L, 1L), base, base.plusSeconds(600), null);

        ParametrosRecorridoInvalidosException ex = assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtro, "admin-test"));
        ResponseEntity<?> respuesta = handler.handleParametrosInvalidos(ex, webRequest);
        assertEquals(HttpStatus.BAD_REQUEST, respuesta.getStatusCode());
    }

    @Test
    @DisplayName("11. ID de vehículo no positivo (0) -> HTTP 400")
    void testIdNoPositivo400() {
        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(0L), base, base.plusSeconds(600), null);

        ParametrosRecorridoInvalidosException ex = assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtro, "admin-test"));
        ResponseEntity<?> respuesta = handler.handleParametrosInvalidos(ex, webRequest);
        assertEquals(HttpStatus.BAD_REQUEST, respuesta.getStatusCode());
    }

    @Test
    @DisplayName("12. Executor sin capacidad: HTTP 429 y semáforo liberado (no hay fuga de permisos)")
    void testExecutorRechazoLiberaSemaforo429() {
        Executor rechazador = r -> {
            throw new RejectedExecutionException("Executor sin capacidad");
        };
        ServicioRecorridoHistorico servicioRechazo = new ServicioRecorridoHistorico(
                repositorioVehiculo, lectorTelemetria, new DepuradorPuntos(),
                new DetectorDetenciones(), new GeneradorTramos(), rechazador);
        when(repositorioVehiculo.findById(1L)).thenReturn(java.util.Optional.of(vehiculo(1L, "GPS-A")));

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base, base.plusSeconds(600), null);

        ConsultaRecorridoConcurrenteException ex = assertThrows(ConsultaRecorridoConcurrenteException.class,
                () -> servicioRechazo.consultarRecorridos(filtro, "admin-test"));
        ResponseEntity<?> respuesta = handler.handleConsultaConcurrente(ex, webRequest);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, respuesta.getStatusCode());

        Semaphore semaforo = (Semaphore) ReflectionTestUtils.getField(servicioRechazo, "semaforo");
        assertEquals(1, semaforo.availablePermits(), "El permiso del semáforo no debe haberse fugado");
    }

    @Test
    @DisplayName("13. Corte de retención: lectura parcial -> estado PARCIAL con datosDesdeSeg")
    void testLecturaParcialDevuelveDatosDesdeSeg() {
        when(repositorioVehiculo.findById(1L)).thenReturn(java.util.Optional.of(vehiculo(1L, "GPS-A")));
        List<RegistroCrudoTelemetria> registros = List.of(
                registro(base.plusSeconds(60).toEpochMilli(), LAT_BASE, LON_BASE));
        Map<String, Long> datosDesde = new HashMap<>();
        datosDesde.put("GPS-A", base.plusSeconds(30).toEpochMilli());
        when(lectorTelemetria.leerTelemetria(anySet(), any(), any()))
                .thenReturn(new LectorTelemetriaKafka.ResultadoLectura(
                        Map.of("GPS-A", registros), true, datosDesde));

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base, base.plusSeconds(600), null);

        RecorridosHistoricosResponse response = servicio.consultarRecorridos(filtro, "admin-test").join();
        assertEquals(1, response.vehiculos().size());
        assertEquals(EstadoRecorrido.PARCIAL, response.vehiculos().get(0).estado());
        assertEquals(base.plusSeconds(30).getEpochSecond(), response.vehiculos().get(0).datosDesdeSeg());
    }

    @Test
    @DisplayName("14. Dato más antiguo después de 'hasta' -> SIN_DATOS con datosDesdeSeg informativo")
    void testSinDatosPeroConDatosDesdeSeg() {
        when(repositorioVehiculo.findById(1L)).thenReturn(java.util.Optional.of(vehiculo(1L, "GPS-A")));
        Map<String, Long> datosDesde = new HashMap<>();
        datosDesde.put("GPS-A", base.plusSeconds(900).toEpochMilli());
        when(lectorTelemetria.leerTelemetria(anySet(), any(), any()))
                .thenReturn(new LectorTelemetriaKafka.ResultadoLectura(
                        Collections.emptyMap(), true, datosDesde));

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                List.of(1L), base, base.plusSeconds(600), null);

        RecorridosHistoricosResponse response = servicio.consultarRecorridos(filtro, "admin-test").join();
        assertEquals(1, response.vehiculos().size());
        assertEquals(EstadoRecorrido.SIN_DATOS, response.vehiculos().get(0).estado());
        assertEquals(base.plusSeconds(900).getEpochSecond(), response.vehiculos().get(0).datosDesdeSeg());
    }

    @Test
    @DisplayName("15. Timeout de lectura de Kafka -> HTTP 504")
    void testTimeoutRecorrido504() {
        TimeoutRecorridoException ex = new TimeoutRecorridoException("Simulado: deadline agotado");
        ResponseEntity<?> respuesta = handler.handleTimeoutRecorrido(ex, webRequest);
        assertEquals(HttpStatus.GATEWAY_TIMEOUT, respuesta.getStatusCode());
    }
}
