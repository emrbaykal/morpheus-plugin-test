#!/usr/bin/env bash
#
# Prepares the Linux build environment for the Morpheus MFA Enforcer plugin.
#
# Usage:
#   chmod +x setup-build-env.sh
#   ./setup-build-env.sh           # install + verify
#   ./setup-build-env.sh --build   # install, then run shadowJar
#
# Same approach as the tenant-socket-report plugin: SDKMAN-managed JDK 11 +
# Gradle 7.6.4, no root required, gradle wrapper generated for repeatable
# builds.
#
set -euo pipefail

JDK_VERSION="11.0.22-tem"        # SDKMAN identifier (Temurin 11)
GRADLE_VERSION="7.6.4"           # Morpheus plugin docs require 6.5+
PLUGIN_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

say() { printf '\033[1;34m[setup]\033[0m %s\n' "$*"; }
die() { printf '\033[1;31m[error]\033[0m %s\n' "$*" >&2; exit 1; }

ensure_sdkman() {
    if [[ -s "${HOME}/.sdkman/bin/sdkman-init.sh" ]]; then
        say "SDKMAN already installed."
    else
        say "Installing SDKMAN into the user home (no root required)..."
        command -v curl >/dev/null 2>&1 || die "curl is required — install it with: apt install curl / yum install curl"
        curl -fsSL "https://get.sdkman.io" | bash
    fi
    set +u
    # shellcheck source=/dev/null
    source "${HOME}/.sdkman/bin/sdkman-init.sh"
    set -u
}

ensure_java() {
    if command -v javac >/dev/null 2>&1 && javac -version 2>&1 | grep -qE '1\.8|1[0-9]|[2-9][0-9]'; then
        say "javac found: $(javac -version 2>&1)"
        return
    fi
    ensure_sdkman
    say "Installing JDK ${JDK_VERSION}..."
    sdk install java "${JDK_VERSION}" || die "JDK install failed"
    sdk default java "${JDK_VERSION}"
}

ensure_gradle() {
    if command -v gradle >/dev/null 2>&1; then
        local ver
        ver="$(gradle --version | awk '/^Gradle /{print $2; exit}')"
        say "Gradle found: ${ver}"
        return
    fi
    ensure_sdkman
    say "Installing Gradle ${GRADLE_VERSION}..."
    sdk install gradle "${GRADLE_VERSION}" || die "Gradle install failed"
    sdk default gradle "${GRADLE_VERSION}"
}

generate_wrapper() {
    cd "${PLUGIN_DIR}"
    if [[ -x "./gradlew" && -f "./gradle/wrapper/gradle-wrapper.jar" ]]; then
        say "gradlew already present — skipping regeneration."
        return
    fi
    say "Generating Gradle wrapper (gradle-${GRADLE_VERSION})..."
    gradle wrapper --gradle-version "${GRADLE_VERSION}" --distribution-type bin
}

build_plugin() {
    cd "${PLUGIN_DIR}"
    say "Running shadowJar..."
    ./gradlew shadowJar
    local jar
    jar="$(find "${PLUGIN_DIR}/build/libs" -maxdepth 1 -name '*-all.jar' | head -n1)"
    [[ -n "${jar}" ]] || die "No JAR produced under build/libs."
    say "Build complete → ${jar}"
    printf '\n\033[1;32mJAR: %s\033[0m\n' "${jar}"
    printf 'Morpheus UI: Administration → Integrations → Plugins → CHOOSE FILE to upload.\n'
}

main() {
    say "Plugin directory: ${PLUGIN_DIR}"
    ensure_java
    ensure_gradle
    generate_wrapper
    if [[ "${1:-}" == "--build" ]]; then
        build_plugin
    else
        say "Install complete. To build: ./gradlew shadowJar  (or: $0 --build)"
    fi
}

main "$@"
