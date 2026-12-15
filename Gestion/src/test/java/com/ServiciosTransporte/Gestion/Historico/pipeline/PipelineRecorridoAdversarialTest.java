package com.ServiciosTransporte.Gestion.Historico.pipeline;

import com.ServiciosTransporte.Gestion.Historico.dto.DetencionDto;
import com.ServiciosTransporte.Gestion.Historico.dto.ResumenRecorridoDto;
import com.ServiciosTransporte.Gestion.Historico.kafka.RegistroCrudoTelemetria;
import com.ServiciosTransporte.Gestion.Historico.support.TrazasDePrueba;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static com.ServiciosTransporte.Gestion.Historico.support.TrazasDePrueba.LAT;
import static com.ServiciosTransporte.Gestion.Historico.support.TrazasDePrueba.LON;
import static com.ServiciosTransporte.Gestion.Historico.support.TrazasDePrueba.METRO_EN_GRADOS_LAT;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Pruebas adversarias del pipeline: se diseñan para romper el código, no para confirmar
 * los escenarios que ya se usaron al implementarlo.
 */
class PipelineRecorridoAdversarialTest {

    private DepuradorPuntos depurador;
    private DetectorDetenciones detector;
    private GeneradorTramos generador;
    private Instant base;

    @BeforeEach
    void setUp() {
        depurador = TrazasDePrueba.depurador();
        detector = new DetectorDetenciones();
        generador = new GeneradorTramos();
        base = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(3600);
    }

    private DepuradorPuntos.ResultadoDepuracion depurar(List<RegistroCrudoTelemetria> registros) {
        return depurador.depurar(registros, base.minusSeconds(60), base.plusSeconds(12 * 3600));
    }

    private GeneradorTramos.ResultadoTramos procesarCompleto(List<RegistroCrudoTelemetria> registros) {
        var depurado = depurar(registros);
        var detenciones = detector.detectar(depurado.puntos(), depurado.intervaloReporteSeg());
        return generador.generar(detenciones.puntosColapsados(), detenciones.detenciones(),
                depurado.intervaloReporteSeg(), depurado.puntos().size());
    }

    @Test
    @DisplayName("Filtro geográfico: coordenas (0,0), fuera de latitud y fuera de longitud se descartan")
    void testFiltroGeografico() {
        List<RegistroCrudoTelemetria> registros = List.of(
                TrazasDePrueba.registro("GPS", 0, base, 0.0, 0.0),
                TrazasDePrueba.registro("GPS", 1, base.plusSeconds(10), 30.0, LON),
                TrazasDePrueba.registro("GPS", 2, base.plusSeconds(20), LAT, -90.0),
                TrazasDePrueba.registro("GPS", 3, base.plusSeconds(30), LAT, LON));

        assertEquals(1, depurar(registros).puntos().size());
    }

    @Test
    @DisplayName("Deduplicación exacta: mismo payload+lat+lon con offsets distintos colapsa a un punto")
    void testDedupExacto() {
        List<RegistroCrudoTelemetria> registros = List.of(
                TrazasDePrueba.registro("GPS", 0, base, LAT, LON),
                TrazasDePrueba.registro("GPS", 1, base, LAT, LON),
                TrazasDePrueba.registro("GPS", 2, base, LAT, LON));

        assertEquals(1, depurar(registros).puntos().size());
    }

    @Test
    @DisplayName("Deduplicación por segundo: dos fixes a 500 ms de diferencia colapsan")
    void testDedupSubSegundo() {
        List<RegistroCrudoTelemetria> registros = List.of(
                TrazasDePrueba.registro("GPS", 0, base, LAT, LON),
                TrazasDePrueba.registro("GPS", 1, base.plusMillis(500), LAT + 1e-6, LON));

        assertEquals(1, depurar(registros).puntos().size());
    }

