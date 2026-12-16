package com.ServiciosTransporte.Gestion.Historico.dto;

public record PuntoRecorridoDto(
        double lat,
        double lon,
        long ts,
        Double velocidad
) {}
