package com.ServiciosTransporte.Gestion.Historico.pipeline;

import com.ServiciosTransporte.Gestion.Historico.dto.PuntoProcesado;
import com.ServiciosTransporte.Gestion.Historico.kafka.RegistroCrudoTelemetria;
import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

@Component
public class DepuradorPuntos {

    @Value("${historico.geo.cuba.min-lat:19.8}")
    private double minLat;

    @Value("${historico.geo.cuba.max-lat:23.5}")
    private double maxLat;

    @Value("${historico.geo.cuba.min-lon:-85.0}")
    private double minLon;

    @Value("${historico.geo.cuba.max-lon:-74.0}")
    private double maxLon;

    @Value("${historico.depuracion.max-velocidad-kmh:150.0}")
    private double maxVelocidadKmh = 150.0;

    public record ResultadoDepuracion(
            List<PuntoProcesado> puntos,
            int intervaloReporteSeg,
            int puntosConHoraCorregida,
            double porcentajeHoraCorregida
    ) {}

    private static class Candidato {
        final Long payloadMs;   // hora del GPS (puede ser null)
        final long recordTs;    // hora de Kafka (LogAppendTime)
        final long offset;      // offset en partición (desempate de orden)
        final double lat;
        final double lon;
        final Double speed;
        long efectivo;          // hora efectiva tras clasificación (epoch ms)
        boolean corregida;      // si el sistema ajustó la hora
        Long retraso;           // recordTs - payloadMs, solo para sospechosos

        Candidato(Long payloadMs, long recordTs, long offset, double lat, double lon, Double speed) {
            this.payloadMs = payloadMs;
            this.recordTs = recordTs;
            this.offset = offset;
            this.lat = lat;
            this.lon = lon;
            this.speed = speed;
        }
    }

