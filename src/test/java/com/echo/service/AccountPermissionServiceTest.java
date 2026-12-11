package com.echo.service;

import com.echo.entity.AccountPermission;
import com.echo.entity.AccountPermission.Permission;
import com.echo.entity.AccountPermission.Source;
import com.echo.repository.AccountPermissionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.ldap.userdetails.LdapUserDetailsImpl;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AccountPermissionServiceTest {

    private final AccountPermissionRepository repository = mock(AccountPermissionRepository.class);
    private final AccountPermissionService service = new AccountPermissionService(repository);

    @Test
    void anLdapGrantAppliesToLdapSignInsOnly() {
        when(repository.findByUsernameKey(AccountPermissionService.lookupKey("alice"))).thenReturn(List.of(row("alice", Source.LDAP)));

        assertThat(service.allows(ldap("alice"), Permission.BULK_TRANSFER)).isTrue();
        assertThat(service.allows(rememberedLdap("alice"), Permission.BULK_TRANSFER)).isTrue();
        assertThat(service.allows(local("alice"), Permission.BULK_TRANSFER)).isFalse();
    }

    @Test
    void aLocalGrantAppliesToLocalSignInsOnly() {
        when(repository.findByUsernameKey(AccountPermissionService.lookupKey("vendor"))).thenReturn(List.of(row("vendor", Source.LOCAL)));

        assertThat(service.allows(local("vendor"), Permission.BULK_TRANSFER)).isTrue();
        assertThat(service.allows(ldap("vendor"), Permission.BULK_TRANSFER)).isFalse();
    }

    @Test
    void namesMatchExactly() {
        // The database may compare case- and padding-insensitively; the service must not.
        when(repository.findByUsernameKey(AccountPermissionService.lookupKey(" vendor"))).thenReturn(List.of(row("vendor", Source.LOCAL)));
        when(repository.findByUsernameKey(AccountPermissionService.lookupKey("Vendor"))).thenReturn(List.of(row("vendor", Source.LOCAL)));

        assertThat(service.allows(local(" vendor"), Permission.BULK_TRANSFER)).isFalse();
        assertThat(service.allows(local("Vendor"), Permission.BULK_TRANSFER)).isFalse();
    }

    @Test
    void paddedOrBlankNamesCannotBeGranted() {
        for (String name : new String[] {" vendor", "vendor ", "ven dor", "", "a".repeat(101)}) {
            assertThatThrownBy(() -> AccountPermissionService.validUsername(name))
                    .as(name).hasMessage("INVALID_USERNAME");
        }
        assertThat(AccountPermissionService.validUsername("Vendor.Transfer")).isEqualTo("Vendor.Transfer");
    }

    @Test
    void theStoredKeyIsCaseAndWhitespaceSensitiveWhateverTheCollation() {
        // Lowercase hex digests: equal only for identical names, even under case-insensitive collations.
        assertThat(AccountPermissionService.lookupKey("Vendor")).isNotEqualTo(AccountPermissionService.lookupKey("vendor"));
        assertThat(AccountPermissionService.lookupKey("vendor ")).isNotEqualTo(AccountPermissionService.lookupKey("vendor"));
        assertThat(AccountPermissionService.lookupKey("vendor")).matches("[0-9a-f]{64}");
    }

    private static AccountPermission row(String name, Source source) {
        return AccountPermission.builder().username(name).usernameKey(AccountPermissionService.lookupKey(name)).source(source)
                .permission(Permission.BULK_TRANSFER).build();
    }

    private static Authentication local(String name) {
        User user = new User(name, "secret", List.of(new SimpleGrantedAuthority("ROLE_USER")));
        return UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
    }

    private static Authentication ldap(String name) {
        LdapUserDetailsImpl.Essence essence = new LdapUserDetailsImpl.Essence();
        essence.setUsername(name);
        essence.setDn("uid=" + name + ",ou=people,dc=example,dc=com");
        LdapUserDetailsImpl user = (LdapUserDetailsImpl) essence.createUserDetails();
        return UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
    }

    private static Authentication rememberedLdap(String name) {
        User user = new User(name, "", List.of(new SimpleGrantedAuthority("ROLE_USER"),
                new SimpleGrantedAuthority(AccountPermissionService.LDAP_IDENTITY_AUTHORITY)));
        return UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities());
    }
}
