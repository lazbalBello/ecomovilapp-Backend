package com.ServiciosTransporte.ControlDeIdentidad;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest
@ActiveProfiles("test")
class ControlDeIdentidadApplicationTests {

	@MockitoBean
	private KafkaAdmin kafkaAdmin;

	@MockitoBean(name = "kafkaTemplate")
	private KafkaTemplate<?, ?> kafkaTemplate;

	@Test
	void contextLoads() {
	}

}
