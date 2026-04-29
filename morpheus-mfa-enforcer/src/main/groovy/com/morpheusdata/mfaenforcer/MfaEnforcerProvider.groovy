package com.morpheusdata.mfaenforcer

import com.morpheusdata.core.AbstractGlobalUIComponentProvider
import com.morpheusdata.core.MorpheusContext
import com.morpheusdata.core.Plugin
import com.morpheusdata.model.Account
import com.morpheusdata.model.ContentSecurityPolicy
import com.morpheusdata.model.User
import com.morpheusdata.views.HTMLResponse
import com.morpheusdata.views.ViewModel
import groovy.sql.Sql
import groovy.util.logging.Slf4j

import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap

/**
 * Global UI component that enforces 2FA across the entire Morpheus appliance.
 *
 * Decision flow (all server-side):
 *   1) If user/account is null → don't render (anonymous / login page).
 *   2) If user is a master-tenant admin → don't render (recovery exemption).
 *   3) Read the user's 2FA flag from the Morpheus DB via the read-only JDBC
 *      handle exposed by MorpheusReportService. If 2FA is ON → don't render.
 *      If 2FA is OFF (or unreadable) → render the blocking overlay.
 *
 * Why server-side DB check instead of client-side /api/whoami fetch:
 *   The Morpheus REST API requires OAuth2 bearer-token authentication
 *   ("Most /api endpoints require authentication, and will respond with a
 *   HTTP 401 without a valid Authorization header" — morpheus-openapi
 *   docs/authentication_doc.md). The session cookie alone is NOT enough,
 *   so a browser fetch from inside Morpheus pages gets 401. Direct DB read
 *   from inside the plugin is the only reliable path.
 *
 *   Additional benefit: the overlay is shown synchronously on first render,
 *   no flash-of-unblocked-content while a fetch is in flight.
 *
 * Master-admin exemption rule:
 *   account.masterAccount == true  AND
 *   user.permissions has at least one entry whose code starts with "admin-"
 *   (matches the canonical Morpheus admin permission family: admin-tenants,
 *    admin-roles, admin-users, etc.). Non-admin members of the master tenant
 *   are still subject to enforcement.
 */
@Slf4j
class MfaEnforcerProvider extends AbstractGlobalUIComponentProvider {

    // We extend AbstractGlobalUIComponentProvider (not just implement
    // GlobalUIComponentProvider) so we inherit a properly-configured
    // HandlebarsRenderer with three critical helpers already registered:
    //   - registerAssetHelper      → {{asset 'foo.png'}}  works
    //   - registerNonceHelper      → {{nonce}}            works  ← THIS WAS MISSING
    //   - registerI18nHelper       → {{i18n 'some.key'}}  works
    //
    // Without registerNonceHelper, our inline <style nonce="{{nonce}}"> and
    // <script nonce="{{nonce}}"> tags rendered with empty nonces, and the
    // browser silently blocked them under Morpheus's Content-Security-Policy
    // — overlay never showed, no console error visible to the operator.

    Plugin plugin
    MorpheusContext morpheusContext

    MfaEnforcerProvider(Plugin plugin, MorpheusContext morpheusContext) {
        this.plugin = plugin
        this.morpheusContext = morpheusContext
    }

    @Override
    String getCode() {
        return 'morpheus-mfa-enforcer'
    }

    @Override
    String getName() {
        return 'MFA Enforcer'
    }

    /**
     * Required by {@link com.morpheusdata.core.providers.PluginProvider}. Hands
     * back the Morpheus context the plugin was constructed with so the provider
     * can call into Morpheus services if it needs to (currently we don't, but
     * the interface contract still requires this).
     */
    @Override
    MorpheusContext getMorpheus() {
        return this.morpheusContext
    }

    /**
     * Required by {@link com.morpheusdata.core.providers.PluginProvider}.
     */
    @Override
    Plugin getPlugin() {
        return this.plugin
    }

    // getRenderer() is inherited from AbstractGlobalUIComponentProvider — it
    // lazily builds a HandlebarsRenderer with prefix "renderer" + the plugin
    // classloader and registers the asset/nonce/i18n helpers. Don't override.

