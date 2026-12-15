package com.ServiciosTransporte.Gestion.Historico.pipeline;

import com.ServiciosTransporte.Gestion.Historico.dto.DetencionDto;
import com.ServiciosTransporte.Gestion.Historico.dto.PuntoProcesado;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Pruebas del detector de detenciones: duración mínima configurable, estimación de bordes D6
 * (umbral sobre duración cruda) y respeto de los cortes explícitos del depurador.
 */
class DetectorDetencionesTest {

    private static final double LAT = 20.65300;
    private static final double LON = -80.12340;
    private static final double METRO = 1.0 / 111_320.0;

    private DetectorDetenciones detector;

    @BeforeEach
    void setUp() {
        detector = new DetectorDetenciones();
    }

    private PuntoProcesado punto(long ts, double lat, double lon) {
        return new PuntoProcesado(ts, lat, lon, null, false, 0L);
    }

    private PuntoProcesado puntoCorte(long ts, double lat, double lon) {
        return new PuntoProcesado(ts, lat, lon, null, false, 0L, true);
    }

    @Test
    @DisplayName("Umbral con duración CRUDA: parada de 45 s no se detecta aunque D6 la estire a 60 s")
    void testUmbralUsaDuracionCruda() {
        double stop = LAT + 500 * METRO;
        List<PuntoProcesado> puntos = List.of(
                punto(0, LAT, LON),
                punto(15, stop, LON),
                punto(30, stop, LON),
                punto(45, stop, LON),
                punto(60, stop, LON),
                punto(75, LAT, LON));

        var resultado = detector.detectar(puntos, 15, 60L);

        assertTrue(resultado.detenciones().isEmpty(),
                "La duración cruda (45 s) es menor que el mínimo (60 s)");
    }

    @Test
    @DisplayName("Con duración mínima 45 s la misma parada se detecta y D6 reporta los bordes medios")
    void testD6BordesMediosAlReportar() {
        double stop = LAT + 500 * METRO;
        List<PuntoProcesado> puntos = List.of(
                punto(0, LAT, LON),
                punto(15, stop, LON),
                punto(30, stop, LON),
                punto(45, stop, LON),
                punto(60, stop, LON),
                punto(75, LAT, LON));

        var resultado = detector.detectar(puntos, 15, 45L);

        assertEquals(1, resultado.detenciones().size());
        DetencionDto det = resultado.detenciones().get(0);
        assertEquals(8, det.inicio(), "(0 + 15) / 2 = 7.5 -> 8");
        assertEquals(68, det.fin(), "(60 + 75) / 2 = 67.5 -> 68");
        assertEquals(60, det.duracionSeg());
        assertFalse(det.abiertaAlInicio());
        assertFalse(det.abiertaAlFinal());
    }

    @Test
    @DisplayName("Duración mínima configurable a 15 s detecta una parada breve (default 60 la ignora)")
    void testDuracionMinimaConfigurable() {
        double stop = LAT + 500 * METRO;
        List<PuntoProcesado> puntos = List.of(
                punto(0, LAT, LON),
                punto(5, stop, LON),
                punto(10, stop, LON),
                punto(15, stop, LON),
                punto(20, stop, LON),
                punto(25, LAT, LON));

        assertEquals(1, detector.detectar(puntos, 5, 15L).detenciones().size(),
                "Con mínimo 15 s la parada de 15 s se detecta");
        assertEquals(0, detector.detectar(puntos, 5, 60L).detenciones().size(),
                "Con el mínimo por defecto de 60 s no se detecta");
    }

    @Test
    @DisplayName("Corte explícito: una nube estacionaria no se detecta si el corte la divide en < mínimo")
    void testCorteParteLaNube() {
        double stop = LAT + 500 * METRO;
        List<PuntoProcesado> puntos = new ArrayList<>(List.of(
                punto(0, stop, LON),
                puntoCorte(30, stop, LON),
                punto(60, stop, LON)));

        var resultado = detector.detectar(puntos, 15, 60L);

        assertTrue(resultado.detenciones().isEmpty(),
                "El corte deja grupos de 30 s como máximo, por debajo del mínimo");
    }
}