    @Test
    @DisplayName("Reanclaje: dos falsos fijos lejanos se eliminan por completo al recuperar la traza real")
    void testReanclajeEliminaClusterEspurioCompleto() {
        double lejano = LAT + 10_000 * METRO_EN_GRADOS_LAT;
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        registros.add(TrazasDePrueba.registro("GPS", 0, base, lejano, LON));
        registros.add(TrazasDePrueba.registro("GPS", 1, base.plusSeconds(60), lejano + 1e-5, LON));
        for (int i = 0; i < 3; i++) {
            registros.add(TrazasDePrueba.registro("GPS", 2 + i, base.plusSeconds(120 + i * 60L),
                    LAT + i * 1e-6, LON));
        }

        var resultado = depurar(registros);

        assertEquals(3, resultado.puntos().size());
        assertTrue(GeoUtils.distanciaMetros(lejano, LON,
                resultado.puntos().get(0).lat(), resultado.puntos().get(0).lon()) > 9000.0,
                "El primer fix espurio no debe sobrevivir al reanclaje");
    }

    @Test
    @DisplayName("Reanclaje con 2 puntos coherentes: el origen espurio se poda y se conserva la traza real")
    void testReanclajeConDosPuntosCoherentes() {
        double lejano = LAT + 10_000 * METRO_EN_GRADOS_LAT;
        List<RegistroCrudoTelemetria> registros = List.of(
                TrazasDePrueba.registro("GPS", 0, base, lejano, LON),
                TrazasDePrueba.registro("GPS", 1, base.plusSeconds(60), LAT, LON),
                TrazasDePrueba.registro("GPS", 2, base.plusSeconds(120), LAT + 1e-6, LON));

        var resultado = depurar(registros);

        assertEquals(2, resultado.puntos().size(),
                "Con 2 muestras coherentes se reancla y se descarta el origen espurio");
        assertTrue(GeoUtils.distanciaMetros(LAT, LON,
                resultado.puntos().get(0).lat(), resultado.puntos().get(0).lon()) < 50.0,
                "El primer punto debe ser la traza real, no el fix espurio");
    }

    @Test
    @DisplayName("Desfase sistemático de 8 h: se detecta por mediana y se usa la hora de Kafka")
    void testDesfaseSistematicoConMediana() {
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Instant recordTs = base.plusSeconds(i * 120L);
            Instant payload = recordTs.minusSeconds(8 * 3600L);
            registros.add(TrazasDePrueba.registro("GPS", i, payload, recordTs,
                    LAT + i * 2e-6, LON));
        }

        var resultado = depurar(registros);

