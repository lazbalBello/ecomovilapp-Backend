package com.ServiciosTransporte.Gestion.Historico.dto;

public record ResumenRecorridoDto(
        double distanciaM,
        long tiempoMovimientoSeg,
        long tiempoDetenidoSeg,
        int nDetenciones,
        int puntosTotales
) {}
