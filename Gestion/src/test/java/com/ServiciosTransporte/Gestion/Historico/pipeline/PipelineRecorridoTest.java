package com.ServiciosTransporte.Gestion.Historico.pipeline;

import com.ServiciosTransporte.Gestion.Historico.dto.DetencionDto;
import com.ServiciosTransporte.Gestion.Historico.dto.ResumenRecorridoDto;
import com.ServiciosTransporte.Gestion.Historico.dto.TramoRecorridoDto;
import com.ServiciosTransporte.Gestion.Historico.kafka.RegistroCrudoTelemetria;
import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pruebas unitarias del pipeline de reconstrucción de recorridos históricos con trazas sintéticas.
 */
class PipelineRecorridoTest {

    private static final double LAT_BASE = 20.65300;
    private static final double LON_BASE = -80.12340;
    private static final double METRO_GRADOS_LAT = 1.0 / 111_320.0;

    private DepuradorPuntos depuradorPuntos;
    private DetectorDetenciones detectorDetenciones;
    private GeneradorTramos generadorTramos;

    private Instant base;

    @BeforeEach
    void setUp() {
        depuradorPuntos = new DepuradorPuntos();
        ReflectionTestUtils.setField(depuradorPuntos, "minLat", 19.8);
        ReflectionTestUtils.setField(depuradorPuntos, "maxLat", 23.5);
        ReflectionTestUtils.setField(depuradorPuntos, "minLon", -85.0);
        ReflectionTestUtils.setField(depuradorPuntos, "maxLon", -74.0);
        ReflectionTestUtils.setField(depuradorPuntos, "maxVelocidadKmh", 150.0);

        detectorDetenciones = new DetectorDetenciones();
        generadorTramos = new GeneradorTramos();

        base = Instant.now().truncatedTo(ChronoUnit.SECONDS).minusSeconds(1800);
    }

    private RegistroCrudoTelemetria registro(long recordTsMs, double lat, double lon, Instant payloadTs) {
        TelemetriaVehiculo evento = TelemetriaVehiculo.newBuilder()
                .setVehicleId("GPS-TEST")
                .setLatitude(lat)
                .setLongitude(lon)
                .setSpeed(0.0)
                .setTimestamp(payloadTs)
                .build();
        return new RegistroCrudoTelemetria(recordTsMs, 0L, evento);
    }

    private RegistroCrudoTelemetria registro(long recordTsMs, double lat, double lon) {
        return registro(recordTsMs, lat, lon, null);
    }

    private long ms(Instant instant) {
        return instant.toEpochMilli();
    }

    private void assertDistanciaAproximada(double esperadoM, double realM, double toleranciaM) {
        assertTrue(Math.abs(esperadoM - realM) <= toleranciaM,
                "Distancia esperada ~" + esperadoM + " m, obtenida " + realM + " m");
    }

    /**
     * Decodificador Polyline estándar (5 decimales) para validar las codificaciones del encoder.
     */
    private static List<double[]> decodePolyline(String encoded) {
        List<double[]> puntos = new ArrayList<>();
        int index = 0, lat = 0, lng = 0;
        while (index < encoded.length()) {
            int[] res = new int[2];
            for (int i = 0; i < 2; i++) {
                int shift = 0, result = 0, b;
                do {
                    b = encoded.charAt(index++) - 63;
                    result |= (b & 0x1f) << shift;
                    shift += 5;
                } while (b >= 0x20);
                res[i] = ((result & 1) != 0) ? ~(result >> 1) : (result >> 1);
            }
            lat += res[0];
            lng += res[1];
            puntos.add(new double[]{lat / 1e5, lng / 1e5});
        }
        return puntos;
    }

    @Test
    @DisplayName("1. Detención prolongada: 15 puntos en 5 m durante 30 min -> 1 detención colapsada, distancia 0")
    void testDetencionProlongadaSeConsolidaYColapsa() {
        long t0 = ms(base);
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
            registros.add(registro(t0 + i * 120_000L, LAT_BASE + (i % 3) * 1e-5, LON_BASE + (i % 2) * 1e-5));
        }

