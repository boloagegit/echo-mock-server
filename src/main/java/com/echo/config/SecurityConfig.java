package com.echo.config;

import com.echo.entity.AccountPermission;
import com.echo.service.AccountPermissionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.core.Authentication;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import com.echo.entity.BuiltinUser;
import com.echo.repository.BuiltinUserRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;

import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.nio.file.Path;
import java.util.Optional;

@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private static final Logger LOG = LoggerFactory.getLogger(SecurityConfig.class);
    private static final String DEFAULT_USER = "user";

    @Value("${echo.admin.username:admin}")
    private String adminUsername;

    @Value("${echo.admin.password:admin}")
    private String adminPassword;

    @Value("${echo.remember-me.key:echo-remember-me-secret}")
    private String rememberMeKey;

    @Value("${echo.remember-me.validity:${server.servlet.session.timeout:30m}}")
    private Duration rememberMeValidity;

    @Value("${echo.remember-me.key-file:./data/remember-me.key}")
    private Path rememberMeKeyFile = Path.of("./data/remember-me.key");

    @Value("${echo.builtin-account.default-user-enabled:true}")
    private boolean defaultUserEnabled = true;

    /**
     * Open for reading only, you need to log in to modify
     */
    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, 
            AuthenticationProvider ldapAuthenticationProvider,
            AuthenticationProvider daoAuthenticationProvider,
            @Qualifier("rememberMeUserDetailsService") UserDetailsService rememberMeUserDetailsService,
            ObjectProvider<AccountPermissionService> accountPermissions) throws Exception {
        // Test slices without the permission service fall back to ADMIN only.
        AuthorizationManager<RequestAuthorizationContext> bulkTransfer = (authentication, context) -> {
            Authentication current = authentication.get();
            AccountPermissionService service = accountPermissions.getIfAvailable();
            boolean allowed = current != null && current.isAuthenticated()
                    && !(current instanceof AnonymousAuthenticationToken)
                    && (service != null ? service.allows(current, AccountPermission.Permission.BULK_TRANSFER)
                            : AccountPermissionService.isAdmin(current));
            return new AuthorizationDecision(allowed);
        };
        String signingKey = RememberMeSigningKey.resolve(rememberMeKey, rememberMeKeyFile);
        http
            .csrf(AbstractHttpConfigurer::disable)
            .headers(h -> h.frameOptions(HeadersConfigurer.FrameOptionsConfig::sameOrigin))
            .authenticationProvider(ldapAuthenticationProvider)
            .authenticationProvider(daoAuthenticationProvider)
            .authorizeHttpRequests(auth -> auth
                // Fully open
                .requestMatchers("/webjars/**", "/login.html", "/*.css", "/*.js", "/composables/*.js", "/favicon.svg", "/favicon.ico", "/i18n/**", "/components/**", "/api/auth/**").permitAll()
                .requestMatchers(HttpMethod.GET,
                        "/actuator/health/liveness", "/actuator/health/readiness").permitAll()
                // Forgot password, self-service registration - public (must be before builtin-users/**)
                .requestMatchers("/api/admin/builtin-users/forgot-password", "/api/admin/builtin-users/register").permitAll()
                // Built-in account management - ADMIN only
                .requestMatchers("/api/admin/builtin-users/**").hasRole("ADMIN")
                .requestMatchers("/api/admin/resources", "/api/admin/resources/**").hasRole("ADMIN")
                // SDK downloads are available to every signed-in user.
                .requestMatchers("/api/admin/sdk", "/api/admin/sdk/**").authenticated()
                // Logged-in users can choose the secure read-only connection DTO; management and testing are still limited to ADMIN
                .requestMatchers(HttpMethod.GET,
                        "/api/admin/jms-target-connections",
                        "/api/admin/http-target-connections").authenticated()
                // The request log may contain the downstream address and request content and is not publicly readable.
                .requestMatchers(HttpMethod.GET,
                        "/api/admin/logs",
                        "/api/admin/logs/summary",
                        "/api/admin/logs/traffic",
                        "/api/admin/logs/*/detail").authenticated()
                .requestMatchers("/api/admin/jms-target-connections/**").hasRole("ADMIN")
                .requestMatchers("/api/admin/http-target-connections/**").hasRole("ADMIN")
                // Issue Report — reply/resolve/reopen/delete only ADMIN
                .requestMatchers("/api/admin/issues/*/reply", "/api/admin/issues/*/resolve", "/api/admin/issues/*/reopen").hasRole("ADMIN")
                .requestMatchers(HttpMethod.DELETE, "/api/admin/issues/*").hasRole("ADMIN")
                // Issue Report — Create/List/View Login required
                .requestMatchers("/api/admin/issues/**").authenticated()
                // User can change password by himself - already logged in
                .requestMatchers("/api/account/change-password").authenticated()
                // Extra per-account permissions are managed by ADMIN only
                .requestMatchers("/api/admin/account-permissions", "/api/admin/account-permissions/**").hasRole("ADMIN")
                // Every bulk transfer path, including single-rule, OpenAPI and response imports: ADMIN, or an
                // account granted BULK_TRANSFER (checked per request, so revoking applies at once)
                .requestMatchers(HttpMethod.POST, "/api/admin/rules/export").access(bulkTransfer)
                .requestMatchers(HttpMethod.GET, "/api/admin/rules/export", "/api/admin/responses/export").access(bulkTransfer)
                .requestMatchers(HttpMethod.POST, "/api/admin/rules/import", "/api/admin/rules/import-batch", "/api/admin/rules/import/preview", "/api/admin/rules/import/confirm", "/api/admin/rules/import-excel", "/api/admin/rules/import-excel/*", "/api/admin/rules/import-openapi/*", "/api/admin/responses/import-batch").access(bulkTransfer)
                // Batch operation only ADMIN (must precede permitAll); other methods on the transfer paths stay ADMIN
                .requestMatchers("/api/admin/rules/export", "/api/admin/rules/import", "/api/admin/rules/import-batch", "/api/admin/rules/import/preview", "/api/admin/rules/import/confirm", "/api/admin/rules/import-excel", "/api/admin/rules/import-excel/*", "/api/admin/rules/import-openapi/*", "/api/admin/responses/import-batch", "/api/admin/rules/batch", "/api/admin/rules/batch/*", "/api/admin/rules/tag/*/*/*", "/api/admin/rules/all", "/api/admin/responses/all", "/api/admin/responses/export", "/api/admin/audit/all", "/api/admin/setup").hasRole("ADMIN")
                // Retrieving all rules/all response contents at one time requires logging in: the amount of data increases with rules and responses, and a large number of calls without logging in may exhaust memory.
                // The screen uses the pagination and summary open below API
                .requestMatchers(HttpMethod.GET, "/api/admin/rules", "/api/admin/responses").authenticated()
                // Read only API open
                .requestMatchers(HttpMethod.GET, "/", "/index.html", "/api/admin/status", "/api/admin/rules/*", "/api/admin/rules/import-template", "/api/admin/rules/*/audit", "/api/admin/rules/*/order", "/api/admin/audit", "/api/admin/responses/*", "/api/admin/responses/*/rules", "/api/admin/responses/summary").permitAll()
                // Others require login (POST/PUT/DELETE)
                .anyRequest().authenticated()
            )
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(noPopupEntryPoint())
            )
            .httpBasic(basic -> basic
                .authenticationEntryPoint(noPopupEntryPoint())
            )
            .formLogin(form -> form
                .loginPage("/login.html")
                .loginProcessingUrl("/api/auth/login")
                .defaultSuccessUrl("/", true)
                .failureUrl("/login.html?error=true")
                .permitAll()
            )
            .rememberMe(rm -> rm
                .key(signingKey)
                .tokenValiditySeconds((int) rememberMeValidity.toSeconds())
                .userDetailsService(rememberMeUserDetailsService)
                .useSecureCookie(false)
            )
            .logout(logout -> logout
                .logoutUrl("/api/auth/logout")
                .logoutSuccessUrl("/")
                .deleteCookies("remember-me")
            );
        return http.build();
    }

    /**
     * /mock/** completely bypasses Security Filter Chain to prevent Authorization header from being intercepted
     */
    @Bean
    public WebSecurityCustomizer webSecurityCustomizer() {
        return web -> web.ignoring().requestMatchers("/mock/**");
    }

    @Bean
    @Primary
    public UserDetailsService inMemoryUserDetailsService(PasswordEncoder passwordEncoder,
                                                         BuiltinUserRepository builtinUserRepository) {
        // Supports {bcrypt} or {noop} prefix, if there is no prefix, it will be regarded as clear code
        String password = adminPassword.startsWith("{") ? adminPassword : "{noop}" + adminPassword;
        var admin = User.builder()
                .username(adminUsername)
                .password(password)
                .roles("ADMIN")
                .build();

        InMemoryUserDetailsManager inMemory = new InMemoryUserDetailsManager(admin);
        // Shared USER account for testing. On by default because existing environments may sign in with it.
        if (defaultUserEnabled && !DEFAULT_USER.equalsIgnoreCase(adminUsername)) {
            inMemory.createUser(User.builder()
                    .username(DEFAULT_USER)
                    .password("{bcrypt}$2a$10$P90qs9C/P5LWb/qpUWrVu.rt5qjUNi1VHFtZF4baRU12XJY77u8C6")
                    .roles("USER")
                    .build());
            LOG.warn("The shared test account '{}' (role USER) is enabled and its credentials ship with the public "
                    + "source code. Set ECHO_DEFAULT_USER_ENABLED=false if nobody uses it.", DEFAULT_USER);
        }

        // Password authentication must only resolve an existing local account.
        return username -> {
            // 1. Check BuiltinUserRepository first
            Optional<BuiltinUser> builtinUser = builtinUserRepository.findByUsername(username);
            if (builtinUser.isPresent()) {
                BuiltinUser bu = builtinUser.get();
                // The ROLE_ prefix is removed from the character, and the roles() of Spring Security will be automatically added back.
                String role = bu.getRole().startsWith("ROLE_")
                        ? bu.getRole().substring(5)
                        : bu.getRole();
                return User.builder()
                        .username(bu.getUsername())
                        .password("{bcrypt}" + bu.getPassword())
                        .roles(role)
                        .disabled(!bu.getEnabled())
                        .build();
            }

            // 2. Check InMemory (admin account number, etc.)
            return inMemory.loadUserByUsername(username);
        };
    }

    /**
     * LDAP remember-me identities are authenticated by the signed cookie, not by
     * their placeholder password. Never supply this adapter to the DAO provider.
     * Preserve the existing LDAP cookie identity and local password-change binding.
     */
    @Bean
    public UserDetailsService rememberMeUserDetailsService(
            @Qualifier("inMemoryUserDetailsService") UserDetailsService localUsers) {
        return username -> {
            try {
                return localUsers.loadUserByUsername(username);
            } catch (UsernameNotFoundException missingLocalUser) {
                // Marked as LDAP so grants for LDAP accounts follow the identity across cookie sign-ins.
                return User.builder().username(username).password("{noop}")
                        .authorities("ROLE_USER", AccountPermissionService.LDAP_IDENTITY_AUTHORITY).build();
            }
        };
    }

    @Bean
    public AuthenticationProvider daoAuthenticationProvider(
            @Qualifier("inMemoryUserDetailsService") UserDetailsService userDetailsService,
            PasswordEncoder passwordEncoder) {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider();
        provider.setUserDetailsService(userDetailsService);
        provider.setPasswordEncoder(passwordEncoder);
        return provider;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }

    /**
     * Customized EntryPoint: Returns 401 JSON without WWW-Authenticate header,
     * Prevent the browser from popping up the native Basic Auth login box.
     */
    private AuthenticationEntryPoint noPopupEntryPoint() {
        return (request, response, authException) -> {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"Unauthorized\"}");
        };
    }
}
