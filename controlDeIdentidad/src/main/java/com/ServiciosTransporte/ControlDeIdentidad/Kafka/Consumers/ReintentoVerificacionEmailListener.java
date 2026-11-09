package com.ServiciosTransporte.ControlDeIdentidad.Kafka.Consumers;

import com.ServiciosTransporte.ControlDeIdentidad.Utils.KeycloakProvider;
import com.servicioTransporte.flota.eventos.usuario.verificacion.ReintentoVerificacionEmail;
import jakarta.ws.rs.ClientErrorException;
import jakarta.ws.rs.NotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.representations.idm.UserRepresentation;
import org.springframework.kafka.annotation.DltHandler;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.annotation.RetryableTopic;
import org.springframework.kafka.retrytopic.DltStrategy;
import org.springframework.kafka.retrytopic.TopicSuffixingStrategy;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.retry.annotation.Backoff;
import org.springframework.stereotype.Component;

/**
 * Consumidor Kafka para el reintento resiliente del envío de correos de verificación.
 *
 * <p>Implementa reintentos no bloqueantes con backoff progresivo y Dead Letter Topic
 * (DLT) usando {@link RetryableTopic}. Valida la idempotencia verificando el estado del
 * usuario en Keycloak antes de reintentar.</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReintentoVerificacionEmailListener {

    private final KeycloakProvider keycloakProvider;

    @RetryableTopic(
            attempts = "6",
            backoff = @Backoff(delay = 60000, multiplier = 4.0, maxDelay = 10800000),
            topicSuffixingStrategy = TopicSuffixingStrategy.SUFFIX_WITH_INDEX_VALUE,
            dltStrategy = DltStrategy.FAIL_ON_ERROR,
            autoCreateTopics = "true",
            exclude = { ClientErrorException.class }
    )
    @KafkaListener(topics = "reintento-verificacion-email", groupId = "servicios-flota-email-verify")
    public void procesarReintentoVerificacion(ReintentoVerificacionEmail evento) {
        String keycloakId = String.valueOf(evento.getKeycloakId());
        String email = String.valueOf(evento.getEmail());

        log.info("Procesando reintento de verificación de correo para usuario: {} ({})", keycloakId, email);

        UserResource userResource;
        UserRepresentation user;
        try {
            userResource = keycloakProvider.getUserResource().get(keycloakId);
            user = userResource.toRepresentation();
        } catch (NotFoundException e) {
            log.warn("Usuario {} no encontrado en Keycloak (posiblemente eliminado por rollback o administrador). Cancelando reintento.", keycloakId);
            return;
        }

        // Idempotencia: si el usuario ya verificó su correo, no volvemos a enviar la solicitud
        if (Boolean.TRUE.equals(user.isEmailVerified())) {
            log.info("El usuario {} ya tiene su correo verificado. Omitiendo reintento.", keycloakId);
            return;
        }

        // Ejecutar reintento de envío a través de Keycloak
        userResource.sendVerifyEmail();
        log.info("Correo de verificación reenviado exitosamente vía Kafka para usuario {}", keycloakId);
    }

    @DltHandler
    public void manejarFalloPermanente(ReintentoVerificacionEmail evento,
                                       @Header(KafkaHeaders.RECEIVED_TOPIC) String topic,
                                       @Header(name = KafkaHeaders.EXCEPTION_MESSAGE, required = false) String errorMsg) {
        log.error("CRÍTICO [DLT]: Se agotaron todos los reintentos automáticos para enviar el correo de verificación " +
                "al usuario {} (email: {}) en el topic {}. Causa: {}. Requiere intervención manual.",
                evento.getKeycloakId(), evento.getEmail(), topic, errorMsg != null ? errorMsg : "Desconocida");
    }
}
