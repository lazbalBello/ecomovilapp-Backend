package com.ServiciosTransporte.Gestion.Historico.support;

import com.ServiciosTransporte.Gestion.Historico.kafka.RegistroCrudoTelemetria;
import com.ServiciosTransporte.Gestion.Historico.pipeline.DepuradorPuntos;
import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Construcción de trazas sintéticas con semántica explícita: payload = hora del GPS,
 * recordTimestamp = hora de Kafka (LogAppendTime).
 */
public final class TrazasDePrueba {

    public static final double LAT = 20.65300;
    public static final double LON = -80.12340;
    public static final double METRO_EN_GRADOS_LAT = 1.0 / 111_320.0;

    private TrazasDePrueba() {}

    public static RegistroCrudoTelemetria registro(String gpsId, long offset, Instant payload,
                                                   Instant recordTs, double lat, double lon) {
        TelemetriaVehiculo evento = TelemetriaVehiculo.newBuilder()
                .setVehicleId(gpsId)
                .setLatitude(lat)
                .setLongitude(lon)
                .setSpeed(0.0)
                .setTimestamp(payload)
                .build();
        return new RegistroCrudoTelemetria(recordTs.toEpochMilli(), offset, evento);
    }

    public static RegistroCrudoTelemetria registro(String gpsId, long offset, Instant instante,
                                                   double lat, double lon) {
        return registro(gpsId, offset, instante, instante, lat, lon);
    }

    public static List<RegistroCrudoTelemetria> rutaRecta(String gpsId, Instant inicio, int cantidad,
                                                          long pasoSeg, double metrosPorPaso) {
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        for (int i = 0; i < cantidad; i++) {
            Instant t = inicio.plusSeconds(i * pasoSeg);
            registros.add(registro(gpsId, i, t, LAT + i * metrosPorPaso * METRO_EN_GRADOS_LAT, LON));
        }
        return registros;
    }

    public static List<RegistroCrudoTelemetria> nube(String gpsId, Instant inicio, int cantidad, long pasoSeg) {
        List<RegistroCrudoTelemetria> registros = new ArrayList<>();
        for (int i = 0; i < cantidad; i++) {
            Instant t = inicio.plusSeconds(i * pasoSeg);
            registros.add(registro(gpsId, i, t,
                    LAT + (i % 3) * 1e-5, LON + (i % 2) * 1e-5));
        }
        return registros;
    }

    public static DepuradorPuntos depurador() {
        DepuradorPuntos depurador = new DepuradorPuntos();
        ReflectionTestUtils.setField(depurador, "minLat", 19.8);
        ReflectionTestUtils.setField(depurador, "maxLat", 23.5);
        ReflectionTestUtils.setField(depurador, "minLon", -85.0);
        ReflectionTestUtils.setField(depurador, "maxLon", -74.0);
        ReflectionTestUtils.setField(depurador, "maxVelocidadKmh", 150.0);
        return depurador;
    }

    /** Decodificador Polyline estándar (5 decimales) usado como oracle independiente. */
    public static List<double[]> decodePolyline(String encoded) {
        List<double[]> puntos = new ArrayList<>();
        int index = 0, lat = 0, lng = 0;
        while (index < encoded.length()) {
            int[] delta = new int[2];
            for (int i = 0; i < 2; i++) {
                int shift = 0, result = 0, b;
                do {
                    b = encoded.charAt(index++) - 63;
                    result |= (b & 0x1f) << shift;
                    shift += 5;
                } while (b >= 0x20);
                delta[i] = ((result & 1) != 0) ? ~(result >> 1) : (result >> 1);
            }
            lat += delta[0];
            lng += delta[1];
            puntos.add(new double[]{lat / 1e5, lng / 1e5});
        }
        return puntos;
    }
}
