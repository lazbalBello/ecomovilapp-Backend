package com.ServiciosTransporte.Gestion.Historico.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
public class HistoricoAsyncConfig {

    @Bean("historicoTaskExecutor")
    public Executor historicoTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(1);
        executor.setMaxPoolSize(1);
        executor.setQueueCapacity(0);
        executor.setThreadNamePrefix("historico-");
        executor.setRejectedExecutionHandler((r, e) -> {
            throw new java.util.concurrent.RejectedExecutionException(
                    "No hay capacidad para procesar más consultas históricas en este momento");
        });
        executor.initialize();
        return executor;
    }
}
