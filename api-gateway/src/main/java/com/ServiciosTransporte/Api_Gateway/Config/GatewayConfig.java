package com.ServiciosTransporte.Api_Gateway.Config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsWebFilter;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;
import org.springframework.web.cors.reactive.CorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

@Configuration
public class GatewayConfig {

        @Value("${microservicios.gestionUri}")
        private String gestionUri;

        @Value("${microservicios.discoveriUri}")
        private String dicoveriUri;

        @Value("${microservicios.controlDeIdentidad}")
        private String controlDeIdentidadUri;

        @Value("${microservicios.distribucionTelemetriaUri}")
        private String distribucionTelemetriaUri;

        @Value("${microservicios.admin-secret}")
        private String adminSecret;

        @Value("${microservicios.user-secret}")
        private String userSecret;

        private final KeyResolver ipKeyResolver;
        private final KeyResolver userKeyResolver;
        private final RedisRateLimiter defaultRateLimiter;
        private final RedisRateLimiter authRateLimiter;
        private final RedisRateLimiter publicRateLimiter;
        private final RedisRateLimiter historicoRateLimiter;

        public GatewayConfig(
                        @Qualifier("ipKeyResolver") KeyResolver ipKeyResolver,
                        @Qualifier("userKeyResolver") KeyResolver userKeyResolver,
                        @Qualifier("defaultRateLimiter") RedisRateLimiter defaultRateLimiter,
                        @Qualifier("authRateLimiter") RedisRateLimiter authRateLimiter,
                        @Qualifier("publicRateLimiter") RedisRateLimiter publicRateLimiter,
                        @Qualifier("historicoRateLimiter") RedisRateLimiter historicoRateLimiter) {
                this.ipKeyResolver = ipKeyResolver;
                this.userKeyResolver = userKeyResolver;
                this.defaultRateLimiter = defaultRateLimiter;
                this.authRateLimiter = authRateLimiter;
                this.publicRateLimiter = publicRateLimiter;
                this.historicoRateLimiter = historicoRateLimiter;
        }

        @Bean
        public CorsConfigurationSource corsConfigurationSource() {
                CorsConfiguration corsConfig = new CorsConfiguration();
                corsConfig.setAllowedOriginPatterns(List.of("*"));
                corsConfig.setMaxAge(3600L);
                corsConfig.setAllowedMethods(Arrays.asList("GET", "POST", "PUT","PATCH", "DELETE", "OPTIONS", "HEAD"));
                corsConfig.setAllowedHeaders(List.of("*"));

                UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
                source.registerCorsConfiguration("/**", corsConfig);

                return source;
        }

        @Bean
        public CorsWebFilter corsWebFilter(CorsConfigurationSource corsConfigurationSource) {
                return new CorsWebFilter(corsConfigurationSource);
        }

        @Bean
        public RouteLocator routesLocator(RouteLocatorBuilder builder) {
                return builder.routes()
                                // Identidad — rutas específicas ANTES que la genérica de Gestion,
                                // para que /api/v1/admin/usuarios/** no sea capturada por /api/v1/admin/**
                                .route("registrarAdmin", r -> r.path("/api/v1/usuarios/admin")
                                                .and()
                                                .header("X-API-KEY", adminSecret)
                                                .filters(f -> f
                                                                .tokenRelay()
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(authRateLimiter)
                                                                                .setKeyResolver(ipKeyResolver)))
                                                .uri(controlDeIdentidadUri))

                                .route("registrarDriver", r -> r.path("/api/v1/usuarios/conductores")
                                                .and()
                                                .header("X-API-KEY", adminSecret)
                                                .filters(f -> f
                                                                .tokenRelay()
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(authRateLimiter)
                                                                                .setKeyResolver(ipKeyResolver)))
                                                .uri(controlDeIdentidadUri))

                                .route("registrarUser", r -> r.path("/api/v1/usuarios")
                                                .and()
                                                .header("X-API-KEY", userSecret)
                                                .filters(f -> f
                                                                .tokenRelay()
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(authRateLimiter)
                                                                                .setKeyResolver(ipKeyResolver)))
                                                .uri(controlDeIdentidadUri))

                                .route("controlDeIdentidad", r -> r
                                                .path("/api/v1/auth/**", "/api/v1/admin/usuarios/**",
                                                        "/api/v1/usuarios/me", "/api/v1/usuarios/me/**")
                                                .filters(f -> f
                                                                .tokenRelay()
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(authRateLimiter)
                                                                                .setKeyResolver(ipKeyResolver)))
                                                .uri(controlDeIdentidadUri))

                                .route("gestionRecorridosHistoricos", r -> r
                                                .path("/api/v1/admin/recorridos/**")
                                                .and()
                                                .method("GET")
                                                .filters(f -> f
                                                                .tokenRelay()
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(historicoRateLimiter)
                                                                                .setKeyResolver(userKeyResolver)))
                                                .metadata("response-timeout", 12000)
                                                .metadata("connect-timeout", 3000)
                                                .uri(gestionUri))

                                .route("Gestion", r -> r.path("/api/v1/admin/**", "/api/v1/conductores/**")
                                                .filters(f -> f
                                                                .tokenRelay()
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(defaultRateLimiter)
                                                                                .setKeyResolver(ipKeyResolver)))
                                                .uri(gestionUri))

                                .route("servidorDeRegistroDeServicios", r -> r.path("/eureka/web")
                                                .filters(f -> f
                                                                .setPath("/")
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(defaultRateLimiter)
                                                                                .setKeyResolver(ipKeyResolver)))
                                                .uri(dicoveriUri))

                                .route("servidorDeRegistroDeServicios-static", r -> r.path("/eureka/**")
                                                .filters(f -> f
                                                                .saveSession()
                                                                .tokenRelay()
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(defaultRateLimiter)
                                                                                .setKeyResolver(ipKeyResolver)))
                                                .uri(dicoveriUri))

                                .route("distribucionTelemetriaUri", r -> r
                                                .path("/api/v1/telemetria/**")
                                                .filters(f -> f
                                                                .tokenRelay()
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(defaultRateLimiter)
                                                                                .setKeyResolver(ipKeyResolver)))
                                                .uri(distribucionTelemetriaUri))

                                .route("GestionPublic", r -> r.path("/api/v1/publico/**")
                                                .filters(f -> f
                                                                .requestRateLimiter(config -> config
                                                                                .setRateLimiter(publicRateLimiter)
                                                                                .setKeyResolver(ipKeyResolver)))
                                                .uri(gestionUri))
                                .build();
        }
}
