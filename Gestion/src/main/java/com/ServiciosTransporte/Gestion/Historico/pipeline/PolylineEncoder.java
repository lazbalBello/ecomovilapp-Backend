package com.ServiciosTransporte.Gestion.Historico.pipeline;

import java.util.List;

/**
 * Codificador Polyline estándar de Google (precisión de 5 decimales).
 */
public final class PolylineEncoder {

    private PolylineEncoder() {}

    public static String encode(List<double[]> points) {
        if (points == null || points.isEmpty()) {
            return "";
        }

        StringBuilder result = new StringBuilder();
        long lastLat = 0;
        long lastLng = 0;

        for (double[] point : points) {
            long lat = Math.round(point[0] * 1e5);
            long lng = Math.round(point[1] * 1e5);

            long dLat = lat - lastLat;
            long dLng = lng - lastLng;

            encodeSignedNumber(dLat, result);
            encodeSignedNumber(dLng, result);

            lastLat = lat;
            lastLng = lng;
        }

        return result.toString();
    }

    private static void encodeSignedNumber(long num, StringBuilder result) {
        long sgnNum = num < 0 ? ~(num << 1) : (num << 1);
        encodeNumber(sgnNum, result);
    }

    private static void encodeNumber(long num, StringBuilder result) {
        while (num >= 0x20) {
            int nextValue = (int) ((0x20 | (num & 0x1f)) + 63);
            result.append((char) nextValue);
            num >>= 5;
        }
        num += 63;
        result.append((char) num);
    }
}
