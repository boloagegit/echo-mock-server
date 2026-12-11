package com.echo.controller;

import com.echo.service.AccountPermissionService;
import com.echo.entity.AccountPermission;
import com.echo.entity.BuiltinUser;
import com.echo.dto.BuiltinUserPageDto;
import com.echo.dto.BuiltinUserSummaryDto;
import com.echo.service.BuiltinUserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.web.bind.annotation.*;

import jakarta.persistence.OptimisticLockException;
import jakarta.servlet.http.HttpServletRequest;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Built-in account management REST API
 * <p>
 * Provides account CRUD, activation/deactivation, password reset, forgotten password, self-service registration and other functions.
 */
@Slf4j
@RestController
@RequestMapping(value = "/api/admin/builtin-users", produces = "application/json")
@RequiredArgsConstructor
public class BuiltinAccountController {

    private final BuiltinUserService builtinUserService;
    private final AccountPermissionService accountPermissionService;

    @Value("${echo.builtin-account.self-registration:false}")
    private boolean selfRegistrationEnabled;

    /** Public endpoint rate limit: 10 max per minute per IP */
    private static final int RATE_LIMIT = 10;
    private final Cache<String, AtomicInteger> rateLimitCache = Caffeine.newBuilder()
            .expireAfterWrite(1, TimeUnit.MINUTES)
            .maximumSize(10000)
            .build();

    private boolean isRateLimited(String ip) {
        AtomicInteger counter = rateLimitCache.get(ip, k -> new AtomicInteger(0));
        return counter.incrementAndGet() > RATE_LIMIT;
    }

    @GetMapping
    public ResponseEntity<List<BuiltinUser>> listUsers() {
        return ResponseEntity.ok(builtinUserService.listUsers());
    }

    @GetMapping("/page")
    public ResponseEntity<BuiltinUserPageDto> queryUsers(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String role,
            @RequestParam(required = false) Boolean enabled,
            @RequestParam(required = false) Boolean passwordResetRequested,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "username") String sort,
            @RequestParam(defaultValue = "asc") String direction) {
        var result = builtinUserService.queryUsers(keyword, role, enabled,
                passwordResetRequested, page, size, sort, direction);
        return ResponseEntity.ok(new BuiltinUserPageDto(
                result.getContent().stream().map(BuiltinUserSummaryDto::from).toList(),
                result.getNumber(), result.getSize(), result.getTotalElements(), result.getTotalPages()));
    }

    @PostMapping
    public ResponseEntity<?> createUser(@RequestBody Map<String, String> body) {
        return handleRequest(() -> {
            BuiltinUser user = builtinUserService.createUser(body.get("username"), body.get("password"));
            return ResponseEntity.status(HttpStatus.CREATED).body(user);
        });
    }

    @PutMapping("/{id}/enable")
    public ResponseEntity<?> enableUser(@PathVariable Long id) {
        return handleRequest(() -> { builtinUserService.enableUser(id); return ResponseEntity.ok().build(); });
    }

    @PutMapping("/{id}/disable")
    public ResponseEntity<?> disableUser(@PathVariable Long id) {
        return handleRequest(() -> { builtinUserService.disableUser(id); return ResponseEntity.ok().build(); });
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<?> deleteUser(@PathVariable Long id) {
        return handleRequest(() -> {
            // A later account with the same name must not inherit the deleted account's permissions.
            accountPermissionService.revokeAll(builtinUserService.deleteUser(id), AccountPermission.Source.LOCAL);
            return ResponseEntity.ok().build();
        });
    }

    @PostMapping("/{id}/reset-password")
    public ResponseEntity<?> resetPassword(@PathVariable Long id) {
        return handleRequest(() -> {
            String tempPassword = builtinUserService.resetPassword(id);
            return ResponseEntity.ok(Map.of("tempPassword", tempPassword));
        });
    }

    /** Forgot password request (public) - returns the same format regardless of whether the account exists */
    @PostMapping("/forgot-password")
    public ResponseEntity<Map<String, String>> forgotPassword(@RequestBody Map<String, String> body, HttpServletRequest request) {
        if (isRateLimited(request.getRemoteAddr())) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error", "RATE_LIMITED"));
        }
        builtinUserService.requestPasswordReset(body.get("username"));
        return ResponseEntity.ok(Map.of("message", "OK"));
    }

    /** Self-service registration (public, echo.builtin-account.self-registration needs to be enabled) */
    @PostMapping("/register")
    public ResponseEntity<?> selfRegister(@RequestBody Map<String, String> body, HttpServletRequest request) {
        if (isRateLimited(request.getRemoteAddr())) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("error", "RATE_LIMITED"));
        }
        if (!selfRegistrationEnabled) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .body(Map.of("error", "SELF_REGISTRATION_DISABLED"));
        }
        try {
            BuiltinUser user = builtinUserService.createUser(body.get("username"), body.get("password"));
            return ResponseEntity.status(HttpStatus.CREATED).body(user);
        } catch (IllegalArgumentException e) {
            return mapErrorResponse(e.getMessage());
        }
    }

    /** Unified processing of IllegalArgumentException + optimistic lock conflicts */
    private ResponseEntity<?> handleRequest(RequestAction action) {
        try {
            return action.execute();
        } catch (IllegalArgumentException e) {
            return mapErrorResponse(e.getMessage());
        } catch (ObjectOptimisticLockingFailureException | OptimisticLockException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "OPTIMISTIC_LOCK_CONFLICT"));
        }
    }

    private ResponseEntity<Map<String, String>> mapErrorResponse(String errorCode) {
        HttpStatus status = switch (errorCode) {
            case "USERNAME_EXISTS" -> HttpStatus.CONFLICT;
            case "USERNAME_LENGTH", "PASSWORD_TOO_SHORT", "CANNOT_DELETE_ONLY_ADMIN", "OLD_PASSWORD_INCORRECT" -> HttpStatus.BAD_REQUEST;
            case "USER_NOT_FOUND" -> HttpStatus.NOT_FOUND;
            default -> HttpStatus.BAD_REQUEST;
        };
        return ResponseEntity.status(status).body(Map.of("error", errorCode));
    }

    @FunctionalInterface
    private interface RequestAction {
        ResponseEntity<?> execute();
    }
}
