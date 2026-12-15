package com.ServiciosTransporte.Gestion.Historico.dto;

public record DetencionDto(
        long inicio,           // Epoch segundos UTC
        long fin,              // Epoch segundos UTC
        long duracionSeg,
        long margenSeg,        // = T mediano
        double lat,            // Mediana latitud
        double lon,            // Mediana longitud
        double radioM,
        boolean abiertaAlInicio,
        boolean abiertaAlFinal
) {}
