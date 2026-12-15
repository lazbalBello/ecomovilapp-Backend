package com.ServiciosTransporte.Gestion.Historico.dto;

public record TramoRecorridoDto(
        long inicio,           // Epoch segundos UTC
        long fin,              // Epoch segundos UTC
        String polyline,       // Polyline codificada (5 decimales)
        double distanciaM      // Distancia calculada en metros
) {}
