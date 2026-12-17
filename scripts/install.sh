#!/usr/bin/env sh
# FlashFTC native CLI (flash + flashd) installer for Linux and macOS.
# Usage:
#   curl -fsSL https://raw.githubusercontent.com/chimbiwide/FlashFTC/main/scripts/install.sh | sh
# Optional env vars:
#   FLASHFTC_VERSION=v0.5.0          Install a specific release tag (default: latest)
#   FLASHFTC_INSTALL_DIR=~/.flashftc Target installation directory
#   FLASHFTC_BIN_DIR=~/.local/bin    Directory where the `flash` symlink is placed

set -eu

REPO="chimbiwide/FlashFTC"
INSTALL_DIR="${FLASHFTC_INSTALL_DIR:-$HOME/.flashftc}"
BIN_DIR="${FLASHFTC_BIN_DIR:-$HOME/.local/bin}"

fail() {
    printf "ERROR: %s\n" "$1" >&2
    exit 1
}

need_cmd() {
    command -v "$1" >/dev/null 2>&1 || fail "Required command not found: $1"
}

need_cmd curl
need_cmd tar
need_cmd uname

OS_RAW="$(uname -s)"
ARCH_RAW="$(uname -m)"

case "${OS_RAW}" in
    Linux)  OS="linux" ;;
    Darwin) OS="macos" ;;
    *)      fail "Unsupported operating system: ${OS_RAW}. Use scripts/install.ps1 on Windows." ;;
esac

case "${ARCH_RAW}" in
    x86_64|amd64)   ARCH="x86_64" ;;
    arm64|aarch64)
        if [ "${OS}" = "macos" ]; then
            ARCH="arm64"
        else
            ARCH="aarch64"
        fi
        ;;
    *) fail "Unsupported CPU architecture: ${ARCH_RAW}" ;;
esac

TARGET="${OS}-${ARCH}"

if [ -n "${FLASHFTC_VERSION:-}" ]; then
    TAG="${FLASHFTC_VERSION}"
    case "${TAG}" in
        v*) ;;
        *)  TAG="v${TAG}" ;;
    esac
else
    printf "Resolving latest FlashFTC release...\n"
    TAG="$(curl -fsSL "https://api.github.com/repos/${REPO}/releases/latest" \
        | sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' \
        | head -n 1)"
    [ -n "${TAG}" ] || fail "Could not determine latest release tag from GitHub. Set FLASHFTC_VERSION=v0.5.0 and retry."
fi

ARCHIVE="flashftc-${TAG}-${TARGET}.tar.gz"
BASE_URL="https://github.com/${REPO}/releases/download/${TAG}"
ARCHIVE_URL="${BASE_URL}/${ARCHIVE}"
SUMS_URL="${BASE_URL}/SHA256SUMS.txt"

TMP_DIR="$(mktemp -d)"
cleanup() {
    rm -rf "${TMP_DIR}"
}
trap cleanup EXIT INT TERM

printf "Downloading %s (%s)...\n" "${ARCHIVE}" "${TAG}"
curl -fL --progress-bar "${ARCHIVE_URL}" -o "${TMP_DIR}/${ARCHIVE}" \
    || fail "Failed to download ${ARCHIVE_URL}"

if curl -fsSL "${SUMS_URL}" -o "${TMP_DIR}/SHA256SUMS.txt" 2>/dev/null; then
    EXPECTED="$(awk -v file="${ARCHIVE}" '$2 == file || $2 == "*" file { print $1; exit }' "${TMP_DIR}/SHA256SUMS.txt")"
    if [ -n "${EXPECTED}" ]; then
        if command -v sha256sum >/dev/null 2>&1; then
            ACTUAL="$(sha256sum "${TMP_DIR}/${ARCHIVE}" | awk '{ print $1 }')"
        elif command -v shasum >/dev/null 2>&1; then
            ACTUAL="$(shasum -a 256 "${TMP_DIR}/${ARCHIVE}" | awk '{ print $1 }')"
        else
            ACTUAL=""
        fi
        if [ -n "${ACTUAL}" ]; then
            [ "${ACTUAL}" = "${EXPECTED}" ] || fail "SHA-256 checksum mismatch for ${ARCHIVE} (expected ${EXPECTED}, got ${ACTUAL})"
            printf "[OK] Verified SHA-256 checksum.\n"
        fi
    fi
fi

mkdir -p "${TMP_DIR}/extract"
tar -xzf "${TMP_DIR}/${ARCHIVE}" -C "${TMP_DIR}/extract"
[ -f "${TMP_DIR}/extract/flashftc/bin/flash" ] || fail "Unexpected archive layout in ${ARCHIVE}"

mkdir -p "${INSTALL_DIR}" "${BIN_DIR}"
if [ -x "${INSTALL_DIR}/bin/flash" ]; then
    "${INSTALL_DIR}/bin/flash" daemon stop >/dev/null 2>&1 || true
fi
rm -rf "${INSTALL_DIR}/bin" "${INSTALL_DIR}/lib"
cp -R "${TMP_DIR}/extract/flashftc/bin" "${INSTALL_DIR}/bin"
cp -R "${TMP_DIR}/extract/flashftc/lib" "${INSTALL_DIR}/lib"
[ -f "${TMP_DIR}/extract/flashftc/LICENSE" ] && cp "${TMP_DIR}/extract/flashftc/LICENSE" "${INSTALL_DIR}/LICENSE"
chmod +x "${INSTALL_DIR}/bin/flash" "${INSTALL_DIR}/bin/flashd"

ln -sf "${INSTALL_DIR}/bin/flash" "${BIN_DIR}/flash"

printf "\n[OK] Installed FlashFTC %s to %s\n" "${TAG}" "${INSTALL_DIR}"
printf "     Symlinked: %s/flash -> %s/bin/flash\n" "${BIN_DIR}" "${INSTALL_DIR}"

case ":${PATH}:" in
    *":${BIN_DIR}:"*)
        printf "     Ready: run 'flash doctor' inside your FTC project.\n"
        ;;
    *)
        printf "\nAdd %s to your PATH (for example in ~/.bashrc or ~/.zshrc):\n" "${BIN_DIR}"
        printf "  export PATH=\"%s:\$PATH\"\n" "${BIN_DIR}"
        ;;
esac
