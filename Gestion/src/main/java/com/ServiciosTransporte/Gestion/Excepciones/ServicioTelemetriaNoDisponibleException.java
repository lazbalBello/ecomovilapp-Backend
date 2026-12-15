package com.ServiciosTransporte.Gestion.Excepciones;

public class ServicioTelemetriaNoDisponibleException extends RuntimeException {
    public ServicioTelemetriaNoDisponibleException(String message, Throwable cause) {
        super(message, cause);
    }
}
