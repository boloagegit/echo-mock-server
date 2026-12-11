package com.echo.service;

import com.echo.entity.AccountPermission;
import com.echo.entity.AccountPermission.Permission;
import com.echo.repository.AccountPermissionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Extra permissions granted to individual accounts by an administrator.
 * <p>
 * Checked on every protected request rather than stored in the session, so a grant or revocation
 * applies at once, including to accounts that are already signed in.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountPermissionService {

    static final int MAX_USERNAME_LENGTH = 100;

    private final AccountPermissionRepository repository;

    /** One account and the permissions granted to it. */
    public record Grant(String username, List<Permission> permissions, String grantedBy, LocalDateTime grantedAt) {
        public Grant {
            permissions = List.copyOf(permissions);
        }
    }

    /** True for ADMIN accounts, or when the permission was granted to this signed-in account. */
    @Transactional(readOnly = true)
    public boolean allows(Authentication authentication, Permission permission) {
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return false;
        }
        if (isAdmin(authentication)) {
            return true;
        }
        String key = key(authentication.getName());
        // Compared again here: MySQL/MariaDB/SQL Server collations compare strings case-insensitively.
        return key != null && repository.findByUsernameKey(key).stream()
                .anyMatch(row -> key.equals(row.getUsernameKey()) && row.getPermission() == permission);
    }

    public static boolean isAdmin(Authentication authentication) {
        return authentication.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    @Transactional(readOnly = true)
    public List<Grant> list() {
        Map<String, List<AccountPermission>> byUser = new LinkedHashMap<>();
        for (AccountPermission row : repository.findAllByOrderByUsernameKeyAscPermissionAsc()) {
            byUser.computeIfAbsent(row.getUsernameKey(), k -> new ArrayList<>()).add(row);
        }
        return byUser.values().stream().map(AccountPermissionService::toGrant).toList();
    }

    /**
     * Replaces the permissions of one account; an empty set removes the account from the list.
     *
     * @throws IllegalArgumentException {@code INVALID_USERNAME} for an empty or malformed user name
     */
    @Transactional
    public Grant replace(String username, Collection<Permission> permissions, String grantedBy) {
        String name = validUsername(username);
        String key = key(name);
        Set<Permission> wanted = permissions == null || permissions.isEmpty()
                ? EnumSet.noneOf(Permission.class) : EnumSet.copyOf(permissions);
        List<AccountPermission> existing = exact(repository.findByUsernameKey(key), key);
        for (AccountPermission row : existing) {
            if (!wanted.remove(row.getPermission())) {
                repository.delete(row);
                log.info("Revoked {} from account {} by {}", row.getPermission(), row.getUsername(), grantedBy);
            }
        }
        LocalDateTime now = LocalDateTime.now();
        for (Permission permission : wanted) {
            repository.save(AccountPermission.builder().username(name).usernameKey(key)
                    .permission(permission).grantedBy(grantedBy).grantedAt(now).build());
            log.info("Granted {} to account {} by {}", permission, name, grantedBy);
        }
        repository.flush();
        List<AccountPermission> rows = exact(repository.findByUsernameKey(key), key);
        return rows.isEmpty() ? new Grant(name, List.of(), null, null) : toGrant(rows);
    }

    /** Removes every grant of an account, e.g. when a built-in account is deleted. */
    @Transactional
    public void revokeAll(String username) {
        String key = key(username);
        if (key == null) return;
        List<AccountPermission> rows = exact(repository.findByUsernameKey(key), key);
        if (!rows.isEmpty()) {
            repository.deleteAll(rows);
            log.info("Revoked all extra permissions from account {}", username);
        }
    }

    /** Rows whose key matches exactly, whatever the database collation. */
    private static List<AccountPermission> exact(List<AccountPermission> rows, String key) {
        return rows.stream().filter(row -> key.equals(row.getUsernameKey())).toList();
    }

    private static Grant toGrant(List<AccountPermission> rows) {
        AccountPermission latest = rows.get(0);
        Set<Permission> permissions = EnumSet.noneOf(Permission.class);
        for (AccountPermission row : rows) {
            permissions.add(row.getPermission());
            if (row.getGrantedAt() != null
                    && (latest.getGrantedAt() == null || row.getGrantedAt().isAfter(latest.getGrantedAt()))) {
                latest = row;
            }
        }
        return new Grant(latest.getUsername(), List.copyOf(permissions), latest.getGrantedBy(), latest.getGrantedAt());
    }

    static String validUsername(String username) {
        String name = username == null ? "" : username.trim();
        if (name.isEmpty() || name.length() > MAX_USERNAME_LENGTH
                || name.chars().anyMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))) {
            throw new IllegalArgumentException("INVALID_USERNAME");
        }
        return name;
    }

    /**
     * The authenticated name exactly as given: built-in user names are case- and whitespace-sensitive,
     * so folding case or trimming would let a look-alike account, e.g. a self-registered
     * "Vendor" or " vendor", inherit another account's grants.
     */
    static String key(String username) {
        return username == null || username.isEmpty() ? null : username;
    }
}
