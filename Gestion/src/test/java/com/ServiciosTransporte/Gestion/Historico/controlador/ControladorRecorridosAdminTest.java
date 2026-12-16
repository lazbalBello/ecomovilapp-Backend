package com.ServiciosTransporte.Gestion.Historico.controlador;

import com.ServiciosTransporte.Gestion.Config.SecurityConfig;
import com.ServiciosTransporte.Gestion.Excepciones.ConsultaRecorridoConcurrenteException;
import com.ServiciosTransporte.Gestion.Historico.dto.ConsultaRecorridoFiltro;
import com.ServiciosTransporte.Gestion.Historico.dto.EstadoRecorrido;
import com.ServiciosTransporte.Gestion.Historico.dto.RecorridosHistoricosResponse;
import com.ServiciosTransporte.Gestion.Historico.servicio.ServicioRecorridoHistorico;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(ControladorRecorridosAdmin.class)
@Import(SecurityConfig.class)
@org.springframework.test.context.TestPropertySource(properties = {
        "spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://localhost:9999",
        "ISSUER=http://localhost:9999",
        "JWK_URL=http://localhost:9999"
})
class ControladorRecorridosAdminTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private ServicioRecorridoHistorico servicio;
    @MockitoBean private JwtDecoder jwtDecoder;

    private static final String RUTA = "/api/v1/admin/recorridos";

    private RecorridosHistoricosResponse respuesta() {
        return new RecorridosHistoricosResponse("1.0.0", 1000L, 900L, 1000L, "KAFKA", List.of());
    }

    @BeforeEach
    void setUp() {
        when(servicio.consultarRecorridos(any(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(respuesta()));
    }

    private ResultActions despachar(MockHttpServletRequestBuilder peticion) throws Exception {
        MvcResult resultado = mockMvc.perform(peticion)
                .andExpect(request().asyncStarted())
                .andReturn();
        resultado.getAsyncResult();
        return mockMvc.perform(asyncDispatch(resultado));
    }

    private org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor admin() {
        return jwt().jwt(builder -> builder.subject("admin-1")
                        .claim("realm_access", Map.of("roles", List.of("admin"))))
                .authorities(new SimpleGrantedAuthority("ROLE_admin"));
    }

    @Test
    @DisplayName("Admin con rol del realm obtiene 200 y el subject JWT llega al servicio")
    void testAdminAutorizado() throws Exception {
        despachar(get(RUTA).param("vehiculos", "1").param("ultimasHoras", "6").with(admin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.fuente").value("KAFKA"))
                .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")));

        org.mockito.ArgumentCaptor<ConsultaRecorridoFiltro> captor =
                org.mockito.ArgumentCaptor.forClass(ConsultaRecorridoFiltro.class);
        org.mockito.Mockito.verify(servicio).consultarRecorridos(captor.capture(), org.mockito.ArgumentMatchers.eq("admin-1"));
        assertEquals(6, captor.getValue().ultimasHoras());
    }

    @Test
    @DisplayName("duracionMinimaDetencionSeg opcional se propaga al filtro")
    void testDuracionMinimaSePropagaAlFiltro() throws Exception {
        despachar(get(RUTA)
                        .param("vehiculos", "1")
                        .param("ultimasHoras", "6")
                        .param("duracionMinimaDetencionSeg", "15")
                        .with(admin()))
                .andExpect(status().isOk());

        org.mockito.ArgumentCaptor<ConsultaRecorridoFiltro> captor =
                org.mockito.ArgumentCaptor.forClass(ConsultaRecorridoFiltro.class);
        org.mockito.Mockito.verify(servicio).consultarRecorridos(captor.capture(), org.mockito.ArgumentMatchers.eq("admin-1"));
        assertEquals(15, captor.getValue().duracionMinimaDetencionSeg());
    }

    @Test
    @DisplayName("Ventana cerrada permite caché privada de 30 s")
    void testCacheVentanaCerrada() throws Exception {
        despachar(get(RUTA)
                        .param("vehiculos", "1")
                        .param("desde", "2026-01-01T00:00:00Z")
                        .param("hasta", "2026-01-01T01:00:00Z")
                        .with(admin()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control",
                        org.hamcrest.Matchers.allOf(
                                org.hamcrest.Matchers.containsString("max-age=30"),
                                org.hamcrest.Matchers.containsString("private"))));
    }

    @Test
    @DisplayName("Sin rol admin -> 403")
    void testSinRolAdmin() throws Exception {
        mockMvc.perform(get(RUTA).param("vehiculos", "1").param("ultimasHoras", "6")
                        .with(jwt().jwt(b -> b.subject("user-1")
                                        .claim("realm_access", Map.of("roles", List.of("user"))))
                                .authorities(new SimpleGrantedAuthority("ROLE_user"))))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Sin autenticacion -> 401")
    void testSinAutenticacion() throws Exception {
        mockMvc.perform(get(RUTA).param("vehiculos", "1").param("ultimasHoras", "6"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("Sin vehiculos -> 400 antes de invocar al servicio")
    void testSinVehiculos() throws Exception {
        mockMvc.perform(get(RUTA).param("ultimasHoras", "6").with(admin()))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("Instant ISO inválido -> 400")
    void testInstantInvalido() throws Exception {
        mockMvc.perform(get(RUTA).param("vehiculos", "1").param("desde", "ayer").with(admin()))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("429 del future asíncrono conserva Retry-After: 5")
    void testErrorAsincrono429() throws Exception {
        when(servicio.consultarRecorridos(any(), anyString())).thenReturn(
                CompletableFuture.failedFuture(
                        new ConsultaRecorridoConcurrenteException("ocupado")));

        despachar(get(RUTA).param("vehiculos", "1")
                        .param("ultimasHoras", "6").with(admin()))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "5"));
    }
}
