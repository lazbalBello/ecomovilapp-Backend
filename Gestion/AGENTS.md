# Gestion

## Responsabilidad Principal

API REST que actúa como servidor de recursos para operaciones CRUD sobre vehículos, conductores, paradas y rutas, y para gestionar asignaciones.

## Reglas Técnicas y Arquitectura

- Seguridad: funciona como Resource Server, validando tokens emitidos por Keycloak.
- Integración Kafka (orquestación tipo Saga): escucha eventos de creación de usuarios desde `identidad`, registra el conductor en PostgreSQL y publica eventos de éxito/fallo para coordinar rollback si corresponde.
- Contratos: usar las clases generadas por `eventos-flota` para publicar/consumir mensajes en Kafka.
- Runtime Kafka/Snappy (IMPORTANTE): la imagen Alpine runtime debe incluir `libc6-compat gcompat libstdc++` (ver `Gestion/Dockerfile`) porque el Ingestor publica `vehiculos-entrada-telemetria` con `compression.type=snappy`; sin esas librerías snappy-java lanza `UnsatisfiedLinkError` (falta `ld-linux-x86-64.so.2`) y el histórico responde 503.
- Manejo de errores: centralizado mediante `GlobalExceptionHandler` con formato `{ timestamp, estado, error, path }`, incluyendo captura explícita de `NoResourceFoundException` (404) y `HttpRequestMethodNotSupportedException` (405).
- Módulo de Recorridos Históricos (`Historico/`): expone `GET /api/v1/admin/recorridos` (rol admin). Arquitectura del subpaquete:
  - `dto/`: records inmutables (`RecorridosHistoricosResponse`, `RecorridoVehiculoResponse`, `TramoRecorridoDto`, `DetencionDto`, `PuntoProcesado`...) con **timestamps en epoch segundos UTC** (no Instant serializado).
  - `kafka/`: `LectorTelemetriaKafka` (consumidor efímero **sin group-id**, `assign()` de solo las particiones necesarias calculadas con `Utils.murmur2` del gpsId sobre las 6 particiones, `offsetsForTimes` con fallback a `endOffsets`, límite de escaneo 1 000 000 registros, deadline de poll configurable `historico.kafka.deadline-ms` — 8 s por defecto, `client.id="gestion-historico-reader"`, filtrado por clave antes de deserializar Avro) y `HistoricoKafkaConfig` (bean reutilizable de `KafkaAvroDeserializer` con `specific.avro.reader=true`).
  - `pipeline/`: `DepuradorPuntos` (normalización horaria payload vs LogAppendTime: dentro de ±5 min usa payload; buffer offline legítimo conserva payload; reloj desfasado → horaCorregida; caja de Cuba configurable; deduplicación Δt<1s; T = mediana de intervalos; **filtro de saltos por velocidad entre muestras consecutivas** con umbral configurable `historico.depuracion.max-velocidad-kmh` (150 km/h por defecto) y desambiguación por `speed` del payload (banda 0.6–1.4× de la velocidad implícita); máquina de estados con racha `pendientes`: si los puntos vuelven al ancla es ruido, si forman una trayectoria coherente se confirma marcando `corteAntes` para abrir un nuevo tramo y se poda un posible origen espurio), `DetectorDetenciones` (radio 10 m, duración mínima configurable `historico.detenciones.duracion-minima-default-seg` (60 s por defecto) o por petición `duracionMinimaDetencionSeg` 5..3600, umbral evaluado sobre la **duración cruda**, bordes estimados como punto medio con los vecinos (D6), tolerancia de 1 outlier ≤30 m, fusión de contiguas si `gap ≤ 2T && dist ≤ 15 m`, cierre de grupo por salto temporal > max(3T,120s) o por `corteAntes`, colapso de la nube a la mediana usando los límites crudos), `GeneradorTramos` (partición por huecos > max(3T,120s) o por `corteAntes`, Polyline 5 decimales, resumen sin contar huecos) y `GeoUtils`/`PolylineEncoder`.
  - `servicio/`: `ServicioRecorridoHistorico` — validaciones (exclusión mutua ultimasHoras vs desde/hasta → 400; ventana ≤12 h → 400; `desde` fuera de 13 días y límite de escaneo → 422 vía `LimiteEscaneoExcedidoException`; vehículo inexistente → 404 vía `EntityNotFoundException`; sin gpsId → 422), `Semaphore(1)` no bloqueante (ocupado → 429 con `Retry-After: 5`), ejecución asíncrona en `historicoTaskExecutor` (pool 1/1, cola 0) con liberación garantizada en `finally`, y auditoría `AUDIT_HISTORICO` con el subject JWT del admin.
  - `config/`: `HistoricoAsyncConfig` define `historicoTaskExecutor`.
  - Excepciones dedicadas en `Excepciones/` (`ConsultaRecorridoConcurrenteException`, `ParametrosRecorridoInvalidosException`, `VehiculoSinGpsException`, `LimiteEscaneoExcedidoException`, `TimeoutRecorridoException`, `ServicioTelemetriaNoDisponibleException`) mapeadas en `GlobalExceptionHandler` a 429/400/422/422/504/503; además parámetros malformados/faltantes de la petición (`MissingServletRequestParameterException`, `MethodArgumentTypeMismatchException`) → 400.
  - NOTA de tipos: el esquema Avro de `TelemetriaVehiculo` usa el tipo lógico `timestamp-millis`, por lo que la clase generada expone `java.time.Instant` (no `long`); convertir con `toEpochMilli()`.
  - Pruebas: `PipelineRecorridoTest` (10), `PipelineRecorridoAdversarialTest` (18), `DetectorDetencionesTest` (4), `LectorTelemetriaKafkaUnitTest` (15, Mockito), `LectorTelemetriaKafkaEmbeddedTest` (2, `@EmbeddedKafka` + `MockSchemaRegistryClient`/Avro real), `HistoricoIntegrationTest` (15), `HistoricoServicioAdversarialTest` (13), `ControladorRecorridosAdminTest` (7, `@WebMvcTest` + JWT mock) e `HistoricoEndToEndTest` (1) más `support/TrazasDePrueba`.
