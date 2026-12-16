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
        Long datosDesdeSeg,
        List<PuntoRecorridoDto> puntos
) {
    public RecorridoVehiculoResponse(Long vehiculoId, EstadoRecorrido estado, int intervaloReporteSeg, int puntosConHoraCorregida,
                                      double porcentajeHoraCorregida, ResumenRecorridoDto resumen,
                                      List<TramoRecorridoDto> tramos, List<DetencionDto> detenciones, Long datosDesdeSeg) {
        this(vehiculoId, estado, intervaloReporteSeg, puntosConHoraCorregida, porcentajeHoraCorregida, resumen, tramos, detenciones, datosDesdeSeg, List.of());
    }
}
