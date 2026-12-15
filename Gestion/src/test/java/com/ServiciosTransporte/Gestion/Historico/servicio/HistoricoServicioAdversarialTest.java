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
import com.ServiciosTransporte.Gestion.Historico.support.TrazasDePrueba;
import com.ServiciosTransporte.Gestion.Modelos.Vehiculo;
import com.ServiciosTransporte.Gestion.Repositorios.IRepositorioVehiculo;
import jakarta.persistence.EntityNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.WebRequest;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class HistoricoServicioAdversarialTest {

    @Mock private IRepositorioVehiculo repositorio;
    @Mock private LectorTelemetriaKafka lector;
    @Mock private WebRequest webRequest;

    private ServicioRecorridoHistorico servicio;
    private GlobalExceptionHandler handler;
    private Instant base;

    @BeforeEach
    void setUp() {
        servicio = new ServicioRecorridoHistorico(
                repositorio, lector, TrazasDePrueba.depurador(),
                new com.ServiciosTransporte.Gestion.Historico.pipeline.DetectorDetenciones(),
                new com.ServiciosTransporte.Gestion.Historico.pipeline.GeneradorTramos(),
                Runnable::run);
        handler = new GlobalExceptionHandler();
        base = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(3600);
        lenient().when(webRequest.getDescription(false)).thenReturn("uri=/api/v1/admin/recorridos");
    }

    private Vehiculo vehiculo(Long id, String gps) {
        Vehiculo v = new Vehiculo();
        v.setId(id);
        v.setMatricula("M-" + id);
        v.setGpsId(gps);
        return v;
    }

    private ConsultaRecorridoFiltro filtro(List<Long> ids, Instant desde, Instant hasta) {
        return new ConsultaRecorridoFiltro(ids, desde, hasta, null);
    }

    private ConsultaRecorridoFiltro filtroHoras(List<Long> ids, int horas) {
        return new ConsultaRecorridoFiltro(ids, null, null, horas);
    }

    private void conVehiculos(int cantidad) {
        for (long i = 1; i <= cantidad; i++) {
            when(repositorio.findById(i)).thenReturn(Optional.of(vehiculo(i, "GPS-" + i)));
        }
        lenient().when(lector.leerTelemetria(anySet(), any(), any())).thenAnswer(inv -> {
            Set<String> gps = inv.getArgument(0);
            java.util.Map<String, List<RegistroCrudoTelemetria>> datos = new java.util.HashMap<>();
            gps.forEach(k -> datos.put(k, List.of()));
            return new LectorTelemetriaKafka.ResultadoLectura(datos, true, null);
        });
    }

    @Test
    @DisplayName("Ventana de 12 h 30 m se rechaza: toHours() truncaba y la dejaba pasar")
    void testVentanaDoceHorasYMediaRechazada() {
        Instant inicio = Instant.now().minusSeconds(13 * 3600);
        Instant fin = inicio.plus(Duration.ofHours(12).plusMinutes(30));
        ParametrosRecorridoInvalidosException ex = assertThrows(
                ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtro(List.of(1L), inicio, fin), "admin"));

        assertEquals(HttpStatus.BAD_REQUEST, handler.handleParametrosInvalidos(ex, webRequest).getStatusCode());
        verifyNoInteractions(lector);
    }

    @Test
    @DisplayName("Ventana de 11 h 59 m se acepta")
    void testVentanaCasiDoceHorasAceptada() {
        conVehiculos(1);
        Instant inicio = Instant.now().minusSeconds(12 * 3600 + 60);
        Instant fin = inicio.plus(Duration.ofHours(11).plusMinutes(59));

        var response = servicio.consultarRecorridos(filtro(List.of(1L), inicio, fin), "admin").join();

        assertEquals(1, response.vehiculos().size());
        verify(lector).leerTelemetria(anySet(), any(), any());
    }

    @Test
    @DisplayName("Más de 5 vehículos, lista vacía y lista nula -> 400 sin consultar repositorio")
    void testLimitesDeVehiculos() {
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtro(List.of(), base, base.plusSeconds(60)), "admin"));
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtro(null, base, base.plusSeconds(60)), "admin"));
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(
                        filtro(List.of(1L, 2L, 3L, 4L, 5L, 6L), base, base.plusSeconds(60)), "admin"));
        verifyNoInteractions(repositorio, lector);
    }

    @Test
    @DisplayName("Parámetros temporales inválidos -> 400")
    void testParametrosTemporalesInvalidos() {
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(new ConsultaRecorridoFiltro(List.of(1L), null, null, null), "admin"));
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(new ConsultaRecorridoFiltro(List.of(1L), base, base, 3), "admin"));
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtro(List.of(1L), base.plusSeconds(60), base), "admin"));
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtroHoras(List.of(1L), 0), "admin"));
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(filtroHoras(List.of(1L), 13), "admin"));
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(
                        filtro(List.of(1L), base, Instant.now().plusSeconds(3600)), "admin"));
        verifyNoInteractions(repositorio, lector);
    }

    @Test
    @DisplayName("duracionMinimaDetencionSeg fuera de 5..3600 -> 400 sin tocar repositorio ni Kafka")
    void testDuracionMinimaFueraDeRango() {
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(
                        new ConsultaRecorridoFiltro(List.of(1L), base, base.plusSeconds(60), null, 4), "admin"));
        assertThrows(ParametrosRecorridoInvalidosException.class,
                () -> servicio.consultarRecorridos(
                        new ConsultaRecorridoFiltro(List.of(1L), base, base.plusSeconds(60), null, 3601), "admin"));
        verifyNoInteractions(repositorio, lector);
    }

    @Test
    @DisplayName("Vehículo inexistente -> 404; sin GPS -> 422; ambos sin adquirir semáforo")
    void testVehiculosInvalidos() {
        when(repositorio.findById(99L)).thenReturn(Optional.empty());
        when(repositorio.findById(100L)).thenReturn(Optional.of(vehiculo(100L, "   ")));

        var noEncontrado = assertThrows(EntityNotFoundException.class,
                () -> servicio.consultarRecorridos(filtro(List.of(99L), base, base.plusSeconds(60)), "admin"));
        var sinGps = assertThrows(VehiculoSinGpsException.class,
                () -> servicio.consultarRecorridos(filtro(List.of(100L), base, base.plusSeconds(60)), "admin"));

        assertEquals(HttpStatus.NOT_FOUND, handler.handlerEntityNotfoundException(noEncontrado, webRequest).getStatusCode());
        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, handler.handleVehiculoSinGps(sinGps, webRequest).getStatusCode());
        assertEquals(1, ((Semaphore) ReflectionTestUtils.getField(servicio, "semaforo")).availablePermits());
        verifyNoInteractions(lector);
    }

    @Test
    @DisplayName("desde anterior a 13 días -> 422")
    void testFueraDeRetencion() {
        Instant antiguo = Instant.now().minus(Duration.ofDays(14));

        var ex = assertThrows(LimiteEscaneoExcedidoException.class,
                () -> servicio.consultarRecorridos(
                        filtro(List.of(1L), antiguo, antiguo.plusSeconds(60)), "admin"));

        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY,
                handler.handleLimiteEscaneo(ex, webRequest).getStatusCode());
    }

    @Test
    @DisplayName(" El lector recibe exactamente los gpsId resueltos y la ventana calculada")
    void testPasaGpsIdsYVentanaAlLector() {
        conVehiculos(2);

        servicio.consultarRecorridos(filtro(List.of(1L, 2L), base, base.plusSeconds(600)), "admin").join();

        verify(lector).leerTelemetria(eq(Set.of("GPS-1", "GPS-2")), eq(base), eq(base.plusSeconds(600)));
    }

    @Test
    @DisplayName("ultimasHoras calcula la ventana respecto a ahora y no cachea nada el servicio")
    void testUltimasHoras() {
        conVehiculos(1);

        var response = servicio.consultarRecorridos(filtroHoras(List.of(1L), 6), "admin").join();

        assertEquals("KAFKA", response.fuente());
        assertEquals("1.0.0", response.version());
        assertTrue(Math.abs(response.generadoEn() - Instant.now().getEpochSecond()) <= 2);
        assertEquals(EstadoRecorrido.SIN_DATOS, response.vehiculos().get(0).estado());
        verify(lector).leerTelemetria(eq(Set.of("GPS-1")), any(), any());
    }

    @Test
    @DisplayName("PARCIAL solo cuando el dato más antiguo cae dentro de la ventana")
    void testEstadosSegunDatoMasAntiguo() {
        when(repositorio.findById(1L)).thenReturn(Optional.of(vehiculo(1L, "GPS-1")));
        when(repositorio.findById(2L)).thenReturn(Optional.of(vehiculo(2L, "GPS-2")));
        when(repositorio.findById(3L)).thenReturn(Optional.of(vehiculo(3L, "GPS-3")));
        List<RegistroCrudoTelemetria> registro = List.of(
                TrazasDePrueba.registro("GPS-1", 0, base.plusSeconds(30), TrazasDePrueba.LAT, TrazasDePrueba.LON));
        when(lector.leerTelemetria(anySet(), any(), any())).thenAnswer(inv -> {
            Set<String> gps = inv.getArgument(0);
            Map<String, List<RegistroCrudoTelemetria>> datos = new java.util.HashMap<>();
            datos.put("GPS-1", registro);
            datos.put("GPS-2", List.of());
            datos.put("GPS-3", List.of());
            Map<String, Long> desdeMs = Map.of(
                    "GPS-1", base.plusSeconds(30).toEpochMilli(),
                    "GPS-2", base.minusSeconds(30).toEpochMilli(),
                    "GPS-3", base.plusSeconds(900).toEpochMilli());
            return new LectorTelemetriaKafka.ResultadoLectura(datos, true, desdeMs);
        });

        var response = servicio.consultarRecorridos(
                filtro(List.of(1L, 2L, 3L), base, base.plusSeconds(600)), "admin").join();

        assertEquals(EstadoRecorrido.PARCIAL, response.vehiculos().get(0).estado());
        assertEquals(EstadoRecorrido.SIN_DATOS, response.vehiculos().get(1).estado());
        assertEquals(EstadoRecorrido.SIN_DATOS, response.vehiculos().get(2).estado());
        assertEquals(base.plusSeconds(30).getEpochSecond(), response.vehiculos().get(0).datosDesdeSeg());
    }

    @Test
    @DisplayName("Fallo asíncrono de Kafka se mantiene como 503/504 tras la excepción del future")
    void testErroresAsincronosSeMapean() {
        conVehiculos(2);
        when(lector.leerTelemetria(anySet(), any(), any()))
                .thenThrow(new TimeoutRecorridoException("timeout"))
                .thenThrow(new ServicioTelemetriaNoDisponibleException("caído", null));

        var timeout = assertThrows(CompletionException.class,
                () -> servicio.consultarRecorridos(filtro(List.of(1L), base, base.plusSeconds(60)), "admin").join());
        assertTrue(timeout.getCause() instanceof TimeoutRecorridoException);
        assertEquals(HttpStatus.GATEWAY_TIMEOUT,
                handler.handleTimeoutRecorrido((TimeoutRecorridoException) timeout.getCause(), webRequest).getStatusCode());

        var caida = assertThrows(CompletionException.class,
                () -> servicio.consultarRecorridos(filtro(List.of(2L), base, base.plusSeconds(60)), "admin").join());
        assertTrue(caida.getCause() instanceof ServicioTelemetriaNoDisponibleException);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, handler.handleTelemetriaNoDisponible(
                (ServicioTelemetriaNoDisponibleException) caida.getCause(), webRequest).getStatusCode());
        assertEquals(1, ((Semaphore) ReflectionTestUtils.getField(servicio, "semaforo")).availablePermits());
    }

    @Test
    @DisplayName("RejectedExecutionException libera el permiso y responde 429")
    void testRechazoDelExecutorLiberaSemaforo() {
        var servicioRechazado = new ServicioRecorridoHistorico(
                repositorio, lector, TrazasDePrueba.depurador(),
                new com.ServiciosTransporte.Gestion.Historico.pipeline.DetectorDetenciones(),
                new com.ServiciosTransporte.Gestion.Historico.pipeline.GeneradorTramos(),
                r -> { throw new RejectedExecutionException("sin capacidad"); });
        when(repositorio.findById(1L)).thenReturn(Optional.of(vehiculo(1L, "GPS-1")));

        var ex = assertThrows(ConsultaRecorridoConcurrenteException.class,
                () -> servicioRechazado.consultarRecorridos(
                        filtro(List.of(1L), base, base.plusSeconds(60)), "admin"));

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, handler.handleConsultaConcurrente(ex, webRequest).getStatusCode());
        assertEquals(1, ((Semaphore) ReflectionTestUtils.getField(servicioRechazado, "semaforo")).availablePermits());
    }

    @Test
    @DisplayName("Sin datos devuelve resumen y listas vacías, no null")
    void testSinDatosEstructuraCompleta() {
        conVehiculos(1);

        var response = servicio.consultarRecorridos(
                filtro(List.of(1L), base, base.plusSeconds(60)), "admin").join();
        var vehiculo = response.vehiculos().get(0);

        assertEquals(0.0, vehiculo.resumen().distanciaM());
        assertEquals(0, vehiculo.resumen().puntosTotales());
        assertTrue(vehiculo.tramos().isEmpty());
        assertTrue(vehiculo.detenciones().isEmpty());
        assertNull(vehiculo.datosDesdeSeg());
        assertNotSame(Collections.emptyList(), vehiculo.tramos());
    }
}
