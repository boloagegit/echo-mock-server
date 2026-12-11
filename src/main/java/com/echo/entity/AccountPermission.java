package com.echo.entity;

import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * An extra permission granted to one account, on top of its role.
 * <p>
 * Keyed by user name and identity source, so a local account can never claim the grant of an LDAP
 * account with the same name, or the other way round. ADMIN accounts already have every permission;
 * a grant only matters for USER accounts.
 */
@Entity
@Table(name = "account_permissions", uniqueConstraints =
    @UniqueConstraint(name = "uk_account_permission", columnNames = {"username_key", "source", "permission"}))
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AccountPermission {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Exact user name; matched in Java, so database collation never widens a grant. */
    @Column(nullable = false, length = 100)
    private String username;

    /**
     * SHA-256 hex of the exact user name, used for lookups and the unique constraint so both stay
     * case- and whitespace-sensitive on every database.
     */
    @Column(name = "username_key", nullable = false, length = 64)
    private String usernameKey;

    /** Where the account signs in: a grant only applies to sign-ins from the same source. */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private Source source;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private Permission permission;

    @Column(length = 100)
    private String grantedBy;

    private LocalDateTime grantedAt;

    /** Identity source of an account. */
    public enum Source {
        /** Built-in or configured local accounts, signed in with a password stored by Echo. */
        LOCAL,
        /** Accounts signed in through the LDAP directory. */
        LDAP
    }

    /** Permissions that can be granted to individual accounts. */
    public enum Permission {
        /** Export and import rules and responses (the bulk transfer feature must also be enabled). */
        BULK_TRANSFER
    }
}
