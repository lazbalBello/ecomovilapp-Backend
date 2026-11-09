package com.ServiciosTransporte.ControlDeIdentidad.Servicios;

import com.ServiciosTransporte.ControlDeIdentidad.Utils.KeycloakProvider;
import com.servicioTransporte.flota.eventos.usuario.verificacion.ReintentoVerificacionEmail;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.admin.client.resource.UsersResource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class VerificacionEmailWorkerTest {

    @Mock
    private KeycloakProvider keycloakProvider;

    @Mock
    private KafkaTemplate<String, Object> kafkaTemplate;

    @Mock
    private UsersResource usersResource;

    @Mock
    private UserResource userResource;

    @InjectMocks
    private VerificacionEmailWorker verificacionEmailWorker;

    @Test
    @DisplayName("enviarCorreoVerificacion exitoso invoca sendVerifyEmail y no publica en Kafka")
    void enviarCorreoVerificacionExitoso() {
        when(keycloakProvider.getUserResource()).thenReturn(usersResource);
        when(usersResource.get("user-123")).thenReturn(userResource);

        verificacionEmailWorker.enviarCorreoVerificacion("user-123", "test@x.com");

        verify(userResource).sendVerifyEmail();
        verify(kafkaTemplate, never()).send(anyString(), any(), any());
    }

    @Test
    @DisplayName("enviarCorreoVerificacion falla en Keycloak y encola evento en Kafka")
    void enviarCorreoVerificacionFallaKeycloakYEncolaKafka() {
        when(keycloakProvider.getUserResource()).thenReturn(usersResource);
        when(usersResource.get("user-123")).thenReturn(userResource);
        doThrow(new RuntimeException("Error SMTP")).when(userResource).sendVerifyEmail();

        verificacionEmailWorker.enviarCorreoVerificacion("user-123", "test@x.com");

        verify(userResource).sendVerifyEmail();
        ArgumentCaptor<ReintentoVerificacionEmail> captor = ArgumentCaptor.forClass(ReintentoVerificacionEmail.class);
        verify(kafkaTemplate).send(eq("reintento-verificacion-email"), eq("user-123"), captor.capture());

        assertEquals("user-123", captor.getValue().getKeycloakId().toString());
        assertEquals("test@x.com", captor.getValue().getEmail().toString());
    }
}
