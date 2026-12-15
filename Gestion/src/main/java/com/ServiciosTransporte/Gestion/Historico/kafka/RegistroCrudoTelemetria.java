package com.ServiciosTransporte.Gestion.Historico.kafka;

import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;

public record RegistroCrudoTelemetria(
        long recordTimestamp, // Timestamp de Kafka (LogAppendTime) en milisegundos
        long offset,          // Offset del registro en su partición (desempate de orden estable)
        TelemetriaVehiculo evento
) {}