        DepuradorPuntos.ResultadoDepuracion depurado =
                depuradorPuntos.depurar(registros, base.minusSeconds(60), base.plusSeconds(1800));
        assertEquals(15, depurado.puntos().size());
        assertEquals(120, depurado.intervaloReporteSeg());

        DetectorDetenciones.ResultadoDetenciones detenciones =
                detectorDetenciones.detectar(depurado.puntos(), depurado.intervaloReporteSeg());

        assertEquals(1, detenciones.detenciones().size());
        DetencionDto det = detenciones.detenciones().get(0);
        assertEquals(14 * 120L, det.duracionSeg());
        assertTrue(det.abiertaAlInicio());
        assertTrue(det.abiertaAlFinal());

        GeneradorTramos.ResultadoTramos tramos = generadorTramos.generar(
                detenciones.puntosColapsados(), detenciones.detenciones(),
                depurado.intervaloReporteSeg(), depurado.puntos().size());

        assertEquals(1, detenciones.puntosColapsados().size(),
                "El vértice de la detención debe colapsar la nube a 1 punto");
        assertEquals(1, tramos.tramos().size());
        ResumenRecorridoDto resumen = tramos.resumen();
        assertEquals(0.0, resumen.distanciaM());
        assertEquals(1, resumen.nDetenciones());
        assertEquals(15, resumen.puntosTotales());
        assertEquals(14 * 120L, resumen.tiempoDetenidoSeg());
        assertEquals(0L, resumen.tiempoMovimientoSeg());
    }

    @Test
    @DisplayName("2. Detención efímera (< 60 s): 2 puntos durante 30 s -> no se genera detención")
    void testDetencionEfimeraNoSeGenera() {
        long t0 = ms(base);
        List<RegistroCrudoTelemetria> registros = List.of(
                registro(t0, LAT_BASE, LON_BASE),
                registro(t0 + 30_000L, LAT_BASE + 1e-5, LON_BASE)
        );

        DepuradorPuntos.ResultadoDepuracion depurado =
                depuradorPuntos.depurar(registros, base.minusSeconds(60), base.plusSeconds(600));
        DetectorDetenciones.ResultadoDetenciones resultado =
                detectorDetenciones.detectar(depurado.puntos(), depurado.intervaloReporteSeg());

        assertTrue(resultado.detenciones().isEmpty());
        assertEquals(2, resultado.puntosColapsados().size());
    }

    @Test
    @DisplayName("3. Tolerancia a outlier en detención: 1 punto a 25 m y regreso -> la detención no se parte")
    void testToleranciaOutlierEnDetencion() {
        long t0 = ms(base);
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        // 5 puntos estacionarios
        for (int i = 0; i < 5; i++) {
            registros.add(registro(t0 + i * 120_000L, LAT_BASE, LON_BASE));
        }
        // 1 punto atípico a ~25 m
        registros.add(registro(t0 + 5 * 120_000L, LAT_BASE + 25.0 * METRO_GRADOS_LAT, LON_BASE));
        // 2 puntos que regresan al radio de 10 m
        registros.add(registro(t0 + 6 * 120_000L, LAT_BASE, LON_BASE));
        registros.add(registro(t0 + 7 * 120_000L, LAT_BASE, LON_BASE));

        DepuradorPuntos.ResultadoDepuracion depurado =
                depuradorPuntos.depurar(registros, base.minusSeconds(60), base.plusSeconds(1000));
        DetectorDetenciones.ResultadoDetenciones resultado =
                detectorDetenciones.detectar(depurado.puntos(), depurado.intervaloReporteSeg());

        assertEquals(1, resultado.detenciones().size(),
                "La detención debe mantenerse y consolidarse sin partirla");
        DetencionDto det = resultado.detenciones().get(0);
        assertEquals(7 * 120L, det.duracionSeg());
        // El outlier no debe aparecer como vértice en el trazo colapsado
        assertEquals(1, resultado.puntosColapsados().size());
    }

    @Test
    @DisplayName("4. Fusión de detenciones contiguas: 3 min, desplazamiento de 15 s, 5 min -> 1 sola detención")
    void testFusionDetencionesContiguas() {
        long t0 = ms(base);
        double latQ = LAT_BASE + 15.0 * METRO_GRADOS_LAT; // punto de la segunda detención, a ~15 m
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        // Detención A: 3 min en P
        for (int i = 0; i <= 3; i++) {
            registros.add(registro(t0 + i * 60_000L, LAT_BASE, LON_BASE));
        }
        // Movimiento breve de 15 s hasta Q
        registros.add(registro(t0 + 195_000L, latQ, LON_BASE));
        // Detención B: 5 min en Q
        for (int i = 5; i <= 10; i++) {
            registros.add(registro(t0 + i * 60_000L, latQ, LON_BASE));
        }

        DepuradorPuntos.ResultadoDepuracion depurado =
                depuradorPuntos.depurar(registros, base.minusSeconds(60), base.plusSeconds(700));
        DetectorDetenciones.ResultadoDetenciones resultado =
                detectorDetenciones.detectar(depurado.puntos(), depurado.intervaloReporteSeg());

        assertEquals(1, resultado.detenciones().size(),
                "Las dos detenciones contiguas deben fusionarse en una sola");
        DetencionDto f = resultado.detenciones().get(0);
        assertEquals(600L, f.duracionSeg(),
                "La detención fusionada va del inicio de A al fin de B");
    }

    @Test
    @DisplayName("5. Outlier como primer punto (reanclaje): la traza se conserva desde el segundo punto")
    void testReanclajePrimerPuntoEspurio() {
        long t0 = ms(base);
        // Punto inicial espurio a ~10 km
        double latEspuria = LAT_BASE + 10_000.0 * METRO_GRADOS_LAT;
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        registros.add(registro(t0, latEspuria, LON_BASE));
        // 5 puntos coherentes en la ciudad
        for (int i = 1; i <= 5; i++) {
            registros.add(registro(t0 + i * 60_000L, LAT_BASE + i * 1e-6, LON_BASE));
        }

        DepuradorPuntos.ResultadoDepuracion depurado =
                depuradorPuntos.depurar(registros, base.minusSeconds(60), base.plusSeconds(400));

        assertEquals(5, depurado.puntos().size(),
                "El sistema reancla en el segundo punto y no descarta la traza completa");
        assertTrue(GeoUtils.distanciaMetros(latEspuria, LON_BASE,
                        depurado.puntos().get(0).lat(), depurado.puntos().get(0).lon()) > 9000.0,
                "El primer punto de la traza depurada no debe ser el fix espurio");
        assertDistanciaAproximada(0.0, GeoUtils.distanciaMetros(
                LAT_BASE + 1e-6, LON_BASE, depurado.puntos().get(0).lat(), depurado.puntos().get(0).lon()), 1.0);
    }

    @Test
    @DisplayName("6. Desfase de +8 horas: hora GMT+8 -> sustituida por LogAppendTime y contabilizada")
    void testDesfaseOchoHorasSeCorrige() {
        long t0 = ms(base);
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Instant payloadDesfasado = base.plusSeconds(i * 60L).plusSeconds(8 * 3600L);
            registros.add(registro(t0 + i * 60_000L, LAT_BASE + i * 1e-6, LON_BASE, payloadDesfasado));
        }

        DepuradorPuntos.ResultadoDepuracion depurado =
                depuradorPuntos.depurar(registros, base.minusSeconds(60), base.plusSeconds(300));

        assertEquals(3, depurado.puntos().size());
        assertEquals(3, depurado.puntosConHoraCorregida());
        assertEquals(100.0, depurado.porcentajeHoraCorregida());
        for (int i = 0; i < depurado.puntos().size(); i++) {
            assertTrue(depurado.puntos().get(i).horaCorregida());
            assertEquals((t0 + i * 60_000L) / 1000L, depurado.puntos().get(i).timestampSeg(),
                    "El timestamp efectivo debe ser el LogAppendTime de Kafka");
        }
    }

    @Test
    @DisplayName("7. Buffer offline: 10 puntos reenviados tras túnel -> timestamps de payload preservados")
    void testBufferOfflinePreservaTimestampsPayload() {
        // 10 puntos con payload a base+0min .. base+18min (cada 2 min), LogAppendTime fijo a base+21min
        long recordTsMs = ms(base.plusSeconds(21 * 60L));
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            Instant payload = base.plusSeconds(i * 120L);
            // desplazamiento lateral mínimo para no crear detención
            registros.add(registro(recordTsMs, LAT_BASE + i * 2e-6, LON_BASE, payload));
        }

        DepuradorPuntos.ResultadoDepuracion depurado = depuradorPuntos.depurar(
                registros, base.minusSeconds(60), base.plusSeconds(22 * 60L));

        assertEquals(10, depurado.puntos().size());
        for (int i = 0; i < 10; i++) {
            assertFalse(depurado.puntos().get(i).horaCorregida());
            assertEquals(base.plusSeconds(i * 120L).getEpochSecond(), depurado.puntos().get(i).timestampSeg(),
                    "Los timestamps de payload no deben aplanarse al LogAppendTime");
        }
    }

    @Test
    @DisplayName("8. Partición por hueco: interrupción de 20 min -> 2 tramos separados")
    void testParticionPorHuecoGeneraDosTramos() {
        long t0 = ms(base);
        List<RegistroCrudoTelemetria> registros = List.of(
                registro(t0, LAT_BASE, LON_BASE),
                registro(t0 + 60_000L, LAT_BASE + 100.0 * METRO_GRADOS_LAT, LON_BASE),
                // hueco de 20 min
                registro(t0 + 1260_000L, LAT_BASE + 300.0 * METRO_GRADOS_LAT, LON_BASE),
                registro(t0 + 1320_000L, LAT_BASE + 400.0 * METRO_GRADOS_LAT, LON_BASE)
        );

        DepuradorPuntos.ResultadoDepuracion depurado =
                depuradorPuntos.depurar(registros, base.minusSeconds(60), base.plusSeconds(1400));
        DetectorDetenciones.ResultadoDetenciones detenciones =
                detectorDetenciones.detectar(depurado.puntos(), depurado.intervaloReporteSeg());
        GeneradorTramos.ResultadoTramos tramos = generadorTramos.generar(
                detenciones.puntosColapsados(), detenciones.detenciones(),
                depurado.intervaloReporteSeg(), depurado.puntos().size());

        assertEquals(2, tramos.tramos().size());
        TramoRecorridoDto t1 = tramos.tramos().get(0);
        TramoRecorridoDto t2 = tramos.tramos().get(1);
        assertEquals(t0 / 1000L, t1.inicio());
        assertEquals((t0 + 60_000L) / 1000L, t1.fin());
        assertEquals((t0 + 1260_000L) / 1000L, t2.inicio());
        assertEquals((t0 + 1320_000L) / 1000L, t2.fin());
    }

    @Test
    @DisplayName("9. Ida y vuelta por la misma vía: ambas direcciones y vértice del giro en U preservados")
    void testIdaYVueltaPreservaDireccionesYVertice() {
        long t0 = ms(base);
        double pasoLat = 50.0 * METRO_GRADOS_LAT;        // ~50 m hacia el norte
        double desvioLat = 15.0 * METRO_GRADOS_LAT;      // desvío lateral para no ser detectado como detención

        double latB = LAT_BASE + pasoLat;
        double latC = LAT_BASE + 2 * pasoLat;            // vértice del giro en U
        double latBDesviado = latB + desvioLat;          // regreso con ligera desviación lateral
        double latADesviado = LAT_BASE + desvioLat;

        List<RegistroCrudoTelemetria> registros = List.of(
                registro(t0, LAT_BASE, LON_BASE),
                registro(t0 + 60_000L, latB, LON_BASE),
                registro(t0 + 120_000L, latC, LON_BASE),
                registro(t0 + 180_000L, latBDesviado, LON_BASE),
                registro(t0 + 240_000L, latADesviado, LON_BASE)
        );

        DepuradorPuntos.ResultadoDepuracion depurado =
                depuradorPuntos.depurar(registros, base.minusSeconds(60), base.plusSeconds(300));
        DetectorDetenciones.ResultadoDetenciones detenciones =
                detectorDetenciones.detectar(depurado.puntos(), depurado.intervaloReporteSeg());
        assertTrue(detenciones.detenciones().isEmpty(),
                "No debe detectarse detención en un tránsito continuo");

        GeneradorTramos.ResultadoTramos tramos = generadorTramos.generar(
                detenciones.puntosColapsados(), detenciones.detenciones(),
                depurado.intervaloReporteSeg(), depurado.puntos().size());

        assertEquals(1, tramos.tramos().size());
        TramoRecorridoDto unico = tramos.tramos().get(0);

        List<double[]> vertices = decodePolyline(unico.polyline());
        assertEquals(5, vertices.size(), "Las 5 muestras deben preservarse sin fusionar pasadas");
        assertEquals(LAT_BASE, vertices.get(0)[0], 1e-4);
        assertEquals(latC, vertices.get(2)[0], 1e-4, "El vértice del giro en U debe ser exacto");
        assertEquals(LON_BASE, vertices.get(2)[1], 1e-4);
        assertEquals(latB, vertices.get(1)[0], 1e-4,
                "Las pasadas de ida y de vuelta deben conservarse por separado");
        assertEquals(latBDesviado, vertices.get(3)[0], 1e-4);

        // distancia total: 50 + 50 + 35 (C -> B desviado 15 m) + 50
        assertDistanciaAproximada(185.0, unico.distanciaM(), 10.0);
        assertDistanciaAproximada(185.0, tramos.resumen().distanciaM(), 10.0);
    }

    @Test
    @DisplayName("Codificador Polyline: roundtrip encode/decode con precisión de 5 decimales")
    void testPolylineRoundtrip() {
        List<double[]> puntos = List.of(
                new double[]{20.65300, -80.12340},
                new double[]{20.65600, -80.12000},
                new double[]{-33.86705, 151.19574} // valores negativos y positivos
        );
        String encoded = PolylineEncoder.encode(puntos);
        List<double[]> decodificados = decodePolyline(encoded);
        assertEquals(puntos.size(), decodificados.size());
        for (int i = 0; i < puntos.size(); i++) {
            assertEquals(puntos.get(i)[0], decodificados.get(i)[0], 1e-5);
            assertEquals(puntos.get(i)[1], decodificados.get(i)[1], 1e-5);
        }

    }

    @Test
    @DisplayName("10. Ráfaga mismo segundo (sin hora GPS): conserva puntos con movimiento real")
    void testMismoSegundoConMovimientoNoColapsa() {
        long t0 = ms(base);
        List<RegistroCrudoTelemetria> registros = List.of(
                registro(t0, LAT_BASE, LON_BASE),
                registro(t0, LAT_BASE + 100.0 * METRO_GRADOS_LAT, LON_BASE),
                registro(t0, LAT_BASE + 200.0 * METRO_GRADOS_LAT, LON_BASE),
                registro(t0, LAT_BASE + 300.0 * METRO_GRADOS_LAT, LON_BASE),
                registro(t0, LAT_BASE + 400.0 * METRO_GRADOS_LAT, LON_BASE)
        );

        DepuradorPuntos.ResultadoDepuracion depurado =
                depuradorPuntos.depurar(registros, base.minusSeconds(60), base.plusSeconds(600));

        assertEquals(5, depurado.puntos().size(), "No debe colapsar puntos con movimiento real en el mismo segundo");
        assertTrue(depurado.puntos().get(4).timestampSeg() > depurado.puntos().get(0).timestampSeg(),
                "Debe asignar timestamps sintéticos crecientes");
    }
}