    public ResultadoDepuracion depurar(List<RegistroCrudoTelemetria> registrosCrudos, Instant desde, Instant hasta) {
        if (registrosCrudos == null || registrosCrudos.isEmpty()) {
            return new ResultadoDepuracion(List.of(), 120, 0, 0.0);
        }

        long ahoraMs = Instant.now().toEpochMilli();
        long ahoraMas5Min = ahoraMs + 300_000L;
        long limiteAntiguedadMs = Instant.now().minus(Duration.ofDays(14)).toEpochMilli();

        // 1. Candidatos con filtro geográfico de Cuba
        List<Candidato> candidatos = new ArrayList<>();
        for (RegistroCrudoTelemetria reg : registrosCrudos) {
            TelemetriaVehiculo ev = reg.evento();
            if (ev == null || ev.getLatitude() == null || ev.getLongitude() == null) {
                continue;
            }
            double lat = ev.getLatitude();
            double lon = ev.getLongitude();
            if ((lat == 0.0 && lon == 0.0) || lat < minLat || lat > maxLat || lon < minLon || lon > maxLon) {
                continue;
            }
            Long payloadMs = ev.getTimestamp() != null ? ev.getTimestamp().toEpochMilli() : null;
            candidatos.add(new Candidato(payloadMs, reg.recordTimestamp(), reg.offset(), lat, lon, ev.getSpeed()));
        }

        if (candidatos.isEmpty()) {
            return new ResultadoDepuracion(List.of(), 120, 0, 0.0);
        }

        // 2. Dedup exacto ANTES de sustituir horas: mismo (payload, lat, lon) = mismo fix reenviado.
        //    Se conserva la primera ocurrencia (offset menor). Los reenvíos de un mismo lote de Kafka
        //    comparten recordTs pero tienen payloads distintos (spaciados por T), así que no colapsan.
        List<Candidato> deduplicados = new ArrayList<>();
        Set<String> clavesVistas = new HashSet<>();
        for (Candidato c : candidatos) {
            String clave = (c.payloadMs == null ? "NULL:" + c.recordTs : c.payloadMs + "") + "|" + c.lat + "|" + c.lon;
            if (clavesVistas.add(clave)) {
                deduplicados.add(c);
            }
        }

        // 3. Clasificación horaria
        List<Candidato> sospechosos = new ArrayList<>();
        for (Candidato c : deduplicados) {
            if (c.payloadMs == null) {
                c.efectivo = c.recordTs;
                c.corregida = true;
            } else {
                long retraso = c.recordTs - c.payloadMs;
                if (Math.abs(retraso) <= 300_000L) {
                    // Dentro de 5 min del reloj de Kafka: hora del payload
                    c.efectivo = c.payloadMs;
                    c.corregida = false;
                } else if (c.payloadMs > ahoraMas5Min) {
                    // Fecha futura: reloj GPS incoherente
                    c.efectivo = c.recordTs;
                    c.corregida = true;
                } else if (c.payloadMs < limiteAntiguedadMs) {
                    // Fecha antigua (ej. año 2000): reloj GPS incoherente
                    c.efectivo = c.recordTs;
                    c.corregida = true;
                } else {
                    c.retraso = retraso;
                    sospechosos.add(c);
                }
            }
        }

        // 3b. Desfase sistemático: retraso estable (mediana > 5 min, dispersión <= 2 min)
        //    sobre >= 5 sospechosos => hora verdadera ~= payload + mediana(retraso).
        if (sospechosos.size() >= 5) {
            List<Long> retrasos = sospechosos.stream().map(c -> c.retraso).toList();
            long mediana = calcularMedianaLong(retrasos);
            long mad = calcularMedianaLong(
                    retrasos.stream().map(r -> Math.abs(r - mediana)).toList());
            if (Math.abs(mediana) > 300_000L && mad <= 120_000L) {
                for (Candidato c : sospechosos) {
                    c.efectivo = c.payloadMs + mediana;
                    c.corregida = true;
                }
                sospechosos.clear();
            }
        }

        // 3c. Sospechosos restantes: retraso > 0 => reenvío de buffer legítimo (hora del payload);
        //    otro caso => reloj incoherente, se usa hora de Kafka.
        for (Candidato c : sospechosos) {
            if (c.retraso > 0) {
                c.efectivo = c.payloadMs;
                c.corregida = false;
            } else {
                c.efectivo = c.recordTs;
                c.corregida = true;
            }
        }

        // 4. Ordenar por hora efectiva; desempate por offset de Kafka (orden estable)
        List<PuntoProcesado> puntos = deduplicados.stream()
                .map(c -> new PuntoProcesado(c.efectivo / 1000L, c.lat, c.lon, c.speed, c.corregida, c.offset))
                .sorted(Comparator.comparingLong(PuntoProcesado::timestampSeg)
                        .thenComparingLong(PuntoProcesado::offsetKafka))
                .toList();

        // 5. Deduplicación secundaria: colapsa mismo segundo SOLO si no hay movimiento real.
        //    (sin hora GPS => recordTs; varios fixes pueden caer en el mismo segundo)
        List<PuntoProcesado> dedupT = new ArrayList<>();
        PuntoProcesado ultimo = null;
        List<Double> deltasT = new ArrayList<>();
        for (PuntoProcesado p : puntos) {
            if (ultimo == null) {
                dedupT.add(p);
                ultimo = p;
            } else {
                long delta = p.timestampSeg() - ultimo.timestampSeg();
                double dist = GeoUtils.distanciaMetros(ultimo.lat(), ultimo.lon(), p.lat(), p.lon());
                if (delta < 0) {
                    // puede ser ráfaga mismo-segundo desplazada por +1s sintético; aceptar solo si hay movimiento real
                    if (-delta <= 30 && dist > 10.0) {
                        p = new PuntoProcesado(ultimo.timestampSeg() + 1, p.lat(), p.lon(), p.speed(), p.horaCorregida(), p.offsetKafka(), p.corteAntes());
                        delta = 1;
                    } else {
                        continue; // fuera de orden residual / duplicado
                    }
                } else if (delta == 0 && dist <= 10.0) {
                    continue; // duplicado real mismo instante/sin movimiento
                } else if (delta == 0) {
                    // mismo segundo pero se movió: conserva geometría con +1s sintético encadenado
                    p = new PuntoProcesado(ultimo.timestampSeg() + 1, p.lat(), p.lon(), p.speed(), p.horaCorregida(), p.offsetKafka(), p.corteAntes());
                    delta = 1;
                }
                dedupT.add(p);
                deltasT.add((double) delta);
                ultimo = p;
            }
        }

        // 6. Intervalo de reporte T mediano (respaldo 120s si < 5 muestras)
        int intervaloT = 120;
        if (deltasT.size() >= 5) {
            double mediana = GeoUtils.calcularMediana(deltasT);
            intervaloT = Math.max(1, (int) Math.round(mediana));
        }

        // 7. Filtro de saltos con velocidad POR SALTO y segmentación explícita.
        //    - La velocidad se mide entre muestras consecutivas (no contra un ancla envejecida),
        //      evitando que el Δt acumulado "diluya" un salto real.
        //    - Un salto no plausible abre una racha "pendiente": si los puntos vuelven al ancla es
        //      ruido (se descarta); si forman una trayectoria coherente es movimiento real y se
        //      acepta marcando un corte (nuevo tramo) para no dibujar una cuerda recta.
        List<PuntoProcesado> aceptados = new ArrayList<>();
        List<PuntoProcesado> pendientes = new ArrayList<>();

        for (PuntoProcesado p : dedupT) {
            if (aceptados.isEmpty() && pendientes.isEmpty()) {
                aceptados.add(p);
                continue;
            }

            // `previo` es siempre la muestra inmediatamente anterior en el tiempo (aceptada o pendiente).
            PuntoProcesado previo = pendientes.isEmpty()
                    ? aceptados.get(aceptados.size() - 1)
                    : pendientes.get(pendientes.size() - 1);

            if (pendientes.isEmpty()) {
                PuntoProcesado ancla = aceptados.get(aceptados.size() - 1);
                if (saltoPlausible(ancla, p)) {
                    aceptados.add(p);
                } else {
                    pendientes.add(p);
                }
            } else {
                PuntoProcesado ultimoAceptado = aceptados.get(aceptados.size() - 1);
                boolean vuelveAlAncla = saltoPlausible(ultimoAceptado, p);
                boolean rafaga = !saltoPlausible(previo, p) && esRafagaSintetica(previo, p);
                boolean continuaRacha = saltoPlausible(previo, p) || rafaga;

                if (vuelveAlAncla) {
                    // La racha fue ruido: se descarta y se conserva el ancla.
                    pendientes.clear();
                    aceptados.add(p);
                } else if (continuaRacha && rachaCoherente(pendientes)) {
                    // Movimiento real sostenido: se confirma con corte explícito.
                    confirmarMovimiento(aceptados, pendientes, p, rafaga);
                    pendientes.clear();
                } else {
                    pendientes.add(p);
                }
            }
        }

        // Racha final sin resolver: solo se confirma si es coherente y tiene >= 2 puntos.
        if (!pendientes.isEmpty() && pendientes.size() >= 2 && rachaCoherente(pendientes)) {
            confirmarMovimiento(aceptados, pendientes, null, false);
        }
        pendientes.clear();

        // 8. Recortar al intervalo solicitado [desde, hasta]
        long desdeSeg = desde.getEpochSecond();
        long hastaSeg = hasta.getEpochSecond();
        List<PuntoProcesado> enVentana = aceptados.stream()
                .filter(p -> p.timestampSeg() >= desdeSeg && p.timestampSeg() <= hastaSeg)
                .toList();

        int totalPuntos = enVentana.size();
        int corregidosEnVentana = (int) enVentana.stream().filter(PuntoProcesado::horaCorregida).count();
        double porcentaje = totalPuntos > 0 ? (corregidosEnVentana * 100.0) / totalPuntos : 0.0;

        return new ResultadoDepuracion(enVentana, intervaloT, corregidosEnVentana, Math.round(porcentaje * 100.0) / 100.0);
    }

