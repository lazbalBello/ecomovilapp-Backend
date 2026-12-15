package com.ServiciosTransporte.Gestion.Excepciones;

public class VehiculoSinGpsException extends RuntimeException {
    public VehiculoSinGpsException(String message) {
        super(message);
    }
}
