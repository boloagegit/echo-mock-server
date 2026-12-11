package com.echo.controller;

import com.echo.entity.AccountPermission.Permission;
import com.echo.entity.AccountPermission.Source;
import com.echo.service.AccountPermissionService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.security.Principal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/** ADMIN-only management of extra permissions granted to individual accounts. */
@RestController
@RequestMapping(value = "/api/admin/account-permissions", produces = "application/json")
@RequiredArgsConstructor
public class AccountPermissionController {

    private final AccountPermissionService permissions;

    /** Grantable permissions, and every account that has at least one. */
    @GetMapping
    public Map<String, Object> list() {
        return Map.of("available", Arrays.stream(Permission.values()).map(Enum::name).toList(),
                "sources", Arrays.stream(Source.values()).map(Enum::name).toList(),
                "grants", permissions.list());
    }

    /**
     * Replaces the permissions of one account; an empty list removes them all. {@code source} is
     * {@code LOCAL} (built-in or configured accounts, the default) or {@code LDAP}.
     */
    @PutMapping("/{username}")
    public ResponseEntity<?> replace(@PathVariable String username,
                                     @RequestParam(defaultValue = "LOCAL") String source,
                                     @RequestBody Map<String, List<String>> body, Principal principal) {
        Source scope = source(source);
        if (scope == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "UNKNOWN_SOURCE"));
        }
        List<Permission> wanted = new ArrayList<>();
        for (String name : body == null ? List.<String>of() : body.getOrDefault("permissions", List.of())) {
            Permission permission = name == null ? null : Arrays.stream(Permission.values())
                    .filter(candidate -> candidate.name().equals(name)).findFirst().orElse(null);
            if (permission == null) {
                return ResponseEntity.badRequest().body(Map.of("error", "UNKNOWN_PERMISSION"));
            }
            wanted.add(permission);
        }
        try {
            return ResponseEntity.ok(permissions.replace(username, scope, wanted, principal.getName()));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("error", invalid.getMessage()));
        }
    }

    @DeleteMapping("/{username}")
    public ResponseEntity<?> revokeAll(@PathVariable String username,
                                       @RequestParam(defaultValue = "LOCAL") String source) {
        Source scope = source(source);
        if (scope == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "UNKNOWN_SOURCE"));
        }
        permissions.revokeAll(username, scope);
        return ResponseEntity.noContent().build();
    }

    private static Source source(String name) {
        return Arrays.stream(Source.values()).filter(candidate -> candidate.name().equals(name)).findFirst().orElse(null);
    }
}
