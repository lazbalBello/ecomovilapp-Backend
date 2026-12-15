package com.ServiciosTransporte.Seguimiento_Distribucion_Reactivo.Servicios;

import com.ServiciosTransporte.Seguimiento_Distribucion_Reactivo.Config.MqttPublisherConfig.MqttPublisher;
import com.ServiciosTransporte.Seguimiento_Distribucion_Reactivo.Dtos.VehiculoRedisDto;
import com.ServiciosTransporte.Seguimiento_Distribucion_Reactivo.Mappers.TelemetriaMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicioTransporte.flota.eventos.vehiculo.seguimiento.TelemetriaVehiculo;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.springframework.data.redis.core.ReactiveHashOperations;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ServicioDistribucionTelemetriaNullTest {

    @Test
    void mapperDebeSoportarNullYCadenaNullSinExcepcion() {
        TelemetriaMapper mapper = Mappers.getMapper(TelemetriaMapper.class);
        assertNull(mapper.parseDouble(null));
        assertNull(mapper.parseDouble("null"));
        assertNull(mapper.parseDouble(""));
        assertEquals(25.5, mapper.parseDouble("25.5"));

        VehiculoRedisDto dto = mapper.mapFromRedis("2290984", Map.of(
                "lat", "21.9343",
                "lon", "-79.4398",
                "speed", "null",
                "bat", "null",
                "ts", String.valueOf(Instant.now().toEpochMilli())
        ));
        assertNotNull(dto);
        assertNull(dto.getSpeed());
        assertNull(dto.getBatteryLevel());
    }

    @Test
    void servicioDebeOmitirCamposNullAlGuardarEnRedis() {
        ReactiveStringRedisTemplate redisTemplate = mock(ReactiveStringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ReactiveHashOperations<String, Object, Object> hashOps = mock(ReactiveHashOperations.class);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(hashOps.multiGet(anyString(), anyList())).thenReturn(Mono.just(Arrays.asList(null, null, null)));
        when(hashOps.putAll(anyString(), argThat((Map<String, String> map) ->
                !map.containsKey("speed") && !map.containsKey("bat") && map.containsKey("lat") && map.containsKey("lon")
        ))).thenReturn(Mono.just(true));
        when(hashOps.putIfAbsent(anyString(), eq("status"), anyString())).thenReturn(Mono.just(true));
        when(redisTemplate.expire(anyString(), any())).thenReturn(Mono.just(true));

        MqttPublisher mqttPublisher = mock(MqttPublisher.class);
        when(mqttPublisher.publicar(anyString(), anyString())).thenReturn(Mono.empty());

        TelemetriaMapper mapper = Mappers.getMapper(TelemetriaMapper.class);
        ServicioDistribucionTelemetria servicio = new ServicioDistribucionTelemetria(
                redisTemplate, mapper, new ObjectMapper(), mqttPublisher);

        TelemetriaVehiculo evento = TelemetriaVehiculo.newBuilder()
                .setVehicleId("2290984")
                .setLatitude(21.9343)
                .setLongitude(-79.4398)
                .setSpeed(null)
                .setBatteryLevel(null)
                .setTimestamp(Instant.now())
                .setAdditionalData(null)
                .build();

        StepVerifier.create(servicio.procesarTelemetriaKafka(evento)).verifyComplete();

        verify(hashOps, times(1)).putAll(eq("vehiculo:2290984"), argThat((Map<String, String> m) ->
                !m.containsKey("speed") && !m.containsKey("bat")));
    }
}
