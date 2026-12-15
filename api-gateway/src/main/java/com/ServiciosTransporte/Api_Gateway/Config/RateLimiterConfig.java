package com.ServiciosTransporte.Api_Gateway.Config;

import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.filter.ratelimit.RedisRateLimiter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import reactor.core.publisher.Mono;

import java.util.Objects;

@Configuration
public class RateLimiterConfig {

    /**
     * Resuelve la clave de rate limiting usando el subject (sub) del JWT autenticado.
     * Si no hay token JWT, cae a la IP remota del cliente.
     */
    @Bean
    public KeyResolver userKeyResolver() {
        return exchange -> exchange.getPrincipal()
                .filter(principal -> principal instanceof JwtAuthenticationToken)
                .cast(JwtAuthenticationToken.class)
                .map(jwtToken -> jwtToken.getToken().getSubject())
                .switchIfEmpty(Mono.defer(() -> {
                    if (exchange.getRequest().getRemoteAddress() != null && exchange.getRequest().getRemoteAddress().getAddress() != null) {
                        return Mono.just(exchange.getRequest().getRemoteAddress().getAddress().getHostAddress());
                    }
                    return Mono.just("anonymous");
                }));
    }

    /**
     * Resuelve la clave de rate limiting usando la IP del cliente.
     * Cada IP tiene su propio bucket de tokens independiente.
     */
    @Bean
    @Primary
    public KeyResolver ipKeyResolver() {
        return exchange -> {
            String ip = Objects.requireNonNull(exchange.getRequest().getRemoteAddress())
                    .getAddress()
                    .getHostAddress();
            return Mono.just(ip);
        };
    }

    /**
     * Rate limiter por defecto: 10 req/s, pico de 20.
     * Se aplica a rutas generales (admin, eureka, telemetría).
     */
    @Bean
    @Primary
    public RedisRateLimiter defaultRateLimiter() {
        return new RedisRateLimiter(10, 20, 1);
    }

    /**
     * Rate limiter estricto para rutas de autenticación: 5 req/s, pico de 10.
     * Protege contra ataques de fuerza bruta en login y registro.
     */
    @Bean
    public RedisRateLimiter authRateLimiter() {
        return new RedisRateLimiter(5, 10, 1);
    }

    /**
     * Rate limiter estricto para rutas públicas: 3 req/s, pico de 5.
     * Protege endpoints públicos sin autenticación contra abuso.
     */
    @Bean
    public RedisRateLimiter publicRateLimiter() {
        return new RedisRateLimiter(3, 5, 1);
    }

    /**
     * Rate limiter específico para recorridos históricos: ~6 consultas por minuto con ráfaga de 2.
     * replenishRate: 1 token/s (60 tokens/minuto)
     * requestedTokens: 10 tokens por petición -> 6 peticiones por minuto
     * burstCapacity: 20 tokens -> ráfaga de 2 peticiones
     */
    @Bean
    public RedisRateLimiter historicoRateLimiter() {
        return new RedisRateLimiter(1, 20, 10);
    }
}