    /**
     * Allow the overlay's external script/style sources. Currently nothing is
     * loaded from external CDNs — everything is inline — so this returns null.
     * If you later embed Google Fonts / FontAwesome / a CDN, declare the host
     * here so Morpheus's CSP will allow it.
     */
    @Override
    ContentSecurityPolicy getContentSecurityPolicy() {
        return null
    }

    /**
     * Decide whether to render the overlay.
     *
     * Logging is at DEBUG for the steady-state path so an active appliance
     * doesn't spam the log on every page render. The decisive moments
     * (master-admin exemption hit, or DB-read result with caching) are
     * still logged so operators can confirm behaviour without bumping
     * log levels.
     */
    @Override
    Boolean show(User user, Account account) {
        log.debug("[mfa-enforcer] show(): user=${user?.username} id=${user?.id} account=${account?.name} master=${account?.masterAccount}")
        if (user == null || account == null) {
            return false
        }
        if (isMasterTenantAdmin(user, account)) {
            log.debug("[mfa-enforcer] '${user.username}' is master-tenant admin → no overlay (exempt)")
            return false
        }
        boolean using = isUsing2FA(user)
        return !using
    }

    /**
     * Render the blocking overlay HTML+CSS+JS.
     *
     * The template body is intentionally self-contained: no external assets,
     * no dependency on Morpheus's bundled JS framework. This keeps it
     * resilient to Morpheus UI version changes and lets the overlay work even
     * on pages that fail to fully bootstrap.
     *
     * The view model exposes {@code userSettingsUrl} so the "Enable 2FA" CTA
     * stays correct if the path ever changes.
     *
     * @param user the currently logged-in user
     * @param account the user's tenant account
     * @return rendered HTML to be appended to the global page footer
     */
    @Override
    HTMLResponse renderTemplate(User user, Account account) {
        Map<String, Object> data = [
                userSettingsUrl: '/user-settings',
                username       : user?.username
        ]
        ViewModel<Map<String, Object>> model = new ViewModel<>()
        model.object = data
        return getRenderer().renderTemplate("hbs/mfaEnforcer", model)
    }

    /**
     * True iff the user belongs to the master tenant AND has at least one
     * Morpheus admin permission. Permission codes in Morpheus follow the
     * convention {@code admin-<resource>} (admin-tenants, admin-roles,
     * admin-users, admin-zones, admin-plugins, etc.) — any of those is
     * sufficient to mark this user as a platform operator who must NOT be
     * locked out by the enforcer.
     *
     * @param user current user (must not be null)
     * @param account user's tenant (must not be null)
     * @return true if this user should bypass the MFA overlay
     */
    private static boolean isMasterTenantAdmin(User user, Account account) {
        if (!Boolean.TRUE.equals(account.getMasterAccount())) {
            return false
        }
        Map<String, String> permissions = user.getPermissions()
        if (permissions == null || permissions.isEmpty()) {
            return false
        }
        return permissions.keySet().any { String code -> code != null && code.startsWith('admin-') }
    }

    /**
     * Hard-coded canonical column name for the 2FA flag on the {@code user}
     * table. Confirmed via INFORMATION_SCHEMA discovery against a live
     * Morpheus 8.x database on 2026-04-29 (build emr-lnx-console). If a
     * future Morpheus release renames this column, the dynamic-discovery
     * fallback below will catch it and log the actual column name.
     */
    private static final String CANONICAL_2FA_COLUMN = 'is_using2fa'

    /**
     * Per-user-id cache of the last-known 2FA state. Avoids hammering the
     * Morpheus user table with a SELECT on every single page render —
     * `show()` is invoked many times per second across an active appliance,
     * and even read-only SELECTs on InnoDB take share locks under the
     * default REPEATABLE READ isolation. Without caching we observed
     * "Lock wait timeout exceeded" failures on the auth-service UPDATE of
     * `user.last_updated` / `login_attempts` because our long tail of
     * read locks blocked it.
     *
     * TTL is intentionally short (10s). Trade-off:
     *   - User just enabled 2FA: overlay may still appear for up to 10s
     *     until the cache expires. Annoying but tolerable.
     *   - User just disabled 2FA: this plugin only forces ENABLEMENT, so
     *     a short window without overlay is not a security regression
     *     (they had 2FA enabled at the moment of disabling).
     */
    private static final long CACHE_TTL_MS = 10_000L
    private static final ConcurrentHashMap<Long, long[]> TWO_FA_CACHE = new ConcurrentHashMap<>()
    // Cache value: long[2] = [usingTwoFactor (0|1), expiresAtMillis]

