package com.ServiciosTransporte.Gestion.Excepciones;

public class ConsultaRecorridoConcurrenteException extends RuntimeException {
    public ConsultaRecorridoConcurrenteException(String message) {
        super(message);
    }
}