- Módulo de Auditoría Centralizada: implementado con Spring AOP (`@Auditable`), capturando snapshots (`datosAnteriores`, `datosNuevos`) en columnas `JSONB` de PostgreSQL en la tabla `auditoria_log`, ejecutado de manera aislada con `@Transactional(propagation = Propagation.REQUIRES_NEW)`. Se consulta mediante `ControladorAuditoria` en `/admin/Auditoria/v1`. El bean `auditoriaObjectMapper` utiliza MixIns para excluir colecciones de relaciones secundarias (`asignaciones`, `historialAsignaciones`) garantizando diffs limpios y evitando consultas lazy innecesarias.
- Estrategia de Caché Distribuida con Redis: configurada en base de datos lógica dedicada (`database: 2`), con serializador JSON polimórfico (`GenericJackson2JsonRedisSerializer`) usando `activateDefaultTyping(..., DefaultTyping.EVERYTHING)` — **obligatorio** porque los records son clases finales y con `NON_FINAL` el JSON en Redis no llevaría `@class` (los cache-hits de DTOs records devolverían `LinkedHashMap` → `ClassCastException`). Al desplegar esta versión conviene vaciar las claves `gestion:*` previas (escritas sin `@class` en sus records). Con resiliencia ante caídas (`CacheErrorHandler`) y desalojo granular (`@CacheEvict` / `@Caching`) en eventos CUD de rutas, paradas y vehículos para los endpoints públicos (`gestion:rutas`, `gestion:paradas`, `gestion:resumen-activos`). TTL global de **6 horas** (`CacheConfig`, `entryTtl(Duration.ofHours(6))`): maximiza el hit-rate de las claves públicas (4 claves, < 500 KB) sin riesgo para Redis (`maxmemory 100mb`, `allkeys-lru` en docker-compose).
- Contrato público de vehículos: `GET /api/v1/publico/vehiculos` devuelve `id`, `matricula` y `gpsId`; el `gpsId` enlaza la chapa pública con la telemetría del admin para que el mapa público replique su ubicación. Como la respuesta usa la clave `gestion:vehiculos`, tras cambiar la forma del DTO o el `gpsId` hay que vaciar esa clave (o `FLUSHALL`), no basta con reiniciar `Gestion`.
- Mapeo DTO/Entidad: una única interfaz MapStruct por entidad, centralizada en `Mappers/`, que agrupa los mapeos de creación, de respuesta y de actualización. Configuración común vía `CentralMapperConfig` (`componentModel = "spring"`, `unmappedTargetPolicy = IGNORE`); las actualizaciones (`@MappingTarget`) usan `@BeanMapping(nullValuePropertyMappingStrategy = NullValuePropertyMappingStrategy.IGNORE)`. Los paquetes `MappersResponse` y `MappersUpdate` quedan obsoletos y pendientes de eliminación.
- DTOs como Records (IMPLEMENTADO): TODOS los DTOs (paquetes `Dto`, `DtoRespuesta`, `DtoActualizacion`) son records de Java. Mantener esta convención al crear DTOs nuevos.
  - Valores por defecto: se replican con constructores compactos sobre componentes envueltos — `ConductorDto`/`ConductorUsuarioDto`/`ConductorUpdateDto` (`Boolean disponibilidad`, defaults `true`/`false`/`true`) y `VehiculoDto` (`String estado`, default `"ACTIVO"`). En records no pueden usarse inicializadores de campo ni `boolean` primitivo para distinguir "campo ausente".
  - Validación: las anotaciones (`@NotBlank`, `@Pattern`, etc., incluidas las container-element `List<@NotBlank String>` y la custom `NotEmptyIfNotNull` con `@Target(FIELD)`) se colocan sobre los componentes del record; Bean Validation las valida igual que en clases con campos.
  - Accesores: los records usa accesores `campo()` (sin `get/is`); MapStruct lee/escribe records vía accessors y constructor canónico, sin cambios en las interfaces.
  - Kafka: `RegistroConductorConsumer` construye `ConductorDto` con el constructor canónico (disponibilidad explícita en `true`; equivalente al default anterior).

