package com.ServiciosTransporte.Gestion.Historico.controlador;

import com.ServiciosTransporte.Gestion.Historico.dto.ConsultaRecorridoFiltro;
import com.ServiciosTransporte.Gestion.Historico.dto.RecorridosHistoricosResponse;
import com.ServiciosTransporte.Gestion.Historico.servicio.ServicioRecorridoHistorico;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

@RestController
@RequestMapping("/api/v1/admin/recorridos")
@RequiredArgsConstructor
public class ControladorRecorridosAdmin {

    private final ServicioRecorridoHistorico servicioRecorrido;

    @GetMapping
    public CompletableFuture<ResponseEntity<RecorridosHistoricosResponse>> obtenerRecorridos(
            @RequestParam("vehiculos") List<Long> vehiculos,
            @RequestParam(value = "desde", required = false) Instant desde,
            @RequestParam(value = "hasta", required = false) Instant hasta,
            @RequestParam(value = "ultimasHoras", required = false) Integer ultimasHoras,
            @RequestParam(value = "duracionMinimaDetencionSeg", required = false) Integer duracionMinimaDetencionSeg,
            @AuthenticationPrincipal Jwt jwt) {

        ConsultaRecorridoFiltro filtro = new ConsultaRecorridoFiltro(
                vehiculos, desde, hasta, ultimasHoras, duracionMinimaDetencionSeg);

        return servicioRecorrido.consultarRecorridos(filtro, jwt != null ? jwt.getSubject() : null)
                .thenApply(response -> {
                    // Si la ventana incluye el momento actual, no cachear
                    boolean ventanaAbierta = hasta == null || ultimasHoras != null;

                    CacheControl cacheControl = ventanaAbierta
                            ? CacheControl.noStore()
                            : CacheControl.maxAge(30, TimeUnit.SECONDS).cachePrivate();

                    return ResponseEntity.ok()
                            .cacheControl(cacheControl)
                            .body(response);
                });
    }
}
