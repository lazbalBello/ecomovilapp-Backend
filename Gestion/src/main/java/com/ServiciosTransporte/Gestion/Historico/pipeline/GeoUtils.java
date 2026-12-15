package com.ServiciosTransporte.Gestion.Historico.pipeline;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class GeoUtils {

    public static final double RADIO_TIERRA_METROS = 6371000.0;

    private GeoUtils() {}

    /**
     * Calcula la distancia geodésica entre dos puntos en metros mediante la fórmula de Haversine.
     */
    public static double distanciaMetros(double lat1, double lon1, double lat2, double lon2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
                   Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
                   Math.sin(dLon / 2) * Math.sin(dLon / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return RADIO_TIERRA_METROS * c;
    }

    /**
     * Calcula la mediana de una lista de números de doble precisión.
     */
    public static double calcularMediana(List<Double> valores) {
        if (valores == null || valores.isEmpty()) {
            return 0.0;
        }
        List<Double> ordenados = new ArrayList<>(valores);
        Collections.sort(ordenados);
        int n = ordenados.size();
        if (n % 2 != 0) {
            return ordenados.get(n / 2);
        }
        return (ordenados.get((n / 2) - 1) + ordenados.get(n / 2)) / 2.0;
    }
}
