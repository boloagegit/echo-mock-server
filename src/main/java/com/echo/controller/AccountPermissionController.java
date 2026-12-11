package com.echo.controller;

import com.echo.entity.AccountPermission.Permission;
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
                "grants", permissions.list());
    }

    /** Replaces the permissions of one account (built-in or LDAP); an empty list removes them all. */
    @PutMapping("/{username}")
    public ResponseEntity<?> replace(@PathVariable String username, @RequestBody Map<String, List<String>> body,
                                     Principal principal) {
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
            return ResponseEntity.ok(permissions.replace(username, wanted, principal.getName()));
        } catch (IllegalArgumentException invalid) {
            return ResponseEntity.badRequest().body(Map.of("error", invalid.getMessage()));
        }
    }

    @DeleteMapping("/{username}")
    public ResponseEntity<Void> revokeAll(@PathVariable String username) {
        permissions.revokeAll(username);
        return ResponseEntity.noContent().build();
    }
}
