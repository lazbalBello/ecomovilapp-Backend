package com.ServiciosTransporte.Gestion.Historico;

import com.ServiciosTransporte.Gestion.Historico.dto.ConsultaRecorridoFiltro;
import com.ServiciosTransporte.Gestion.Historico.dto.EstadoRecorrido;
import com.ServiciosTransporte.Gestion.Historico.dto.RecorridosHistoricosResponse;
import com.ServiciosTransporte.Gestion.Historico.kafka.LectorTelemetriaKafka;
import com.ServiciosTransporte.Gestion.Historico.kafka.RegistroCrudoTelemetria;
import com.ServiciosTransporte.Gestion.Historico.pipeline.DepuradorPuntos;
import com.ServiciosTransporte.Gestion.Historico.pipeline.DetectorDetenciones;
import com.ServiciosTransporte.Gestion.Historico.pipeline.GeneradorTramos;
import com.ServiciosTransporte.Gestion.Historico.servicio.ServicioRecorridoHistorico;
import com.ServiciosTransporte.Gestion.Historico.support.TrazasDePrueba;
import com.ServiciosTransporte.Gestion.Modelos.Vehiculo;
import com.ServiciosTransporte.Gestion.Repositorios.IRepositorioVehiculo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.ServiciosTransporte.Gestion.Historico.support.TrazasDePrueba.LAT;
import static com.ServiciosTransporte.Gestion.Historico.support.TrazasDePrueba.LON;
import static com.ServiciosTransporte.Gestion.Historico.support.TrazasDePrueba.METRO_EN_GRADOS_LAT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Recorrido completo desde el DTO de consulta hasta la respuesta HTTP, con telemetría Avro real
 * y pipeline real; solo Kafka y la base de datos están reemplazados por dobles.
 */
@ExtendWith(MockitoExtension.class)
class HistoricoEndToEndTest {

    @Mock private IRepositorioVehiculo repositorio;
    @Mock private LectorTelemetriaKafka lector;

    private ServicioRecorridoHistorico servicio;
    private Instant base;

    @BeforeEach
    void setUp() {
        servicio = new ServicioRecorridoHistorico(
                repositorio, lector, TrazasDePrueba.depurador(),
                new DetectorDetenciones(), new GeneradorTramos(), Runnable::run);
        base = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(7200);
    }

    private Vehiculo vehiculo(long id, String gps) {
        Vehiculo v = new Vehiculo();
        v.setId(id);
        v.setMatricula("E2E-" + id);
        v.setGpsId(gps);
        return v;
    }

    @Test
    @DisplayName("Dos vehículos: traza con parada y hueco + lectura parcial, extremo a extremo")
    void testRecorridoCompleto() {
        when(repositorio.findById(1L)).thenReturn(Optional.of(vehiculo(1, "GPS-A")));
        when(repositorio.findById(2L)).thenReturn(Optional.of(vehiculo(2, "GPS-B")));

        List<RegistroCrudoTelemetria> traza = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            traza.add(TrazasDePrueba.registro("GPS-A", i, base.plusSeconds(i * 60L),
                    LAT + i * 50 * METRO_EN_GRADOS_LAT, LON));
        }
        for (int i = 0; i < 3; i++) {
            traza.add(TrazasDePrueba.registro("GPS-A", 3 + i, base.plusSeconds(180 + i * 60L),
                    LAT + 150 * METRO_EN_GRADOS_LAT + i * 1e-6, LON));
        }
        for (int i = 0; i < 2; i++) {
            traza.add(TrazasDePrueba.registro("GPS-A", 6 + i, base.plusSeconds(1500 + i * 60L),
                    LAT + (200 + i * 50) * METRO_EN_GRADOS_LAT, LON));
        }
        List<RegistroCrudoTelemetria> trazaCorta = List.of(
                TrazasDePrueba.registro("GPS-B", 0, base.plusSeconds(60), LAT, LON));

        when(lector.leerTelemetria(anySet(), any(), any())).thenReturn(
                new LectorTelemetriaKafka.ResultadoLectura(
                        Map.of("GPS-A", traza, "GPS-B", trazaCorta), true,
                        Map.of("GPS-B", base.plusSeconds(30).toEpochMilli())));

        var filtro = new ConsultaRecorridoFiltro(List.of(1L, 2L), base, base.plusSeconds(1800), null);
        RecorridosHistoricosResponse response = servicio.consultarRecorridos(filtro, "admin-e2e").join();

        assertEquals(2, response.vehiculos().size());
        var primero = response.vehiculos().get(0);
        assertEquals(EstadoRecorrido.COMPLETO, primero.estado());
        assertEquals(1, primero.resumen().nDetenciones());
        assertEquals(150L, primero.resumen().tiempoDetenidoSeg(),
                "D6 extiende el inicio de la parada al punto medio (120..180 -> 150..300)");
        assertEquals(90L, primero.resumen().tiempoMovimientoSeg(),
                "180 s del primer tramo + 60 s del segundo - 150 s de parada reportada");
        assertEquals(2, primero.tramos().size());
        assertEquals(4, TrazasDePrueba.decodePolyline(primero.tramos().get(0).polyline()).size());
        assertEquals(2, TrazasDePrueba.decodePolyline(primero.tramos().get(1).polyline()).size());

        var segundo = response.vehiculos().get(1);
        assertEquals(EstadoRecorrido.PARCIAL, segundo.estado());
        assertEquals(base.plusSeconds(30).getEpochSecond(), segundo.datosDesdeSeg());
        assertEquals(1, segundo.resumen().puntosTotales());

        verify(lector).leerTelemetria(eq(Set.of("GPS-A", "GPS-B")), eq(base), eq(base.plusSeconds(1800)));
    }
}
