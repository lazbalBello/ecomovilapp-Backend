package com.ServiciosTransporte.Gestion.Historico.pipeline;

import com.ServiciosTransporte.Gestion.Historico.dto.DetencionDto;
import com.ServiciosTransporte.Gestion.Historico.dto.PuntoProcesado;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

@Component
public class DetectorDetenciones {

    public static final double RADIO_DETENCION_METROS = 10.0;
    public static final double TOLERANCIA_OUTLIER_METROS = 30.0;
    public static final long DURACION_MINIMA_DETENCION_SEG = 60L;
    public static final long UMBRAL_FUSION_GAP_MAX_SEG_FACTOR = 2L;
    public static final double UMBRAL_FUSION_DIST_METROS = 15.0;

    public record ResultadoDetenciones(
            List<DetencionDto> detenciones,
            List<PuntoProcesado> puntosColapsados
    ) {}

    public ResultadoDetenciones detectar(List<PuntoProcesado> puntos, int intervaloT) {
        return detectar(puntos, intervaloT, DURACION_MINIMA_DETENCION_SEG);
    }

    public ResultadoDetenciones detectar(List<PuntoProcesado> puntos, int intervaloT, long duracionMinimaSeg) {
        if (puntos == null || puntos.size() < 2) {
            return new ResultadoDetenciones(List.of(), puntos != null ? puntos : List.of());
        }

        long duracionMinima = Math.max(1L, duracionMinimaSeg);
        long saltoMaximoSeg = Math.max(3L * intervaloT, 120L);

        // Índice por identidad para localizar los vecinos (previo/siguiente) de cada grupo.
        Map<PuntoProcesado, Integer> indice = new IdentityHashMap<>();
        for (int k = 0; k < puntos.size(); k++) {
            indice.put(puntos.get(k), k);
        }

        List<List<PuntoProcesado>> gruposCandidatos = new ArrayList<>();
        List<PuntoProcesado> grupoActual = new ArrayList<>();
        PuntoProcesado ancla = puntos.get(0);
        grupoActual.add(ancla);

        int i = 1;
        while (i < puntos.size()) {
            PuntoProcesado p = puntos.get(i);
            double dist = GeoUtils.distanciaMetros(ancla.lat(), ancla.lon(), p.lat(), p.lon());

            if (p.corteAntes() || p.timestampSeg() - puntos.get(i - 1).timestampSeg() > saltoMaximoSeg) {
                cerrarGrupo(grupoActual, gruposCandidatos, duracionMinima);
                grupoActual = new ArrayList<>();
                ancla = p;
                grupoActual.add(ancla);
                i++;
            } else if (dist <= RADIO_DETENCION_METROS) {
                grupoActual.add(p);
                // Actualizar ancla con la mediana dinámica del grupo
                ancla = calcularPuntoMediana(grupoActual);
                i++;
            } else if (dist <= TOLERANCIA_OUTLIER_METROS && (i + 1) < puntos.size()) {
                // Evaluar si el siguiente punto vuelve al radio de 10m
                PuntoProcesado pSiguiente = puntos.get(i + 1);
                double distSiguiente = GeoUtils.distanciaMetros(ancla.lat(), ancla.lon(), pSiguiente.lat(), pSiguiente.lon());
                if (distSiguiente <= RADIO_DETENCION_METROS && !pSiguiente.corteAntes()) {
                    // Outlier tolerado: se salta el outlier y se añade el siguiente
                    grupoActual.add(pSiguiente);
                    ancla = calcularPuntoMediana(grupoActual);
                    i += 2;
                } else {
                    // Fin de la detención
                    cerrarGrupo(grupoActual, gruposCandidatos, duracionMinima);
                    grupoActual = new ArrayList<>();
                    ancla = p;
                    grupoActual.add(ancla);
                    i++;
                }
            } else {
                cerrarGrupo(grupoActual, gruposCandidatos, duracionMinima);
                grupoActual = new ArrayList<>();
                ancla = p;
                grupoActual.add(ancla);
                i++;
            }
        }
        cerrarGrupo(grupoActual, gruposCandidatos, duracionMinima);

        // Convertir grupos confirmados a DetencionInterna aplicando estimación de bordes D6.
        // El umbral de duración mínima se evalúa con la duración CRUDA; los bordes por punto medio
        // solo se usan para reportar inicio/fin/duración.
        List<DetencionInterna> confirmadas = new ArrayList<>();
        for (List<PuntoProcesado> grupo : gruposCandidatos) {
            int primerIdx = indice.get(grupo.get(0));
            int ultimoIdx = indice.get(grupo.get(grupo.size() - 1));
            PuntoProcesado previo = primerIdx > 0 ? puntos.get(primerIdx - 1) : null;
            PuntoProcesado siguiente = ultimoIdx + 1 < puntos.size() ? puntos.get(ultimoIdx + 1) : null;

            long inicioRaw = grupo.get(0).timestampSeg();
            long finRaw = grupo.get(grupo.size() - 1).timestampSeg();

            boolean abiertaInicio = previo == null
                    || grupo.get(0).corteAntes()
                    || (inicioRaw - previo.timestampSeg()) > saltoMaximoSeg;
            boolean abiertaFin = siguiente == null
                    || siguiente.corteAntes()
                    || (siguiente.timestampSeg() - finRaw) > saltoMaximoSeg;

            long inicioRep = abiertaInicio
                    ? inicioRaw
                    : Math.round((previo.timestampSeg() + inicioRaw) / 2.0);
            long finRep = abiertaFin
                    ? finRaw
                    : Math.round((finRaw + siguiente.timestampSeg()) / 2.0);
            if (inicioRep > finRep) {
                inicioRep = inicioRaw;
                finRep = finRaw;
            }
            long duracionRep = Math.max(0, finRep - inicioRep);

            PuntoProcesado mediana = calcularPuntoMediana(grupo);
            confirmadas.add(new DetencionInterna(
                    inicioRep,
                    finRep,
                    duracionRep,
                    intervaloT,
                    inicioRaw,
                    finRaw,
                    mediana.lat(),
                    mediana.lon(),
                    RADIO_DETENCION_METROS,
                    abiertaInicio,
                    abiertaFin,
                    grupo,
                    grupo.get(0).offsetKafka()
            ));
        }

        // Fusión de detenciones contiguas separadas por <= 2T y <= 15 m entre centros
        List<DetencionInterna> fusionadas = new ArrayList<>();
        for (DetencionInterna d : confirmadas) {
            if (fusionadas.isEmpty()) {
                fusionadas.add(d);
            } else {
                DetencionInterna anterior = fusionadas.get(fusionadas.size() - 1);
                long gapSeg = d.inicio - anterior.fin;
                double distCentros = GeoUtils.distanciaMetros(anterior.lat, anterior.lon, d.lat, d.lon);

                if (gapSeg <= intervaloT * UMBRAL_FUSION_GAP_MAX_SEG_FACTOR && distCentros <= UMBRAL_FUSION_DIST_METROS) {
                    // Fusionar
                    List<PuntoProcesado> todosPuntos = new ArrayList<>(anterior.puntos);
                    todosPuntos.addAll(d.puntos);
                    PuntoProcesado nuevaMediana = calcularPuntoMediana(todosPuntos);

                    long nuevoInicio = anterior.inicio;
                    long nuevoFin = d.fin;
                    long nuevaDuracion = nuevoFin - nuevoInicio;

                    fusionadas.set(fusionadas.size() - 1, new DetencionInterna(
                            nuevoInicio,
                            nuevoFin,
                            nuevaDuracion,
                            intervaloT,
                            anterior.inicioRaw,
                            d.finRaw,
                            nuevaMediana.lat(),
                            nuevaMediana.lon(),
                            RADIO_DETENCION_METROS,
                            anterior.abiertaAlInicio,
                            d.abiertaAlFinal,
                            todosPuntos,
                            anterior.offsetKafka()
                    ));
                } else {
                    fusionadas.add(d);
                }
            }
        }

        // Construir la lista final de DetencionDto
        List<DetencionDto> dtos = new ArrayList<>();
        for (DetencionInterna f : fusionadas) {
            dtos.add(new DetencionDto(
                    f.inicio,
                    f.fin,
                    f.duracionSeg,
                    f.margenSeg,
                    f.lat,
                    f.lon,
                    f.radioM,
                    f.abiertaAlInicio,
                    f.abiertaAlFinal
            ));
        }

        // Colapso de puntos en el trazo: los puntos que caen dentro del intervalo CRUDO de una
        // detención se reemplazan por un único vértice con la mediana de la detención.
        List<PuntoProcesado> colapsados = new ArrayList<>();
        int pIdx = 0;

        for (DetencionInterna det : fusionadas) {
            // Añadir puntos anteriores a la detención
            while (pIdx < puntos.size() && puntos.get(pIdx).timestampSeg() < det.inicioRaw) {
                colapsados.add(puntos.get(pIdx));
                pIdx++;
            }

            // Vértice único de la detención; conserva el corte si el primer punto lo marcaba
            boolean corteVertice = pIdx < puntos.size() && puntos.get(pIdx).corteAntes();
            colapsados.add(new PuntoProcesado(
                    det.inicioRaw,
                    det.lat,
                    det.lon,
                    0.0,
                    false,
                    det.offsetKafka(),
                    corteVertice
            ));

            // Saltar los puntos que pertenecieron a esta detención (rango crudo)
            while (pIdx < puntos.size() && puntos.get(pIdx).timestampSeg() <= det.finRaw) {
                pIdx++;
            }
        }

        // Añadir los puntos restantes tras la última detención
        while (pIdx < puntos.size()) {
            colapsados.add(puntos.get(pIdx));
            pIdx++;
        }

        return new ResultadoDetenciones(dtos, colapsados);
    }

