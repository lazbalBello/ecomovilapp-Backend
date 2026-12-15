package com.ServiciosTransporte.Gestion.Excepciones;

import jakarta.persistence.EntityNotFoundException;
import jakarta.validation.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.UnexpectedRollbackException;
import org.springframework.web.server.ResponseStatusException;

@ControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(ConsultaRecorridoConcurrenteException.class)
    public ResponseEntity<?> handleConsultaConcurrente(ConsultaRecorridoConcurrenteException ex, WebRequest request) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", "5")
                .body(cuerpoBase(HttpStatus.TOO_MANY_REQUESTS.value(), ex.getMessage(), request));
    }

    @ExceptionHandler(ParametrosRecorridoInvalidosException.class)
    public ResponseEntity<?> handleParametrosInvalidos(ParametrosRecorridoInvalidosException ex, WebRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(cuerpoBase(HttpStatus.BAD_REQUEST.value(), ex.getMessage(), request));
    }

    @ExceptionHandler(VehiculoSinGpsException.class)
    public ResponseEntity<?> handleVehiculoSinGps(VehiculoSinGpsException ex, WebRequest request) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(cuerpoBase(HttpStatus.UNPROCESSABLE_ENTITY.value(), ex.getMessage(), request));
    }

    @ExceptionHandler(LimiteEscaneoExcedidoException.class)
    public ResponseEntity<?> handleLimiteEscaneo(LimiteEscaneoExcedidoException ex, WebRequest request) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_ENTITY)
                .body(cuerpoBase(HttpStatus.UNPROCESSABLE_ENTITY.value(), ex.getMessage(), request));
    }

    @ExceptionHandler(TimeoutRecorridoException.class)
    public ResponseEntity<?> handleTimeoutRecorrido(TimeoutRecorridoException ex, WebRequest request) {
        return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                .body(cuerpoBase(HttpStatus.GATEWAY_TIMEOUT.value(), ex.getMessage(), request));
    }

    @ExceptionHandler(ServicioTelemetriaNoDisponibleException.class)
    public ResponseEntity<?> handleTelemetriaNoDisponible(ServicioTelemetriaNoDisponibleException ex, WebRequest request) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(cuerpoBase(HttpStatus.SERVICE_UNAVAILABLE.value(), ex.getMessage(), request));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<?> handleResponseStatusException(ResponseStatusException ex, WebRequest request) {
        String msg = ex.getReason() != null ? ex.getReason() : ex.getMessage();
        return new ResponseEntity<>(cuerpoBase(ex.getStatusCode().value(), msg, request), ex.getStatusCode());
    }

    @ExceptionHandler(UnexpectedRollbackException.class)
    public ResponseEntity<?> handleUnexpectedRollback(UnexpectedRollbackException ex, WebRequest request) {
        return new ResponseEntity<>(cuerpoBase(HttpStatus.CONFLICT.value(),
                "Error de integridad: la transacción fue revertida debido a una inconsistencia de datos.", request),
                HttpStatus.CONFLICT);
    }

    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<?> handleNoResourceFoundException(org.springframework.web.servlet.resource.NoResourceFoundException ex, WebRequest request) {
        return new ResponseEntity<>(cuerpoBase(HttpStatus.NOT_FOUND.value(),
                "Ruta no encontrada: el endpoint solicitado no existe", request), HttpStatus.NOT_FOUND);
    }

    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<?> handleMethodNotSupported(org.springframework.web.HttpRequestMethodNotSupportedException ex, WebRequest request) {
        return new ResponseEntity<>(cuerpoBase(HttpStatus.METHOD_NOT_ALLOWED.value(),
                "Método HTTP " + ex.getMethod() + " no soportado para este endpoint", request), HttpStatus.METHOD_NOT_ALLOWED);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<?> handlerGeneralException(Exception ex, WebRequest request) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(cuerpoBase(HttpStatus.INTERNAL_SERVER_ERROR.value(), "Error interno del servidor", request));
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<?> handleDuplicatedKey(DataIntegrityViolationException ex, WebRequest request) {
        return new ResponseEntity<>(cuerpoBase(HttpStatus.CONFLICT.value(),
                obtenerValorDuplicado(ex), request), HttpStatus.CONFLICT);
    }

    @ExceptionHandler(EntityNotFoundException.class)
    public ResponseEntity<?> handlerEntityNotfoundException(EntityNotFoundException ex, WebRequest request) {
        return new ResponseEntity<>(cuerpoBase(HttpStatus.NOT_FOUND.value(),
                ex.getMessage(), request), HttpStatus.NOT_FOUND);
    }

    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<?> handlerAuthenticationException(AuthenticationException ex, WebRequest request) {
        return new ResponseEntity<>(cuerpoBase(HttpStatus.UNAUTHORIZED.value(),
                "Autenticación fallida", request), HttpStatus.UNAUTHORIZED);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<?> handlerIllegalArgumentException(IllegalArgumentException ex, WebRequest request) {
        return new ResponseEntity<>(cuerpoBase(HttpStatus.BAD_REQUEST.value(),
                ex.getMessage(), request), HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler({MissingServletRequestParameterException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<?> handleParametrosMalFormados(Exception ex, WebRequest request) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(cuerpoBase(HttpStatus.BAD_REQUEST.value(),
                        "Parámetro de petición inválido: " + ex.getMessage(), request));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<?> handlerMethodArgumentNotValidException(MethodArgumentNotValidException ex, WebRequest request) {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        ex.getBindingResult().getFieldErrors().forEach(error ->
            fieldErrors.put(error.getField(), error.getDefaultMessage() != null ? error.getDefaultMessage() : "Campo inválido")
        );

        String generalMessage = fieldErrors.values().stream().findFirst().orElse("Error de validación en la petición");

        Map<String, Object> body = cuerpoBase(HttpStatus.BAD_REQUEST.value(), generalMessage, request);
        body.put("fieldErrors", fieldErrors);
        return new ResponseEntity<>(body, HttpStatus.BAD_REQUEST);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<?> handelConstraintViolationException(ConstraintViolationException ex, WebRequest request) {
        Map<String, String> fieldErrors = new LinkedHashMap<>();
        ex.getConstraintViolations().forEach(violation ->
            fieldErrors.put(violation.getPropertyPath().toString(), violation.getMessage())
        );

        String generalMessage = ex.getMessage();

        Map<String, Object> body = cuerpoBase(HttpStatus.BAD_REQUEST.value(), generalMessage, request);
        body.put("fieldErrors", fieldErrors);
        return new ResponseEntity<>(body, HttpStatus.BAD_REQUEST);
    }

    private Map<String, Object> cuerpoBase(int estado, String error, WebRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", LocalDateTime.now());
        body.put("estado", estado);
        body.put("error", error);
        body.put("path", request.getDescription(false));
        return body;
    }

    private String obtenerValorDuplicado(DataIntegrityViolationException ex) {
        Throwable causa = ex.getRootCause();
        if (causa != null && causa.getMessage() != null) {
            String msg = causa.getMessage();
            Pattern patron = Pattern.compile("\\((.*?)\\)=\\((.*?)\\)");
            Matcher matcher = patron.matcher(msg);
            if (matcher.find()) {
                String campo = matcher.group(1);
                String valor = matcher.group(2);
                return "Ya existe -> " + campo + ": " + valor;
            }
            if (msg.toLowerCase().contains("duplicate entry")) {
                Pattern patronMySQL = Pattern.compile("Duplicate entry '(.+?)' for key");
                Matcher matcherMySQL = patronMySQL.matcher(msg);
                if (matcherMySQL.find()) {
                    return "Ya existe este valor: " + matcherMySQL.group(1);
                }
            }
        }
        return "Ya existe un valor con un campo único repetido.";
    }
}