    /**
     * One-time verified 2FA column name. Once we successfully read a row from
     * the canonical column on this JVM we never probe again — eliminates the
     * "SELECT canonical FROM user WHERE 1=0" round-trip that 1.0.9 ran on
     * every cache miss.
     *
     * Volatile so a worker thread that just verified the column publishes the
     * result to other threads without needing synchronisation; benign races
     * (two threads probe in parallel before either writes) are acceptable —
     * the second write is identical to the first.
     */
    private static volatile String verifiedColumnName = null

    /**
     * Read the user's 2FA flag from the Morpheus DB.
     *
     * Strategy:
     *   1) Grab a read-only DB connection through MorpheusReportService.
     *      This service is documented as "may not be accessible in all
     *      other contexts" — if {@code getReport()} returns null, we log
     *      WARN and fail open.
     *   2) Try the known canonical column name first ({@code is_using2fa}).
     *      If the column doesn't exist, fall back to INFORMATION_SCHEMA
     *      discovery so a future schema change doesn't break the plugin.
     *   3) Read the flag for the current user.
     *
     * Fail-open: any failure path returns true so the overlay does NOT
     * appear and the appliance is never locked out. The exact failure is
     * always logged so the operator can debug.
     */
    private boolean isUsing2FA(User user) {
        Long userId = user.getId()
        if (userId == null) {
            log.warn("[mfa-enforcer] user.id is null — fail-open")
            return true
        }

        // Fast path: serve from cache if a recent answer exists. Eliminates
        // 99% of DB hits in steady state and prevents the lock contention we
        // observed during auth-service UPDATEs on the user table.
        long now = System.currentTimeMillis()
        long[] cached = TWO_FA_CACHE.get(userId)
        if (cached != null && cached[1] > now) {
            return cached[0] == 1L
        }

        def reportSvc
        try {
            reportSvc = morpheusContext?.getReport()
        } catch (Throwable t) {
            log.error("[mfa-enforcer] morpheusContext.getReport() threw: ${t.message}", t)
            return true
        }
        if (reportSvc == null) {
            log.warn("[mfa-enforcer] morpheusContext.getReport() returned null — DB unavailable. Fail-open.")
            return true
        }

        Connection dbConnection = null
        try {
            dbConnection = reportSvc.getReadOnlyDatabaseConnection().blockingGet()
            Sql sql = new Sql(dbConnection)

            // Resolve the column name. Once verified on this JVM we reuse the
            // cached result and skip the probe entirely.
            String columnName = verifiedColumnName
            if (columnName == null) {
                columnName = CANONICAL_2FA_COLUMN
                try {
                    sql.firstRow("SELECT ${columnName} FROM user WHERE 1=0".toString())
                } catch (Exception probe) {
                    log.warn("[mfa-enforcer] canonical column '${CANONICAL_2FA_COLUMN}' not found — falling back to discovery: ${probe.message}")
                    columnName = discoverTwoFactorColumn(sql)
                    if (columnName == null) {
                        log.warn("[mfa-enforcer] no 2FA-like column found on 'user' table — fail-open")
                        return true
                    }
                    log.info("[mfa-enforcer] using fallback column '${columnName}' for 2FA state lookup")
                }
                verifiedColumnName = columnName
            }

            def row = sql.firstRow(
                    "SELECT ${columnName} AS flag FROM user WHERE id = ?".toString(),
                    [userId]
            )

            // Explicitly commit the read so any share locks InnoDB took on
            // the user row are released immediately. Without this the locks
            // linger until the connection is returned to the pool — which,
            // under load, was long enough to make auth-service UPDATEs of
            // `user.last_updated` / `login_attempts` time out with a
            // PessimisticLockException during login.
            try { sql.commit() } catch (Exception commitEx) {
                log.debug("[mfa-enforcer] post-read commit failed (likely autocommit): ${commitEx.message}")
            }

            if (row == null) {
                log.warn("[mfa-enforcer] user row not found for id=${userId} — fail-open")
                TWO_FA_CACHE.put(userId, [1L, now + CACHE_TTL_MS] as long[])
                return true
            }
            Object flag = row.flag
            boolean result = (flag == true) ||
                    (flag instanceof Number && ((Number) flag).intValue() != 0) ||
                    (flag instanceof String && (flag.equalsIgnoreCase("true") || flag == "1"))
            log.debug("[mfa-enforcer] DB read for '${user.username}': isUsing2FA=${result}; cached for ${CACHE_TTL_MS}ms")
            TWO_FA_CACHE.put(userId, [(result ? 1L : 0L), now + CACHE_TTL_MS] as long[])
            return result
        } catch (Exception e) {
            log.error("[mfa-enforcer] DB read failed for user '${user.username}': ${e.message}", e)
            return true
        } finally {
            if (dbConnection != null) {
                try {
                    reportSvc.releaseDatabaseConnection(dbConnection).subscribe().dispose()
                } catch (Exception ignored) { /* swallow — best-effort cleanup */ }
            }
        }
    }

