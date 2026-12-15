package com.ServiciosTransporte.Gestion.Historico.dto;

import java.util.List;

public record RecorridosHistoricosResponse(
        String version,
        long generadoEn,       // Epoch segundos UTC
        long desde,            // Epoch segundos UTC
        long hasta,            // Epoch segundos UTC
        String fuente,         // "KAFKA"
        List<RecorridoVehiculoResponse> vehiculos
) {}
