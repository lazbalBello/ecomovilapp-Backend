package com.ServiciosTransporte.Gestion.Historico.dto;

import java.time.Instant;
import java.util.List;

public record ConsultaRecorridoFiltro(
        List<Long> vehiculos,
        Instant desde,
        Instant hasta,
        Integer ultimasHoras,
        Integer duracionMinimaDetencionSeg
) {
    public ConsultaRecorridoFiltro(List<Long> vehiculos, Instant desde, Instant hasta, Integer ultimasHoras) {
        this(vehiculos, desde, hasta, ultimasHoras, null);
    }
}
