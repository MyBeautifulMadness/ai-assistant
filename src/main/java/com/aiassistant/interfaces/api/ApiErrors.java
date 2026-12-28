package com.aiassistant.interfaces.api;

import com.aiassistant.contracts.common.ContractException;
import com.aiassistant.contracts.common.ErrorCode;
import com.aiassistant.contracts.common.ErrorInfo;
import com.aiassistant.interfaces.api.dto.ErrorResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(assignableTypes = {AssistantController.class, ProjectController.class})
class ApiErrors {
    private static final Logger LOG = LoggerFactory.getLogger(ApiErrors.class);

    @ExceptionHandler(ContractException.class)
    ResponseEntity<ErrorResponse> contract(ContractException exception) {
        var error = exception.getError();
        int status = switch (error.getCode()) {
            case INVALID_ARGUMENT -> 400;
            case UNAUTHENTICATED -> 401;
            case ACCESS_DENIED -> 403;
            case NOT_FOUND -> 404;
            case CONFLICT -> 409;
            case RATE_LIMITED -> 429;
            case INTEGRATION_UNAVAILABLE, LLM_UNAVAILABLE, MCP_UNAVAILABLE, SANDBOX_UNAVAILABLE -> 503;
            default -> 500;
        };
        return ResponseEntity.status(status).body(new ErrorResponse(error));
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class,
        ServletRequestBindingException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorResponse> invalid() {
        return response(400, ErrorCode.INVALID_ARGUMENT, "Invalid request parameters or JSON body", false);
    }

    @ExceptionHandler(DataAccessResourceFailureException.class)
    ResponseEntity<ErrorResponse> unavailable() {
        return response(503, ErrorCode.INTEGRATION_UNAVAILABLE, "Task storage is unavailable", true);
    }

    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<ErrorResponse> internal(RuntimeException exception) {
        LOG.error("API request failed with {}", exception.getClass().getSimpleName());
        return response(500, ErrorCode.INTERNAL_ERROR, "Internal request failure", false);
    }

    private static ResponseEntity<ErrorResponse> response(int status, ErrorCode code, String message, boolean retryable) {
        return ResponseEntity.status(status).body(new ErrorResponse(new ErrorInfo(code, message, retryable)));
    }
}