## Dependencias Principales

| Dependencia | Versión | Propósito |
|---|---|---|
| `spring-boot-starter-web` | (BOM padre) | Exposición de API REST CRUD para vehículos, conductores, paradas y rutas |
| `spring-boot-starter-data-jpa` | (BOM padre) | ORM con Hibernate para persistencia de entidades en PostgreSQL |
| `postgresql` | (BOM padre) | Driver JDBC del motor de base de datos PostgreSQL (scope runtime) |
| `spring-boot-starter-security` | 3.4.2 | Framework de seguridad base; habilita protección de endpoints |
| `spring-boot-starter-oauth2-resource-server` | 3.5.0 | Valida tokens JWT de Keycloak; este servicio actúa como Resource Server protegido |
| `spring-security-oauth2-jose` | 6.5.0 | Procesamiento de JWT (validación de firma y claims mediante JWKS) |
| `spring-kafka` | (BOM padre) | Consumo de eventos de creación de conductor desde `identidad` y publicación de respuesta Saga |
| `kafka-avro-serializer` | 7.7.0 | Serialización/deserialización Avro con Schema Registry de Confluent |
| `eventos-flota` | 1.0.0-SNAPSHOT | Librería interna con esquemas Avro compartidos (contratos de mensajes Kafka) |
| `spring-cloud-starter-netflix-eureka-client` | 2025.0.0 (BOM) | Registro del servicio en Eureka para descubrimiento |
| `spring-boot-starter-validation` | (BOM padre) | Validación de DTOs de entrada (Bean Validation / JSR-380) |
| `spring-boot-starter-actuator` | (BOM padre) | Endpoints de salud y métricas |
| `mapstruct` | 1.6.3 | Mapeo entre entidades JPA y DTOs (generado en compilación) |
| `jackson-datatype-jsr310` | 2.18.3 | Soporte de tipos de fecha/hora Java 8+ en serialización JSON |
| `lombok` | (BOM padre) | Reducción de boilerplate (solo compilación) |

> **Nota build:** Usa `--enable-preview` en el compilador (Java 21 preview features activas).

## Consideraciones de Seguridad

- **Resource Server (IMPLEMENTADO):** Toda petición debe portar un JWT válido emitido por Keycloak. Configurar `spring.security.oauth2.resourceserver.jwt.jwk-set-uri` apuntando a Keycloak. Nunca deshabilitar la verificación de tokens.
- **Autorización por roles (IMPLEMENTADO):** Implementar control de acceso basado en roles (RBAC) con los claims del JWT (ej. `ROLE_ADMIN`, `ROLE_CONDUCTOR`); no confiar en cabeceras de identidad que no vengan del token.
- **Inyección SQL (IMPLEMENTADO):** Usar siempre consultas parametrizadas o JPQL de Spring Data JPA; nunca construir queries con concatenación de strings.
- **Credenciales de PostgreSQL (IMPLEMENTADO):** Las credenciales de la base de datos (`spring.datasource.username`, `spring.datasource.password`) deben inyectarse como variables de entorno o secretos; no deben estar en `application.yml` en texto plano.
- **Kafka consumidor (IMPLEMENTADO):** Validar los mensajes entrantes de Kafka antes de persistirlos en BD; un mensaje malformado no debe romper el flujo de la Saga ni dejar datos inconsistentes.
- **Actuator:** Restringir endpoints de `actuator` a la red interna (no exponerlos públicamente) y protegerlos con autenticación si es necesario.
- **Preview features:** El uso de `--enable-preview` implica dependencia de features no estables de Java que pueden cambiar; evaluar su necesidad antes de pasar a producción.
