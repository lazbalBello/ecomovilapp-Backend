package com.ServiciosTransporte.Gestion.Historico.dto;

public record PuntoProcesado(
        long timestampSeg,     // Epoch segundos UTC
        double lat,
        double lon,
        Double speed,
        boolean horaCorregida,
        long offsetKafka,
        boolean corteAntes     // true si este punto inicia un nuevo tramo tras un salto no plausible
) {
    public PuntoProcesado(long timestampSeg, double lat, double lon,
                          Double speed, boolean horaCorregida, long offsetKafka) {
        this(timestampSeg, lat, lon, speed, horaCorregida, offsetKafka, false);
    }
}
