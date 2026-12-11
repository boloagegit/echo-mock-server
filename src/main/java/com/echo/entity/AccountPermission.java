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
 * Keyed by user name, so it applies to built-in and LDAP accounts alike. ADMIN accounts already have
 * every permission; a grant only matters for USER accounts.
 */
@Entity
@Table(name = "account_permissions", uniqueConstraints =
    @UniqueConstraint(name = "uk_account_permission", columnNames = {"username_key", "permission"}))
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AccountPermission {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** User name as the administrator entered it. */
    @Column(nullable = false, length = 100)
    private String username;

    /** Trimmed user name used for matching; exact and case-sensitive, like built-in accounts. */
    @Column(name = "username_key", nullable = false, length = 100)
    private String usernameKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private Permission permission;

    @Column(length = 100)
    private String grantedBy;

    private LocalDateTime grantedAt;

    /** Permissions that can be granted to individual accounts. */
    public enum Permission {
        /** Export and import rules and responses (the bulk transfer feature must also be enabled). */
        BULK_TRANSFER
    }
}
