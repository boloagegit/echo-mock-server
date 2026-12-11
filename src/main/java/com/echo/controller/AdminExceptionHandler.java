package com.echo.controller;

import com.echo.config.ImportSizeLimitConfiguration;
import com.echo.service.RuleApplyValidationException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.web.servlet.MultipartProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.HashMap;
import java.util.Map;

/** Error response from the management background API: 400 and error message will be returned when the input is incorrect. It only applies to the following controller and does not affect the mock request. */
@RestControllerAdvice(assignableTypes = {
        SystemController.class,
        RuleController.class,
        RuleApplyController.class,
        RuleStateController.class,
        ImportExportController.class,
        ResponseController.class,
        RequestLogController.class,
        AuditController.class,
        ScenarioController.class,
})
public class AdminExceptionHandler {

    private final long maxUploadBytes;

    @Autowired
    public AdminExceptionHandler(ObjectProvider<MultipartProperties> multipartProperties) {
        // Test slices without multipart auto-configuration fall back to Spring's defaults.
        this(multipartProperties.getIfAvailable(MultipartProperties::new));
    }

    public AdminExceptionHandler(MultipartProperties multipartProperties) {
        this.maxUploadBytes = ImportSizeLimitConfiguration.fileLimitBytes(multipartProperties);
    }

    /** Uploads without a Content-Length are only caught here, once the multipart limit is hit. */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<String> handleUploadTooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .contentType(MediaType.APPLICATION_JSON)
                .body(ImportSizeLimitConfiguration.body(maxUploadBytes));
    }

    @ExceptionHandler(RuleApplyValidationException.class)
    public ResponseEntity<Map<String, Object>> handleRuleApplyValidation(RuleApplyValidationException e) {
        Map<String, Object> body = new HashMap<>();
        body.put("error", e.getMessage());
        body.put("validationCode", e.getValidationCode());
        body.put("path", e.getPath());
        body.putAll(e.getDetails());
        return ResponseEntity.badRequest().body(body);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
}
