package com.morpheusdata.mfaenforcer

import com.morpheusdata.core.Plugin

/**
 * Morpheus MFA Enforcer plugin.
 *
 * Forces every Morpheus user (except master-tenant admins) to enable two-factor
 * authentication. Implemented as a {@link com.morpheusdata.core.providers.GlobalUIComponentProvider}
 * that injects a full-screen blocking overlay into every page render when the
 * current user does not have 2FA enabled.
 *
 * Why a global UI component instead of a login interceptor?
 *   The Morpheus plugin SDK does NOT expose a login/authentication hook — there
 *   is no LoginProvider, AuthenticationProvider, or SessionListener. The closest
 *   server-side hook called on every page render with the active User+Account is
 *   GlobalUIComponentProvider. Combined with a small piece of client-side JS
 *   that checks /api/whoami.isUsing2FA, this gives us effective post-login
 *   enforcement without modifying Morpheus core.
 *
 * Registered providers:
 *   - {@link MfaEnforcerProvider} — the global UI component that drives
 *                                   the master-admin exemption (server side)
 *                                   and the 2FA check + overlay (client side).
 */
class MfaEnforcerPlugin extends Plugin {

    @Override
    String getCode() {
        return 'morpheus-mfa-enforcer-plugin'
    }

    @Override
    void initialize() {
        this.setName("MFA Enforcer")
        this.setDescription("Forces all Morpheus users (except master-tenant admins) to enable two-factor authentication. Renders a blocking overlay on every page until the user enables 2FA in /user-settings.")

        MfaEnforcerProvider provider = new MfaEnforcerProvider(this, morpheus)
        this.pluginProviders.put(provider.code, provider)
    }

    @Override
    void onDestroy() {
    }
}
