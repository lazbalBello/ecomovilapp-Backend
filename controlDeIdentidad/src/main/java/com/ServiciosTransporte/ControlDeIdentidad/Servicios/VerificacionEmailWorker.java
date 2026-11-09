package com.ServiciosTransporte.ControlDeIdentidad.Servicios;

import com.ServiciosTransporte.ControlDeIdentidad.Utils.KeycloakProvider;
import com.servicioTransporte.flota.eventos.usuario.verificacion.ReintentoVerificacionEmail;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.concurrent.CompletableFuture;

/**
 * Worker asíncrono para el envío desacoplado de correos de verificación de Keycloak.
 *
 * <p>El método {@code enviarCorreoVerificacion} intenta la llamada nativa directa
 * contra Keycloak en segundo plano para liberar de inmediato el hilo HTTP de la
 * petición de registro. Si Keycloak o el servidor SMTP fallan temporalmente, captura
 * la excepción y emite un evento {@link ReintentoVerificacionEmail} a Kafka para ser
 * procesado de forma resiliente por un consumidor con reintentos no bloqueantes.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VerificacionEmailWorker {

    public static final String TOPIC_REINTENTO_EMAIL = "reintento-verificacion-email";

    private final KeycloakProvider keycloakProvider;
    private final KafkaTemplate<String, Object> kafkaTemplate;

    @Async("verificacionEmailExecutor")
    public CompletableFuture<Void> enviarCorreoVerificacion(String keycloakId, String email) {
        log.info("Iniciando envío asíncrono de verificación de email para usuario {} ({})", keycloakId, email);
        try {
            keycloakProvider.getUserResource()
                    .get(keycloakId)
                    .sendVerifyEmail();
            log.info("Correo de verificación enviado exitosamente para el usuario {}", keycloakId);
        } catch (Exception e) {
            String errorMsg = e.getCause() != null ? e.getCause().getMessage() : e.getMessage();
            log.warn("Fallo en el envío directo de correo de verificación para usuario {} (causa: {}). Encolando reintento en Kafka...",
                    keycloakId, errorMsg != null ? errorMsg : e.getClass().getSimpleName());
            encolarReintento(keycloakId, email);
        }
        return CompletableFuture.completedFuture(null);
    }

    private void encolarReintento(String keycloakId, String email) {
        try {
            ReintentoVerificacionEmail evento = ReintentoVerificacionEmail.newBuilder()
                    .setKeycloakId(keycloakId)
                    .setEmail(email)
                    .setTimestamp(Instant.now().toEpochMilli())
                    .build();

            kafkaTemplate.send(TOPIC_REINTENTO_EMAIL, keycloakId, evento);
            log.info("Evento de reintento de verificación encolado en Kafka (topic: {}) para usuario {}",
                    TOPIC_REINTENTO_EMAIL, keycloakId);
        } catch (Exception e) {
            log.error("CRÍTICO: No se pudo encolar el evento de reintento de verificación en Kafka para {}: {}",
                    keycloakId, e.getMessage(), e);
        }
    }
}