    private void cerrarGrupo(List<PuntoProcesado> grupo,
                             List<List<PuntoProcesado>> gruposConfirmados,
                             long duracionMinimaSeg) {
        if (grupo.size() >= 2) {
            long inicio = grupo.get(0).timestampSeg();
            long fin = grupo.get(grupo.size() - 1).timestampSeg();
            if ((fin - inicio) >= duracionMinimaSeg) {
                gruposConfirmados.add(new ArrayList<>(grupo));
            }
        }
    }

    private PuntoProcesado calcularPuntoMediana(List<PuntoProcesado> grupo) {
        List<Double> lats = grupo.stream().map(PuntoProcesado::lat).toList();
        List<Double> lons = grupo.stream().map(PuntoProcesado::lon).toList();
        double medLat = GeoUtils.calcularMediana(lats);
        double medLon = GeoUtils.calcularMediana(lons);
        return new PuntoProcesado(grupo.get(0).timestampSeg(), medLat, medLon, 0.0, false, grupo.get(0).offsetKafka());
    }

    private record DetencionInterna(
            long inicio,
            long fin,
            long duracionSeg,
            long margenSeg,
            long inicioRaw,
            long finRaw,
            double lat,
            double lon,
            double radioM,
            boolean abiertaAlInicio,
            boolean abiertaAlFinal,
            List<PuntoProcesado> puntos,
            long offsetKafka
    ) {}
}
