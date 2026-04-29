# Build & Deploy

## First-time setup

```bash
chmod +x setup-build-env.sh
./setup-build-env.sh --build
```

This installs JDK 11 + Gradle 7.6.4 via SDKMAN (user home, no root), generates
the Gradle wrapper, and runs the first build. Output JAR:

```
build/libs/morpheus-mfa-enforcer-<version>-all.jar
```

## Subsequent builds

After the first run, `gradlew` is committed and SDKMAN is set up. From then on:

```bash
./gradlew shadowJar
```

## Deploy to Morpheus

1. Open the Morpheus UI → **Administration → Integrations → Plugins**.
2. Click **CHOOSE FILE** and select the `*-all.jar` produced under `build/libs/`.
3. After upload, the plugin loads on every Morpheus appliance node.

## Verifying the plugin is active

1. Log in as a non-master-admin user that does NOT have 2FA enabled.
2. Any page should immediately show the full-screen "Two-Factor Authentication
   Required" overlay.
3. Click the CTA → land on `/user-settings` → click `ENABLE 2FA` → scan QR.
4. Reload any page — overlay should be gone.

To verify the master-admin exemption: log in as the master tenant admin user.
The overlay should NOT appear, even if that user has 2FA off.

## Version bump rule

Bump `version` in `build.gradle` on every revision. The version is part of the
JAR filename, so the operator can tell at a glance which build is loaded in
Morpheus.
