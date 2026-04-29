# Morpheus MFA Enforcer

A Morpheus plugin that **forces every user (except master-tenant admins) to
enable two-factor authentication** before they can use the Morpheus UI.

## Why this plugin exists

Morpheus's built-in 2FA support is opt-in per user — there is no native
appliance-wide enforcement (the official documentation says exactly this:
*"There is not currently a way for an administrator to enforce the use of
two-factor authentication appliance-wide."*).

This plugin closes that gap.

## What it does

- Renders a full-screen blocking overlay on every Morpheus page when the
  current user does **not** have 2FA enabled.
- Provides a single CTA: "Go to User Settings → Enable 2FA".
- Suppresses scroll / keyboard interaction with the underlying page until
  2FA is enabled.
- **Exempts master-tenant admins** so platform operators retain a recovery
  path when a regular user loses their authenticator device.

## How it works

| Step | Where | What |
|------|-------|------|
| 1. Server checks tenant + role | `MfaEnforcerProvider.show()` | Skip the overlay entirely for master-tenant admins (account.masterAccount AND has any `admin-*` permission). |
| 2. Server injects overlay HTML | `MfaEnforcerProvider.renderTemplate()` → `mfaEnforcer.hbs` | Always inject (hidden) for non-exempt users. |
| 3. Browser checks 2FA state | inline JS in `mfaEnforcer.hbs` | `GET /api/whoami` → if `user.isUsing2FA === false`, reveal overlay. |
| 4. User clicks CTA | overlay HTML | Redirect to `/user-settings`, where they enable 2FA via the existing Morpheus flow. |

The plugin **does NOT** block login itself. The Morpheus plugin SDK does not
expose a login interceptor. The post-login UI overlay is the closest the SDK
allows and is functionally equivalent for everyday users.

## Scope

- **Applies globally** — every tenant, every user (subject to the master-admin
  exemption).
- **Applies to existing AND new users** — no grace period, no whitelist beyond
  master-tenant admins.
- **Does not log bypass attempts** — by design (per spec).

## Architecture limits (be aware)

A technically savvy user can open browser DevTools and remove the overlay
element. This is a fundamental constraint of any client-side enforcement; if
you need cryptographic-grade enforcement, the proper path is to put Morpheus
behind an SSO/SAML/OIDC identity provider that enforces MFA at the IDP level
(e.g., Azure AD, Okta, Keycloak with OTP/WebAuthn).

For the typical MSP customer setup this plugin's enforcement is sufficient.

## Build

See [`BUILD.md`](./BUILD.md).

## File layout

```
.
├── build.gradle                                 # gradle config (shadowJar)
├── gradle.properties                            # JVM args for the build
├── setup-build-env.sh                           # installs JDK 11 + Gradle 7.6.4
├── BUILD.md                                     # build & deploy steps
├── README.md                                    # this file
└── src/main/
    ├── groovy/com/morpheusdata/mfaenforcer/
    │   ├── MfaEnforcerPlugin.groovy             # Plugin entrypoint, registers provider
    │   └── MfaEnforcerProvider.groovy           # GlobalUIComponentProvider impl
    └── resources/renderer/hbs/
        └── mfaEnforcer.hbs                      # overlay HTML+CSS+JS
```
