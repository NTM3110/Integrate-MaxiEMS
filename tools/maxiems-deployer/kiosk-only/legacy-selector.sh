#!/usr/bin/env bash
set -euo pipefail

full=/opt/maxiems/current/remote/usr/local/libexec/maxiems-kiosk-supervisor
standalone=/opt/maxiems/kiosk-autostart/current/remote/usr/local/libexec/maxiems-kiosk-supervisor
if [[ -f "$full" && ! -L "$full" ]]; then
    exec /usr/bin/python3 "$full"
fi
exec /usr/bin/python3 "$standalone"
