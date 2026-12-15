package com.ServiciosTransporte.Gestion.Historico.dto;

import java.util.List;

public record RecorridoVehiculoResponse(
        Long vehiculoId,
        EstadoRecorrido estado,
        int intervaloReporteSeg,
        int puntosConHoraCorregida,
        double porcentajeHoraCorregida,
        ResumenRecorridoDto resumen,
        List<TramoRecorridoDto> tramos,
        List<DetencionDto> detenciones,
        Long datosDesdeSeg          // Epoch segundos UTC del dato más antiguo disponible (solo PARCIAL/SIN_DATOS por corte de retención)
) {}
