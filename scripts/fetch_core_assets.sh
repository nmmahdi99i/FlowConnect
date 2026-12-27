#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LIBS_DIR="$ROOT_DIR/app/libs"
ASSETS_DIR="$ROOT_DIR/app/src/main/assets"

mkdir -p "$LIBS_DIR" "$ASSETS_DIR"

LIBV2RAY_VERSION="${LIBV2RAY_VERSION:-v26.12.22}"

echo "==> [1/3] Fetching pinned AndroidLibXrayLite ${LIBV2RAY_VERSION} (libv2ray.aar)..."
if [ ! -f "$LIBS_DIR/libv2ray.aar" ]; then
  AAR_URL="https://github.com/2dust/AndroidLibXrayLite/releases/download/${LIBV2RAY_VERSION}/libv2ray.aar"
  echo "Downloading $AAR_URL ..."
  if [ -n "${GITHUB_TOKEN:-}" ]; then
    curl -fSL --retry 3 -H "Authorization: Bearer $GITHUB_TOKEN" -o "$LIBS_DIR/libv2ray.aar" "$AAR_URL"
  else
    curl -fSL --retry 3 -o "$LIBS_DIR/libv2ray.aar" "$AAR_URL"
  fi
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