    /**
     * Determina si el salto entre dos muestras consecutivas es físicamente plausible.
     * Un tramo corto (&lt;= 50 m) siempre lo es. Para saltos mayores se exige que la velocidad
     * implícita no supere el umbral; si el dispositivo reporta una velocidad consistente con el
     * salto, se acepta como movimiento real aunque supere el umbral (p. ej. GPS con velocidad).
     */
    private boolean saltoPlausible(PuntoProcesado a, PuntoProcesado b) {
        double dist = GeoUtils.distanciaMetros(a.lat(), a.lon(), b.lat(), b.lon());
        if (dist <= 50.0) {
            return true;
        }
        long dt = Math.max(1L, b.timestampSeg() - a.timestampSeg());
        double velKmH = (dist / dt) * 3.6;
        if (velKmH <= maxVelocidadKmh) {
            return true;
        }
        Double speed = b.speed();
        return speed != null && speed > 0
                && speed >= velKmH * 0.6 && speed <= velKmH * 1.4;
    }

    /** Comprueba que todos los saltos internos de una racha pendiente son plausibles. */
    private boolean rachaCoherente(List<PuntoProcesado> racha) {
        if (racha.size() < 2) {
            return true;
        }
        double rumboReferencia = 0.0;
        double distanciaReferencia = 0.0;
        boolean rafaga = false;
        for (int i = 1; i < racha.size(); i++) {
            PuntoProcesado a = racha.get(i - 1);
            PuntoProcesado b = racha.get(i);
            boolean saltoNormal = saltoPlausible(a, b);
            boolean saltoRafaga = esRafagaSintetica(a, b);
            if (!saltoNormal && !saltoRafaga) {
                return false;
            }
            double distancia = GeoUtils.distanciaMetros(a.lat(), a.lon(), b.lat(), b.lon());
            double rumbo = rumboGrados(a, b);
            if (i == 1) {
                rumboReferencia = rumbo;
                distanciaReferencia = distancia;
                rafaga = saltoRafaga;
                continue;
            }
            if ((rafaga || saltoRafaga)
                    && (Math.abs(diferenciaAngulos(rumbo, rumboReferencia)) > 25.0
                    || distancia > distanciaReferencia * 2.0
                    || distancia < distanciaReferencia * 0.5)) {
                return false;
            }
        }
        return true;
    }