    /**
     * Walk INFORMATION_SCHEMA on the active database to find a column on the
     * {@code user} table that represents the 2FA boolean flag. Tries
     * progressively wider LIKE patterns, ordered most-specific to least-
     * specific.
     *
     * If nothing matches, dumps the FULL column list of the {@code user}
     * table at WARN level so the operator can identify the right name and
     * we can hard-code it in the next revision.
     *
     * Instance method (not static) so the @Slf4j-generated {@code log} field
     * is available — Groovy's @Slf4j does not synthesize a static logger.
     */
    private String discoverTwoFactorColumn(Sql sql) {
        // Patterns ordered by specificity. {@code %2%f%a%} catches any column
        // whose characters include 2, then f, then a (in that order, with
        // anything between) — matches using_2_f_a, using2_fa, using2fa, etc.
        List<String> patterns = [
                '%2%fa%',
                '%2_fa%',
                '%2%f%a%',
                '%two%factor%',
                '%totp%',
                '%mfa%',
                '%otp%enabled%',
                '%otp%active%'
        ]
        for (String pattern : patterns) {
            try {
                def cols = sql.rows(
                        "SELECT column_name AS col FROM information_schema.columns " +
                                "WHERE table_schema = DATABASE() AND table_name = 'user' AND column_name LIKE ?",
                        [pattern]
                )
                if (cols && !cols.isEmpty()) {
                    List<String> names = cols.collect { it.col as String }
                    log.info("[mfa-enforcer] columns matching '${pattern}': ${names}")
                    // Prefer columns that look like a flag (no 'secret', no 'code', no 'key').
                    String flagLike = names.find { String n ->
                        String lower = n.toLowerCase()
                        return !lower.contains('secret') && !lower.contains('code') && !lower.contains('key')
                    }
                    return flagLike ?: names[0]
                }
            } catch (Exception e) {
                log.debug("[mfa-enforcer] INFORMATION_SCHEMA probe '${pattern}' failed: ${e.message}")
            }
        }

        // Last-resort diagnostic: dump every column on the user table so we
        // can see the actual schema and update the patterns / hard-code the
        // right column in the next build.
        try {
            def allCols = sql.rows(
                    "SELECT column_name AS col FROM information_schema.columns " +
                            "WHERE table_schema = DATABASE() AND table_name = 'user' ORDER BY ordinal_position"
            )
            log.warn("[mfa-enforcer] no 2FA-like column matched. Full 'user' table schema: ${allCols.collect { it.col }}")
        } catch (Exception e) {
            log.warn("[mfa-enforcer] could not dump full user-table schema: ${e.message}")
        }
        return null
    }
}
