package com.ServiciosTransporte.Ecomoviles_Ingestor_Reactivo.Servicios;

import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Valida los campos críticos de la telemetría (descartando el mensaje si fallan)
 * y sanea los campos secundarios/opcionales (normalizándolos a {@code null} con {@code log.warn}).
 */
@Slf4j
@Component
public class ValidadorNormalizadorTelemetria {

    private final ServicioAutorizacionGps authorizationService;
    private final double minLat;
    private final double maxLat;
    private final double minLon;
    private final double maxLon;
    private final double alertaSpeedKmh;
    private final double maxSpeedKmh;

    public ValidadorNormalizadorTelemetria(ServicioAutorizacionGps authorizationService) {
        this(authorizationService, 19.8, 23.5, -85.0, -74.0, 50.0, 150.0);
    }

    @Autowired
    public ValidadorNormalizadorTelemetria(
            ServicioAutorizacionGps authorizationService,
            @Value("${ingestor.geo.cuba.min-lat:19.8}") double minLat,
            @Value("${ingestor.geo.cuba.max-lat:23.5}") double maxLat,
            @Value("${ingestor.geo.cuba.min-lon:-85.0}") double minLon,
            @Value("${ingestor.geo.cuba.max-lon:-74.0}") double maxLon,
            @Value("${ingestor.validacion.alerta-speed-kmh:50.0}") double alertaSpeedKmh,
            @Value("${ingestor.validacion.max-speed-kmh:150.0}") double maxSpeedKmh) {
        this.authorizationService = authorizationService;
        this.minLat = minLat;
        this.maxLat = maxLat;
        this.minLon = minLon;
        this.maxLon = maxLon;
        this.alertaSpeedKmh = alertaSpeedKmh;
        this.maxSpeedKmh = maxSpeedKmh;
    }

    /**
     * Valida y normaliza el evento hacia una instancia uniforme de {@link TelemetriaVehiculo}.
     *
     * @return {@code Optional.empty()} si falla algún dato crítico; en caso contrario el evento saneado.
     */
    public Optional<TelemetriaVehiculo> validarYNormalizar(TelemetriaVehiculo data) {
        if (data == null) {
            return Optional.empty();
        }

        // 1. Crítico: vehicleId presente, no vacío tras trim() y autorizado
        String vehicleId = data.getVehicleId() != null ? data.getVehicleId().toString().trim() : "";
        if (vehicleId.isEmpty()) {
            log.warn("Telemetría DESCARTADA: vehicleId nulo o vacío");
            return Optional.empty();
        }
        if (!authorizationService.isAuthorized(vehicleId)) {
            log.warn("Telemetría DESCARTADA: Dispositivo GPS [{}] no autorizado en el sistema", vehicleId);
            return Optional.empty();
        }

        // 2. Crítico: latitud y longitud no nulas, finitas, distintas de (0,0) y dentro de rango + caja de Cuba
        Double lat = data.getLatitude();
        Double lon = data.getLongitude();
        if (lat == null || lon == null || !Double.isFinite(lat) || !Double.isFinite(lon)) {
            log.warn("Telemetría DESCARTADA [{}]: Coordenadas nulas o no finitas (lat={}, lon={})", vehicleId, lat, lon);
            return Optional.empty();
        }
        if (lat == 0.0 && lon == 0.0) {
            log.warn("Telemetría DESCARTADA [{}]: Coordenadas (0.0, 0.0) inválidas", vehicleId);
            return Optional.empty();
        }
        if (Math.abs(lat) > 90.0 || Math.abs(lon) > 180.0) {
            log.warn("Telemetría DESCARTADA [{}]: Coordenadas fuera de límites geográficos globales (lat={}, lon={})",
                    vehicleId, lat, lon);
            return Optional.empty();
        }
        if (lat < minLat || lat > maxLat || lon < minLon || lon > maxLon) {
            log.warn("Telemetría DESCARTADA [{}]: Coordenadas fuera del bounding box de Cuba (lat={}, lon={})",
                    vehicleId, lat, lon);
            return Optional.empty();
        }

        // 3. Crítico: timestamp presente como Instant válido
        Instant timestamp = data.getTimestamp();
        if (timestamp == null) {
            log.warn("Telemetría DESCARTADA [{}]: Timestamp nulo", vehicleId);
            return Optional.empty();
        }

        // 4. Secundarios: sanear a null con log.warn si fallan
        Double speed = normalizarVelocidad(vehicleId, data.getSpeed());
        Double batteryLevel = normalizarBateria(vehicleId, data.getBatteryLevel());
        Map<CharSequence, CharSequence> additionalData = normalizarAdditionalData(vehicleId, data.getAdditionalData());

        TelemetriaVehiculo normalizado = TelemetriaVehiculo.newBuilder()
                .setVehicleId(vehicleId)
                .setLatitude(lat)
                .setLongitude(lon)
                .setSpeed(speed)
                .setBatteryLevel(batteryLevel)
                .setTimestamp(timestamp)
                .setAdditionalData(additionalData)
                .build();

        return Optional.of(normalizado);
    }

    private Double normalizarVelocidad(String vehicleId, Double speed) {
        if (speed == null) {
            return null;
        }
        if (!Double.isFinite(speed) || speed < 0.0 || speed > maxSpeedKmh) {
            log.warn("Campo secundario [speed] rechazado -> null para [{}]: valor={} (rango permitido [0.0, {}] km/h)",
                    vehicleId, speed, maxSpeedKmh);
            return null;
        }
        if (speed > alertaSpeedKmh) {
            log.warn("ALERTA velocidad alta para [{}]: {} km/h (supera umbral de {} km/h)",
                    vehicleId, speed, alertaSpeedKmh);
        }
        return speed;
    }

    private Double normalizarBateria(String vehicleId, Double batteryLevel) {
        if (batteryLevel == null) {
            return null;
        }
        if (!Double.isFinite(batteryLevel) || batteryLevel < 0.0 || batteryLevel > 100.0) {
            log.warn("Campo secundario [batteryLevel] rechazado -> null para [{}]: valor={} (rango permitido [0.0, 100.0])",
                    vehicleId, batteryLevel);
            return null;
        }
        return batteryLevel;
    }

    private Map<CharSequence, CharSequence> normalizarAdditionalData(
            String vehicleId, Map<CharSequence, CharSequence> raw) {
        if (raw == null) {
            return null;
        }
        Map<CharSequence, CharSequence> limpio = new LinkedHashMap<>();
        boolean huboInvalido = false;
        for (Map.Entry<CharSequence, CharSequence> entry : raw.entrySet()) {
            CharSequence k = entry.getKey();
            CharSequence v = entry.getValue();
            if (k == null || k.toString().isBlank() || v == null) {
                huboInvalido = true;
                continue;
            }
            limpio.put(k.toString().trim(), v.toString());
        }
        if (huboInvalido) {
            log.warn("Campo secundario [additionalData] saneado para [{}]: se omitieron entradas con clave/valor nulo o vacío",
                    vehicleId);
        }
        return limpio.isEmpty() ? null : limpio;
    }
}