        assertEquals(6, resultado.puntos().size());
        assertEquals(6, resultado.puntosConHoraCorregida());
        for (int i = 0; i < 6; i++) {
            assertEquals(base.plusSeconds(i * 120L).getEpochSecond(), resultado.puntos().get(i).timestampSeg());
        }
    }

    @Test
    @DisplayName("Payload del año 2000: se descarta y se sustituye por LogAppendTime")
    void testPayloadAntiguoSeCorrige() {
        Instant payload = Instant.parse("2000-01-01T00:00:00Z");
        var resultado = depurar(List.of(
                TrazasDePrueba.registro("GPS", 0, payload, base, LAT, LON)));

        assertEquals(1, resultado.puntos().size());
        assertEquals(base.getEpochSecond(), resultado.puntos().get(0).timestampSeg());
        assertTrue(resultado.puntos().get(0).horaCorregida());
    }

    @Test
    @DisplayName("Payload 8 h en el futuro: se descarta y se sustituye por LogAppendTime")
    void testPayloadFuturoSeCorrige() {
        var resultado = depurar(List.of(
                TrazasDePrueba.registro("GPS", 0, base.plusSeconds(8 * 3600), base, LAT, LON)));

        assertEquals(base.getEpochSecond(), resultado.puntos().get(0).timestampSeg());
        assertTrue(resultado.puntos().get(0).horaCorregida());
    }

    @Test
    @DisplayName("Buffer offline de 6 h: el pipeline conserva los timestamps del payload")
    void testBufferOfflineLargoConservaPayload() {
        Instant recordTs = base.plusSeconds(6 * 3600);
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Instant payload = base.plusSeconds(i * 120L);
            registros.add(TrazasDePrueba.registro("GPS", i, payload, recordTs,
                    LAT + i * 2e-6, LON));
        }

        var resultado = depurar(registros);

        assertEquals(6, resultado.puntos().size());
        assertEquals(0, resultado.puntosConHoraCorregida());
        for (int i = 0; i < 6; i++) {
            assertEquals(base.plusSeconds(i * 120L).getEpochSecond(), resultado.puntos().get(i).timestampSeg());
        }
    }

    @Test
    @DisplayName("El resumen no cuenta el hueco entre tramos como tiempo de movimiento")
    void testResumenExcluyeHuecos() {
        List<RegistroCrudoTelemetria> registros = List.of(
                TrazasDePrueba.registro("GPS", 0, base, LAT, LON),
                TrazasDePrueba.registro("GPS", 1, base.plusSeconds(60), LAT + 50 * METRO_EN_GRADOS_LAT, LON),
                TrazasDePrueba.registro("GPS", 2, base.plusSeconds(1260), LAT + 300 * METRO_EN_GRADOS_LAT, LON),
                TrazasDePrueba.registro("GPS", 3, base.plusSeconds(1320), LAT + 400 * METRO_EN_GRADOS_LAT, LON));

        var resultado = procesarCompleto(registros);

        assertEquals(2, resultado.tramos().size());
        assertEquals(120L, resultado.resumen().tiempoMovimientoSeg(),
                "Solo cuentan los 60 s de cada tramo, no los 20 min de hueco");
    }

    @Test
    @DisplayName("Dos paradas en el mismo sitio separadas 2 h no se fusionan")
    void testParadasLejanasEnTiempoNoSeFusionan() {
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            registros.add(TrazasDePrueba.registro("GPS", i, base.plusSeconds(i * 60L), LAT, LON));
        }
        for (int i = 0; i < 3; i++) {
            registros.add(TrazasDePrueba.registro("GPS", 3 + i, base.plusSeconds(7200 + i * 60L), LAT, LON));
        }

        var depurado = depurar(registros);
        var detenciones = detector.detectar(depurado.puntos(), depurado.intervaloReporteSeg());

        assertEquals(2, detenciones.detenciones().size());
        assertEquals(120L, detenciones.detenciones().get(0).duracionSeg());
    }

    @Test
    @DisplayName("T mediano se calcula con 5 muestras y ignora un hueco atípico")
    void testIntervaloMediano() {
        long[] gaps = {30, 30, 30, 600, 30};
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        long t = 0;
        for (int i = 0; i < gaps.length; i++) {
            registros.add(TrazasDePrueba.registro("GPS", i, base.plusSeconds(t),
                    LAT + i * 2e-6, LON));
            t += gaps[i];
        }
        registros.add(TrazasDePrueba.registro("GPS", gaps.length, base.plusSeconds(t),
                LAT + gaps.length * 2e-6, LON));

        assertEquals(30, depurar(registros).intervaloReporteSeg());
    }

    @Test
    @DisplayName("Salto de 40 m en 1 s se acepta: el filtro exige distancia > 50 m")
    void testSaltoCortoNoSeDescarta() {
        List<RegistroCrudoTelemetria> registros = List.of(
                TrazasDePrueba.registro("GPS", 0, base, LAT, LON),
                TrazasDePrueba.registro("GPS", 1, base.plusSeconds(1), LAT + 40 * METRO_EN_GRADOS_LAT, LON));

        assertEquals(2, depurar(registros).puntos().size());
    }

    @Test
    @DisplayName("Umbral configurable 150 km/h: saltos de ~122 km/h se conservan (antes >100 se descartaban)")
    void testSaltoRapidoPlausibleConUmbral150() {
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        double paso = 170.0 * METRO_EN_GRADOS_LAT; // 170 m cada 5 s = 122.4 km/h
        for (int i = 0; i < 6; i++) {
            registros.add(TrazasDePrueba.registro("GPS", i, base.plusSeconds(i * 5L),
                    LAT + i * paso, LON));
        }

        var resultado = depurar(registros);

        assertEquals(6, resultado.puntos().size(),
                "Con el umbral 150 los puntos rápidos no deben descartarse");
        assertTrue(resultado.puntos().stream().noneMatch(p -> p.corteAntes()),
                "No debe generarse corte: el movimiento es plausible");
    }

    @Test
    @DisplayName("Outlier aislado con retorno: se descarta uno y se conserva el ancla sin corte")
    void testOutlierAisladoConRetorno() {
        double lejano = LAT + 3_000 * METRO_EN_GRADOS_LAT;
        List<RegistroCrudoTelemetria> registros = List.of(
                TrazasDePrueba.registro("GPS", 0, base, LAT, LON),
                TrazasDePrueba.registro("GPS", 1, base.plusSeconds(5), lejano, LON),
                TrazasDePrueba.registro("GPS", 2, base.plusSeconds(10), LAT, LON));

        var resultado = depurar(registros);

        assertEquals(2, resultado.puntos().size(), "El fix espurio no debe sobrevivir");
        assertTrue(resultado.puntos().stream().noneMatch(p -> p.corteAntes()),
                "Un outlier con retorno no genera tramo nuevo");
    }

    @Test
    @DisplayName("Excursión sostenida tras un salto: se conserva el trazo y se marca un corte (nuevo tramo)")
    void testExcursionSostenidaGeneraCorte() {
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        // Origen legítimo: 4 puntos a 5 m, 5 s (no es cluster espurio por tamaño)
        for (int i = 0; i < 4; i++) {
            registros.add(TrazasDePrueba.registro("GPS", i, base.plusSeconds(i * 5L),
                    LAT + i * 5 * METRO_EN_GRADOS_LAT, LON));
        }
        double destino = LAT + 3_000 * METRO_EN_GRADOS_LAT;
        registros.add(TrazasDePrueba.registro("GPS", 4, base.plusSeconds(20), destino, LON));
        registros.add(TrazasDePrueba.registro("GPS", 5, base.plusSeconds(25),
                destino + 10 * METRO_EN_GRADOS_LAT, LON));

        var depurado = depurar(registros);

        assertEquals(6, depurado.puntos().size(), "La excursión real no debe perderse");
        assertTrue(depurado.puntos().stream().anyMatch(p -> p.corteAntes()),
                "El salto sostenido debe marcar un corte explícito");

        var detenciones = detector.detectar(depurado.puntos(), depurado.intervaloReporteSeg());
        var tramos = generador.generar(detenciones.puntosColapsados(), detenciones.detenciones(),
                depurado.intervaloReporteSeg(), depurado.puntos().size());
        assertEquals(2, tramos.tramos().size(),
                "El corte debe partir el recorrido en dos tramos sin cuerda recta");
    }

    @Test
    @DisplayName("Racha incoherente de outliers: se descarta completa y se conserva el retorno")
    void testRachaIncoherenteSeDescarta() {
        double lejos1 = LAT + 3_000 * METRO_EN_GRADOS_LAT;
        double lejos2 = LAT - 3_000 * METRO_EN_GRADOS_LAT;
        List<RegistroCrudoTelemetria> registros = List.of(
                TrazasDePrueba.registro("GPS", 0, base, LAT, LON),
                TrazasDePrueba.registro("GPS", 1, base.plusSeconds(5), lejos1, LON),
                TrazasDePrueba.registro("GPS", 2, base.plusSeconds(10), lejos2, LON),
                TrazasDePrueba.registro("GPS", 3, base.plusSeconds(15), LAT, LON));

        var resultado = depurar(registros);

        assertEquals(2, resultado.puntos().size(), "Los dos outliers incoherentes se descartan");
        assertTrue(GeoUtils.distanciaMetros(LAT, LON,
                resultado.puntos().get(0).lat(), resultado.puntos().get(0).lon()) < 50.0);
    }

    @Test
    @DisplayName("Detenciones abiertas y polyline: los vértices colapsados son coherentes con el resumen")
    void testColapsoYPolylineCoherentes() {
        var registros = TrazasDePrueba.nube("GPS", base, 10, 120);
        var depurado = depurar(registros);
        var detenciones = detector.detectar(depurado.puntos(), depurado.intervaloReporteSeg());
        var tramos = generador.generar(detenciones.puntosColapsados(), detenciones.detenciones(),
                depurado.intervaloReporteSeg(), depurado.puntos().size());

        DetencionDto det = detenciones.detenciones().get(0);
        assertTrue(det.abiertaAlInicio());
        assertTrue(det.abiertaAlFinal());
        assertEquals(1, tramos.tramos().size());
        assertEquals(1, TrazasDePrueba.decodePolyline(tramos.tramos().get(0).polyline()).size());
        ResumenRecorridoDto resumen = tramos.resumen();
        assertEquals(0.0, resumen.distanciaM());
        assertEquals(0L, resumen.tiempoMovimientoSeg());
        assertEquals(9 * 120L, resumen.tiempoDetenidoSeg());
        assertEquals(10, resumen.puntosTotales());
    }
}
