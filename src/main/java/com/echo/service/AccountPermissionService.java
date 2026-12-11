package com.echo.service;

import com.echo.entity.AccountPermission;
import com.echo.entity.AccountPermission.Permission;
import com.echo.entity.AccountPermission.Source;
import com.echo.repository.AccountPermissionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.ldap.userdetails.LdapUserDetails;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HexFormat;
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

    /**
     * Authority carried by LDAP identities restored from a remember-me cookie, whose principal is a
     * placeholder rather than {@link LdapUserDetails}.
     */
    public static final String LDAP_IDENTITY_AUTHORITY = "IDENTITY_LDAP";

    private final AccountPermissionRepository repository;

    /** One account and the permissions granted to it. */
    public record Grant(String username, Source source, List<Permission> permissions, String grantedBy,
                        LocalDateTime grantedAt) {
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
        Source source = sourceOf(authentication);
        // Compared again here: MySQL/MariaDB/SQL Server collations compare strings case-insensitively.
        return key != null && exact(repository.findByUsernameKey(lookupKey(key)), key, source).stream()
                .anyMatch(row -> row.getPermission() == permission);
    }

    /**
     * LDAP for a directory sign-in (or its remember-me cookie), LOCAL otherwise. A local account that
     * shares an LDAP account's name signs in through the DAO provider, so it never counts as LDAP.
     */
    static Source sourceOf(Authentication authentication) {
        if (authentication.getPrincipal() instanceof LdapUserDetails
                || authentication.getAuthorities().stream()
                        .anyMatch(a -> LDAP_IDENTITY_AUTHORITY.equals(a.getAuthority()))) {
            return Source.LDAP;
        }
        return Source.LOCAL;
    }

    public static boolean isAdmin(Authentication authentication) {
        return authentication.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    @Transactional(readOnly = true)
    public List<Grant> list() {
        Map<String, List<AccountPermission>> byUser = new LinkedHashMap<>();
        for (AccountPermission row : repository.findAllByOrderByUsernameAscPermissionAsc()) {
            byUser.computeIfAbsent(row.getSource() + ":" + row.getUsernameKey(), k -> new ArrayList<>()).add(row);
        }
        return byUser.values().stream().map(AccountPermissionService::toGrant).toList();
    }

    /**
     * Replaces the permissions of one account; an empty set removes the account from the list.
     *
     * @throws IllegalArgumentException {@code INVALID_USERNAME} for an empty or malformed user name
     */
    @Transactional
    public Grant replace(String username, Source source, Collection<Permission> permissions, String grantedBy) {
        String name = validUsername(username);
        String key = key(name);
        Source scope = source == null ? Source.LOCAL : source;
        Set<Permission> wanted = permissions == null || permissions.isEmpty()
                ? EnumSet.noneOf(Permission.class) : EnumSet.copyOf(permissions);
        List<AccountPermission> existing = exact(repository.findByUsernameKey(lookupKey(key)), key, scope);
        for (AccountPermission row : existing) {
            if (!wanted.remove(row.getPermission())) {
                repository.delete(row);
                log.info("Revoked {} from {} account {} by {}", row.getPermission(), scope, row.getUsername(), grantedBy);
            }
        }
        LocalDateTime now = LocalDateTime.now();
        for (Permission permission : wanted) {
            repository.save(AccountPermission.builder().username(name).usernameKey(lookupKey(key)).source(scope)
                    .permission(permission).grantedBy(grantedBy).grantedAt(now).build());
            log.info("Granted {} to {} account {} by {}", permission, scope, name, grantedBy);
        }
        repository.flush();
        List<AccountPermission> rows = exact(repository.findByUsernameKey(lookupKey(key)), key, scope);
        return rows.isEmpty() ? new Grant(name, scope, List.of(), null, null) : toGrant(rows);
    }

    /** Removes every grant of an account, e.g. when a built-in account is deleted. */
    @Transactional
    public void revokeAll(String username, Source source) {
        String key = key(username);
        if (key == null) return;
        Source scope = source == null ? Source.LOCAL : source;
        List<AccountPermission> rows = exact(repository.findByUsernameKey(lookupKey(key)), key, scope);
        if (!rows.isEmpty()) {
            repository.deleteAll(rows);
            log.info("Revoked all extra permissions from {} account {}", scope, username);
        }
    }

    /** Rows of one source whose key matches exactly, whatever the database collation. */
    private static List<AccountPermission> exact(List<AccountPermission> rows, String key, Source source) {
        return rows.stream().filter(row -> key.equals(row.getUsername()) && row.getSource() == source).toList();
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
        return new Grant(latest.getUsername(), latest.getSource(), List.copyOf(permissions), latest.getGrantedBy(),
                latest.getGrantedAt());
    }

    static String validUsername(String username) {
        // Not trimmed: a padded name is a different built-in account, so it is rejected, never retargeted.
        String name = username == null ? "" : username;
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
    /**
     * SHA-256 of the exact name, as lowercase hex: stored as {@code username_key} so that lookups and
     * the unique constraint are exact on every database, including MySQL/MariaDB/SQL Server, whose
     * default collations compare strings case-insensitively and ignore trailing spaces.
     */
    static String lookupKey(String name) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(name.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is not available", impossible);
        }
    }

    static String key(String username) {
        return username == null || username.isEmpty() ? null : username;
    }
}
