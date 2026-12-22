package com.tomato.live.common.error;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.Map;

/** The one error shape every endpoint returns. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ApiError(
        Instant timestamp,
        int status,
        String code,
        String message,
        Map<String, String> details,
        String path
) {
    public static ApiError of(ErrorCode code, String message, Map<String, String> details, String path) {
        return new ApiError(Instant.now(), code.status().value(), code.name(), message, details, path);
    }
}