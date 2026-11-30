#!/usr/bin/env bash
# Fetch a pinned ShellCheck release into .tools/shellcheck (gitignored) and verify its SHA-256.
# Used by CI and for local runs so shellcheck results are reproducible across machines (refs #308).
set -euo pipefail

VERSION="0.10.0"
SHA256="6c881ab0698e4e6ea235245f22832860544f17ba386442fe7e9d629f8cbedf87"  # tarball: shellcheck-v0.10.0.linux.x86_64.tar.xz
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/.tools"
TARBALL="shellcheck-v${VERSION}.linux.x86_64.tar.xz"

if [[ -x "$DEST/shellcheck" ]] && "$DEST/shellcheck" --version 2>/dev/null | grep -q "version: ${VERSION}"; then
  echo "shellcheck ${VERSION} already in ${DEST}"
  exit 0
fi

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
curl -fsSL -o "$work/$TARBALL" \
  "https://github.com/koalaman/shellcheck/releases/download/v${VERSION}/${TARBALL}"
echo "${SHA256}  $work/$TARBALL" | sha256sum -c -
tar -xJf "$work/$TARBALL" -C "$work" "shellcheck-v${VERSION}/shellcheck"
mkdir -p "$DEST"
install -m 0755 "$work/shellcheck-v${VERSION}/shellcheck" "$DEST/shellcheck"
"$DEST/shellcheck" --version
