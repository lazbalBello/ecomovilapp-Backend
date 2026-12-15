package com.ServiciosTransporte.Gestion.Historico.pipeline;

import com.ServiciosTransporte.Gestion.Historico.dto.DetencionDto;
import com.ServiciosTransporte.Gestion.Historico.dto.PuntoProcesado;
import com.ServiciosTransporte.Gestion.Historico.dto.ResumenRecorridoDto;
import com.ServiciosTransporte.Gestion.Historico.dto.TramoRecorridoDto;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

@Component
public class GeneradorTramos {

    public record ResultadoTramos(
            List<TramoRecorridoDto> tramos,
            ResumenRecorridoDto resumen
    ) {}

    public ResultadoTramos generar(List<PuntoProcesado> puntosColapsados, List<DetencionDto> detenciones, int intervaloT, int puntosOriginalesTotales) {
        if (puntosColapsados == null || puntosColapsados.isEmpty()) {
            return new ResultadoTramos(
                    List.of(),
                    new ResumenRecorridoDto(0.0, 0L, 0L, 0, 0)
            );
        }

        long umbralHuecoSeg = Math.max(3L * intervaloT, 120L);

        List<List<PuntoProcesado>> segmentos = new ArrayList<>();
        List<PuntoProcesado> segmentoActual = new ArrayList<>();
        segmentoActual.add(puntosColapsados.get(0));

        for (int i = 1; i < puntosColapsados.size(); i++) {
            PuntoProcesado anterior = puntosColapsados.get(i - 1);
            PuntoProcesado actual = puntosColapsados.get(i);
            long deltaT = actual.timestampSeg() - anterior.timestampSeg();

            if (deltaT > umbralHuecoSeg || actual.corteAntes()) {
                // Hueco temporal o corte explícito por salto no plausible: nuevo tramo
                segmentos.add(segmentoActual);
                segmentoActual = new ArrayList<>();
            }
            segmentoActual.add(actual);
        }
        segmentos.add(segmentoActual);

        List<TramoRecorridoDto> tramos = new ArrayList<>();
        double distanciaTotal = 0.0;

        for (List<PuntoProcesado> seg : segmentos) {
            if (seg.isEmpty()) continue;

            long inicio = seg.get(0).timestampSeg();
            long fin = seg.get(seg.size() - 1).timestampSeg();

            double distTramo = 0.0;
            List<double[]> coords = new ArrayList<>();

            for (int i = 0; i < seg.size(); i++) {
                PuntoProcesado p = seg.get(i);
                coords.add(new double[]{p.lat(), p.lon()});
                if (i > 0) {
                    PuntoProcesado prev = seg.get(i - 1);
                    distTramo += GeoUtils.distanciaMetros(prev.lat(), prev.lon(), p.lat(), p.lon());
                }
            }

            distTramo = Math.round(distTramo * 100.0) / 100.0;
            distanciaTotal += distTramo;
            String polyline = PolylineEncoder.encode(coords);

            tramos.add(new TramoRecorridoDto(inicio, fin, polyline, distTramo));
        }

        distanciaTotal = Math.round(distanciaTotal * 100.0) / 100.0;

        long tiempoDetenidoSeg = 0L;
        if (detenciones != null) {
            for (DetencionDto d : detenciones) {
                tiempoDetenidoSeg += d.duracionSeg();
            }
        }

        long tiempoTotal = 0L;
        for (List<PuntoProcesado> seg : segmentos) {
            if (seg.size() >= 2) {
                tiempoTotal += seg.get(seg.size() - 1).timestampSeg() - seg.get(0).timestampSeg();
            }
        }
        if (tiempoTotal == 0L && tiempoDetenidoSeg > 0L) {
            tiempoTotal = tiempoDetenidoSeg;
        }
        tiempoDetenidoSeg = Math.min(tiempoDetenidoSeg, tiempoTotal);
        long tiempoMovimientoSeg = Math.max(0, tiempoTotal - tiempoDetenidoSeg);

        ResumenRecorridoDto resumen = new ResumenRecorridoDto(
                distanciaTotal,
                tiempoMovimientoSeg,
                tiempoDetenidoSeg,
                detenciones != null ? detenciones.size() : 0,
                puntosOriginalesTotales
        );

        return new ResultadoTramos(tramos, resumen);
    }
}
