package com.tomato.common.exception;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * Single error envelope returned by every failure path, including Spring Security filters.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ErrorResponse(
        Instant timestamp,
        int status,
        String code,
        String message,
        Object details,
        String path,
        String correlationId) {

    public static ErrorResponse of(int status, String code, String message, Object details, String path) {
        return new ErrorResponse(Instant.now(), status, code, message, details, path,
                org.slf4j.MDC.get("correlationId"));
    }
}
