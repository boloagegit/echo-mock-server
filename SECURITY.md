# Security Policy

## Supported Versions

| Version | Supported |
|---------|-----------|
| Latest  | ✅        |

## Reporting a Vulnerability

If you discover a security vulnerability in Echo Mock Server, please report it responsibly.

**Do NOT open a public GitHub issue for security vulnerabilities.**

Instead, please email: **[boloage@gmail.com](mailto:boloage@gmail.com)**.

Please do not include credentials, production data, or other secrets in a public issue.

### What to include

- Description of the vulnerability
- Steps to reproduce
- Potential impact
- Suggested fix (if any)

### Response timeline

- **Acknowledgment**: within 48 hours
- **Initial assessment**: within 7 days
- **Fix release**: depends on severity, typically within 30 days

## Security Best Practices for Deployment

When deploying Echo Mock Server in production:

1. **Change default credentials** — Replace the default `admin/admin` password via `ECHO_ADMIN_PASSWORD` environment variable
2. **Keep the Remember Me key private** — Leave `ECHO_REMEMBER_ME_KEY` blank to use a generated key, or set a random secret; never use the old example value `change-me`
3. **Turn off the shared test account** — Set `ECHO_DEFAULT_USER_ENABLED=false` unless someone signs in as `user`
4. **Keep optional features off unless you need them** — Self-registration, bulk import/export and issue reporting are off by default; see [docs/configuration.md](docs/configuration.md) and [docs/install.md](docs/install.md#optional-features)
5. **Use HTTPS** — Deploy behind a reverse proxy (e.g., Nginx) with TLS termination
6. **Restrict network access** — Echo is designed for internal/testing environments; do not expose to the public internet without proper access controls
