#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 1 ]]; then
    echo "Usage: bash build.sh OUTPUT_BINARY" >&2
    exit 2
fi

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
protocols="$here/../../../wvkbd-bms-1/proto"
tmp=$(mktemp -d)
trap 'rm -rf -- "$tmp"' EXIT

scanner=${WAYLAND_SCANNER:-wayland-scanner}
"$scanner" client-header "$protocols/wlr-layer-shell-unstable-v1.xml" "$tmp/wlr-layer-shell-client.h"
"$scanner" private-code "$protocols/wlr-layer-shell-unstable-v1.xml" "$tmp/wlr-layer-shell.c"
"$scanner" private-code "$protocols/xdg-shell.xml" "$tmp/xdg-shell.c"

# Word-split compiler flags, never paths supplied as positional arguments.
read -r -a cflags <<< "${WAYLAND_CFLAGS-$(pkg-config --cflags wayland-client)}"
read -r -a libs <<< "${WAYLAND_LIBS-$(pkg-config --libs wayland-client)}"
"${CC:-cc}" -std=c11 -O2 -Wall -Wextra -Werror -I"$tmp" "${cflags[@]}" \
    "$here/edge-swipe.c" "$tmp/wlr-layer-shell.c" "$tmp/xdg-shell.c" \
    "${libs[@]}" -o "$1"