    private boolean esRafagaSintetica(PuntoProcesado a, PuntoProcesado b) {
        long dt = b.timestampSeg() - a.timestampSeg();
        if (dt != 1L) {
            return false;
        }
        double distancia = GeoUtils.distanciaMetros(a.lat(), a.lon(), b.lat(), b.lon());
        double velocidad = b.speed() == null ? 0.0 : b.speed();
        return distancia > 50.0 && distancia <= 1000.0 && velocidad <= 0.0;
    }

    private double rumboGrados(PuntoProcesado a, PuntoProcesado b) {
        double dLon = Math.toRadians(b.lon() - a.lon());
        double lat1 = Math.toRadians(a.lat());
        double lat2 = Math.toRadians(b.lat());
        double y = Math.sin(dLon) * Math.cos(lat2);
        double x = Math.cos(lat1) * Math.sin(lat2)
                - Math.sin(lat1) * Math.cos(lat2) * Math.cos(dLon);
        return (Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0;
    }

    private double diferenciaAngulos(double a, double b) {
        double diferencia = Math.abs(a - b) % 360.0;
        return diferencia > 180.0 ? 360.0 - diferencia : diferencia;
    }

    /**
     * Confirma una trayectoria real que había quedado pendiente: poda un posible origen espurio y
     * añade los puntos marcando el primero como inicio de tramo (corte) para que no se una con una
     * línea recta al segmento anterior.
     */
    private void confirmarMovimiento(List<PuntoProcesado> aceptados,
                                     List<PuntoProcesado> pendientes,
                                     PuntoProcesado extra,
                                     boolean rafagaSintetica) {
        if (pendientes.isEmpty()) {
            if (extra != null) {
                aceptados.add(extra);
            }
            return;
        }

        PuntoProcesado inicioNuevo = pendientes.get(0);
        if (!rafagaSintetica) {
            podarOrigenEspurio(aceptados, inicioNuevo);
        }
        boolean cortar = !aceptados.isEmpty();

        aceptados.add(new PuntoProcesado(
                inicioNuevo.timestampSeg(), inicioNuevo.lat(), inicioNuevo.lon(),
                inicioNuevo.speed(), inicioNuevo.horaCorregida(), inicioNuevo.offsetKafka(), cortar));
        for (int i = 1; i < pendientes.size(); i++) {
            aceptados.add(pendientes.get(i));
        }
        if (extra != null) {
            aceptados.add(extra);
        }
    }

    /**
     * Si los puntos aceptados son un cluster inicial pequeño (<= 3 puntos, todos cercanos) y muy
     * alejado del nuevo trazo, se asume que el origen era espurio y se descarta para no dejar un
     * tramo fantasma. No toca trazas largas legítimas.
     */
    private void podarOrigenEspurio(List<PuntoProcesado> aceptados, PuntoProcesado nuevoAncla) {
        if (aceptados.isEmpty() || aceptados.size() > 3) {
            return;
        }
        PuntoProcesado referencia = aceptados.get(0);
        boolean cluster = aceptados.stream().allMatch(p ->
                GeoUtils.distanciaMetros(referencia.lat(), referencia.lon(), p.lat(), p.lon()) < 150.0);
        boolean lejos = aceptados.stream().allMatch(p ->
                GeoUtils.distanciaMetros(p.lat(), p.lon(), nuevoAncla.lat(), nuevoAncla.lon()) > 100.0);
        if (cluster && lejos) {
            aceptados.clear();
        }
    }

    private static long calcularMedianaLong(List<Long> valores) {
        List<Long> ordenados = new ArrayList<>(valores);
        ordenados.sort(Long::compareTo);
        int n = ordenados.size();
        if (n % 2 == 0) {
            return (ordenados.get(n / 2 - 1) + ordenados.get(n / 2)) / 2;
        }
        return ordenados.get(n / 2);
    }
}
