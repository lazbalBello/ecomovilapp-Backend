package com.ServiciosTransporte.ControlDeIdentidad.Kafka.Consumers;

import com.ServiciosTransporte.ControlDeIdentidad.Utils.KeycloakProvider;
import com.servicioTransporte.flota.eventos.usuario.verificacion.ReintentoVerificacionEmail;
import jakarta.ws.rs.NotFoundException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.keycloak.admin.client.resource.UserResource;
import org.keycloak.admin.client.resource.UsersResource;
import org.keycloak.representations.idm.UserRepresentation;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;

import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ReintentoVerificacionEmailListenerTest {

    @Mock
    private KeycloakProvider keycloakProvider;

    @Mock
    private UsersResource usersResource;

    @Mock
    private UserResource userResource;

    @InjectMocks
    private ReintentoVerificacionEmailListener listener;

    @Test
    @DisplayName("procesarReintentoVerificacion reenvía correo si emailVerified es false")
    void procesarReintentoReenviaCorreoSiNoVerificado() {
        UserRepresentation user = new UserRepresentation();
        user.setId("u-1");
        user.setEmailVerified(false);

        when(keycloakProvider.getUserResource()).thenReturn(usersResource);
        when(usersResource.get("u-1")).thenReturn(userResource);
        when(userResource.toRepresentation()).thenReturn(user);

        ReintentoVerificacionEmail evento = ReintentoVerificacionEmail.newBuilder()
                .setKeycloakId("u-1")
                .setEmail("u1@x.com")
                .setTimestamp(Instant.now().toEpochMilli())
                .build();

        listener.procesarReintentoVerificacion(evento);

        verify(userResource).sendVerifyEmail();
    }

    @Test
    @DisplayName("procesarReintentoVerificacion omite reenvío si emailVerified es true")
    void procesarReintentoOmiteSiYaVerificado() {
        UserRepresentation user = new UserRepresentation();
        user.setId("u-1");
        user.setEmailVerified(true);

        when(keycloakProvider.getUserResource()).thenReturn(usersResource);
        when(usersResource.get("u-1")).thenReturn(userResource);
        when(userResource.toRepresentation()).thenReturn(user);

        ReintentoVerificacionEmail evento = ReintentoVerificacionEmail.newBuilder()
                .setKeycloakId("u-1")
                .setEmail("u1@x.com")
                .setTimestamp(Instant.now().toEpochMilli())
                .build();

        listener.procesarReintentoVerificacion(evento);

        verify(userResource, never()).sendVerifyEmail();
    }

    @Test
    @DisplayName("procesarReintentoVerificacion maneja usuario no encontrado sin fallar")
    void procesarReintentoManejaUsuarioNoEncontrado() {
        when(keycloakProvider.getUserResource()).thenReturn(usersResource);
        when(usersResource.get("u-inexistente")).thenReturn(userResource);
        when(userResource.toRepresentation()).thenThrow(new NotFoundException("No existe"));

        ReintentoVerificacionEmail evento = ReintentoVerificacionEmail.newBuilder()
                .setKeycloakId("u-inexistente")
                .setEmail("u@x.com")
                .setTimestamp(Instant.now().toEpochMilli())
                .build();

        listener.procesarReintentoVerificacion(evento);

        verify(userResource, never()).sendVerifyEmail();
    }

    @Test
    @DisplayName("manejarFalloPermanente registra log de fallo permanente sin lanzar excepciones")
    void manejarFalloPermanenteRegistraLog() {
        ReintentoVerificacionEmail evento = ReintentoVerificacionEmail.newBuilder()
                .setKeycloakId("u-dlt")
                .setEmail("dlt@x.com")
                .setTimestamp(Instant.now().toEpochMilli())
                .build();

        listener.manejarFalloPermanente(evento, "reintento-verificacion-email-dlt", "Connection refused");
    }
}
