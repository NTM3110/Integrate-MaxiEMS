#!/usr/bin/env bash
# Package the kiosk assets from a verified full release without an Edge/UI payload.
set -euo pipefail

if [[ $# != 2 ]]; then
    echo "Usage: $0 FULL_RELEASE_DIRECTORY NEW_OUTPUT_DIRECTORY" >&2
    exit 64
fi

source_release=$(realpath -- "$1")
output=$(realpath -m -- "$2")
[[ -d "$source_release" && -f "$source_release/payload.zip" ]] || {
    echo 'Full release and payload.zip are required.' >&2; exit 65;
}
[[ ! -e "$output" ]] || { echo 'Output directory already exists.' >&2; exit 65; }

(cd -- "$source_release" && sha256sum --check --strict SHA256SUMS >/dev/null)
source_metadata="$source_release/build-info.txt"
[[ -f "$source_metadata" ]] || source_metadata="$source_release/release.txt"
source_id=$(sed -n 's/^releaseId=//p' "$source_metadata")
[[ "$source_id" =~ ^[0-9]{14}-[0-9a-f]{12}$ ]] || {
    echo 'Invalid source release ID.' >&2; exit 65;
}

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
mkdir -p -- "$output/assets"
entries=(
    remote/etc/systemd/system/maxiems-kiosk.service
    remote/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf
    remote/etc/profile.d/90-maxiems-kiosk-sway.sh
    remote/etc/sway/maxiems-kiosk.conf
    remote/usr/local/libexec/maxiems-kiosk-supervisor
    remote/usr/local/libexec/maxiems-kiosk-ops
    remote/usr/local/libexec/maxiems-helper-common
)
for entry in "${entries[@]}"; do
    mkdir -p -- "$output/assets/$(dirname -- "$entry")"
    unzip -p "$source_release/payload.zip" "$entry" > "$output/assets/$entry"
    [[ -s "$output/assets/$entry" ]] || {
        echo "Missing kiosk asset in full release: $entry" >&2; exit 65;
    }
done
# Older full releases have no wallpaper. Only require/extract it when their
# verified Sway include references it, then bind it to the standalone release.
mkdir -p "$output/assets/legacy"
install -m 0644 "$output/assets/remote/etc/sway/maxiems-kiosk.conf" \
    "$output/assets/legacy/maxiems-source-sway.conf"
if grep -Fq 'logoAT_1280x800.png' "$output/assets/remote/etc/sway/maxiems-kiosk.conf"; then
    wallpaper='remote/usr/share/maxiems/logoAT_1280x800.png'
    mkdir -p "$output/assets/$(dirname -- "$wallpaper")"
    unzip -p "$source_release/payload.zip" "$wallpaper" > "$output/assets/$wallpaper"
    [[ -s "$output/assets/$wallpaper" ]] || { echo 'Full release is missing its Sway wallpaper.' >&2; exit 65; }
    sed '/^output \* bg .*logoAT_1280x800[.]png /d' "$output/assets/legacy/maxiems-source-sway.conf" \
        > "$output/assets/legacy/maxiems-sway-before-background.conf"
    sed -i 's|/opt/maxiems/current/remote/usr/share/maxiems/|/opt/maxiems/kiosk-autostart/current/remote/usr/share/maxiems/|g' \
        "$output/assets/remote/etc/sway/maxiems-kiosk.conf"
fi
# Accept the exact previous full and standalone includes, which had no
# gesture launcher and differed only in the managed wallpaper path.
gesture_launch="exec /usr/bin/env sh -c '[ ! -x /opt/maxiems/current/helpers/maxiems-keyboard-gesture ] || exec /opt/maxiems/current/helpers/maxiems-keyboard-gesture'"
if grep -Fqx -- "$gesture_launch" "$output/assets/legacy/maxiems-source-sway.conf"; then
    grep -Fvx -- "$gesture_launch" "$output/assets/legacy/maxiems-source-sway.conf" \
        > "$output/assets/legacy/maxiems-full-sway-before-gesture.conf"
    grep -Fvx -- "$gesture_launch" "$output/assets/remote/etc/sway/maxiems-kiosk.conf" \
        > "$output/assets/legacy/maxiems-kiosk-sway-before-gesture.conf"
fi
mkdir -p "$output/assets/legacy"
install -m 0644 \
    "$output/assets/remote/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf" \
    "$output/assets/legacy/90-maxiems-kiosk-autologin.conf"
# Preserve the full release's profile script as an accepted upgrade input.
install -m 0644 "$output/assets/remote/etc/profile.d/90-maxiems-kiosk-sway.sh" \
    "$output/assets/legacy/90-maxiems-kiosk-sway.sh"
# Keep the full release's unit, but ship the current kiosk supervisor with
# its local waiting page and manual Reload button.
install -m 0755 "$here/remote/usr/local/libexec/maxiems-kiosk-supervisor" \
    "$output/assets/remote/usr/local/libexec/maxiems-kiosk-supervisor"
install -m 0755 "$here/remote/usr/local/libexec/maxiems-helper-common" \
    "$output/assets/remote/usr/local/libexec/maxiems-helper-common"
install -m 0644 "$here/remote/etc/profile.d/90-maxiems-kiosk-sway.sh" \
    "$output/assets/remote/etc/profile.d/90-maxiems-kiosk-sway.sh"
install -m 0644 \
    "$here/remote/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf" \
    "$output/assets/remote/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf"
install -m 0644 "$here/../../../maxicom-bms-svelte/static/MAXiCom_Logo.png" \
    "$output/assets/remote/usr/local/libexec/maxiems-logo.png"
legacy_sway="$here/kiosk-only/legacy-sway.conf"
[[ -f "$legacy_sway" ]] || { echo 'v0.0.21 Sway reference is missing.' >&2; exit 65; }
mkdir -p "$output/assets/legacy"
install -m 0644 "$legacy_sway" "$output/assets/legacy/maxiems-sway-kiosk.conf"
install -m 0644 "$here/kiosk-only/legacy-selector.sh" \
    "$output/assets/legacy/maxiems-kiosk-supervisor-selector"

install -m 0755 "$here/kiosk-only/install.sh" "$output/install.sh"
install -m 0755 "$here/kiosk-only/supervisor-selector.sh" "$output/supervisor-selector.sh"
install -m 0644 "$here/kiosk-only/README.md" "$output/README.md"
content_hash=$(cd -- "$output" && find assets install.sh supervisor-selector.sh README.md -type f -print0 |
    sort -z | xargs -0 sha256sum | sha256sum | cut -c1-12)
release_id="$(date -u +%Y%m%d%H%M%S)-$content_hash"
printf 'releaseId=%s\nsourceFullReleaseId=%s\nbuildTimestampUtc=%s\n' \
    "$release_id" "$source_id" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$output/release.txt"
(cd -- "$output" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum) \
    > "$output/SHA256SUMS"
(cd -- "$output" && sha256sum --check --strict SHA256SUMS)
printf 'Kiosk-only release ready: %s\n' "$output"
