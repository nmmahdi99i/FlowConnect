#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIBS_DIR="$ROOT_DIR/app/libs"
ASSETS_DIR="$ROOT_DIR/app/src/main/assets"

mkdir -p "$LIBS_DIR" "$ASSETS_DIR"

echo "==> [1/3] Fetching latest AndroidLibXrayLite (libv2ray.aar)..."
if [ ! -f "$LIBS_DIR/libv2ray.aar" ]; then
  if [ -n "${GITHUB_TOKEN:-}" ]; then
    AAR_JSON=$(curl -fsSL -H "Authorization: Bearer $GITHUB_TOKEN" "https://api.github.com/repos/2dust/AndroidLibXrayLite/releases/latest")
  else
    AAR_JSON=$(curl -fsSL "https://api.github.com/repos/2dust/AndroidLibXrayLite/releases/latest")
  fi
  AAR_URL=$(printf '%s\n' "$AAR_JSON" \
    | grep -Eo '"browser_download_url":[[:space:]]*"[^"]*libv2ray\.aar"' \
    | head -n 1 \
    | sed -E 's/.*"([^"]+)"/\1/')

  if [ -z "$AAR_URL" ]; then
    echo "ERROR: Could not resolve libv2ray.aar download URL from 2dust/AndroidLibXrayLite" >&2
    exit 1
  fi

  echo "Downloading $AAR_URL ..."
  curl -fSL --retry 3 -o "$LIBS_DIR/libv2ray.aar" "$AAR_URL"
else
  echo "libv2ray.aar already exists, skipping."
fi

echo "==> [2/3] Fetching Iran-optimized geoip.dat..."
if [ ! -f "$ASSETS_DIR/geoip.dat" ]; then
  curl -fSL --retry 3 \
    -o "$ASSETS_DIR/geoip.dat" \
    "https://github.com/chocolate4u/Iran-v2ray-rules/releases/latest/download/geoip.dat"
else
  echo "geoip.dat already exists, skipping."
fi

echo "==> [3/3] Fetching Iran-optimized geosite.dat..."
if [ ! -f "$ASSETS_DIR/geosite.dat" ]; then
  curl -fSL --retry 3 \
    -o "$ASSETS_DIR/geosite.dat" \
    "https://github.com/chocolate4u/Iran-v2ray-rules/releases/latest/download/geosite.dat"
else
  echo "geosite.dat already exists, skipping."
fi

echo "==> Core assets ready:"
ls -lh "$LIBS_DIR/libv2ray.aar" "$ASSETS_DIR/geoip.dat" "$ASSETS_DIR/geosite.dat"
