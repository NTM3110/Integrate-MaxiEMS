#!/usr/bin/env bash
set -euo pipefail

full=/opt/maxiems/current/remote/usr/local/libexec/maxiems-kiosk-supervisor
standalone=/opt/maxiems/kiosk-autostart/current/remote/usr/local/libexec/maxiems-kiosk-supervisor
if [[ -f "$standalone" && ! -L "$standalone" ]]; then
    exec /usr/bin/python3 "$standalone"
fi
exec /usr/bin/python3 "$full"
