#!/usr/bin/env bash
set -euo pipefail

usage() {
    echo "Usage: $0 [--verify-package]" >&2
    exit 64
}
[[ $# == 0 || ( $# == 1 && "$1" == '--verify-package' ) ]] || usage
release=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)
[[ -f "$release/SHA256SUMS" && ! -L "$release/SHA256SUMS" ]] || {
    echo 'Missing safe SHA256SUMS.' >&2; exit 65;
}
(cd -- "$release" && sha256sum --check --strict SHA256SUMS)
[[ $# == 0 ]] || exit 0
[[ $(id -u) == 0 ]] || { echo 'Run install.sh with sudo.' >&2; exit 64; }
[[ -f /etc/os-release ]] || { echo 'Ubuntu 24.04 is required.' >&2; exit 65; }
# shellcheck source=/dev/null
source /etc/os-release
[[ "${ID:-}" == ubuntu && "${VERSION_ID:-}" == 24.04 && \
    "$(dpkg --print-architecture)" == arm64 ]] || {
    echo 'This kiosk release targets Ubuntu 24.04 ARM64.' >&2; exit 65;
}
[[ ! -e /run/maxiems-deploy-transaction/id ]] || {
    echo 'A full MaxiEMS deployment is in progress; finish it first.' >&2; exit 65;
}

release_id=$(sed -n 's/^releaseId=//p' "$release/release.txt")
[[ "$release_id" =~ ^[0-9]{14}-[0-9a-f]{12}$ ]] || {
    echo 'Invalid kiosk release ID.' >&2; exit 65;
}
asset="$release/assets/remote"
if grep -Fq 'logoAT_1280x800.png' "$asset/etc/sway/maxiems-kiosk.conf"; then
    [[ -f "$asset/usr/share/maxiems/logoAT_1280x800.png" ]] || {
        echo 'Sway wallpaper is missing from this kiosk package.' >&2; exit 66;
    }
fi
unit=/etc/systemd/system/maxiems-kiosk.service
dropin=/etc/systemd/system/maxiems-kiosk.service.d/90-maxiems-standalone.conf
sway_include=/home/admin/.config/sway/config.d/maxiems-kiosk.conf
sway_config=/home/admin/.config/sway/config
sway_defaults=/etc/sway/maxiems-base.conf
profile=/etc/profile.d/90-maxiems-kiosk-sway.sh
getty=/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf
selector=/usr/local/libexec/maxiems-kiosk-supervisor-selector
standalone_root=/opt/maxiems/kiosk-autostart
dropin_text=$'# Managed by MAXiEMS kiosk-only release.\n[Service]\nExecStart=\nExecStart=/usr/local/libexec/maxiems-kiosk-supervisor-selector'

safe_file_or_absent() {
    [[ ! -L "$1" && ( ! -e "$1" || -f "$1" ) ]] || {
        echo "Unsafe kiosk file: $1" >&2; exit 65;
    }
}
safe_dir_or_absent() {
    [[ ! -L "$1" && ( ! -e "$1" || -d "$1" ) ]] || {
        echo "Unsafe kiosk directory: $1" >&2; exit 65;
    }
}
same_or_absent() {
    safe_file_or_absent "$1"
    [[ ! -e "$1" ]] || cmp -s -- "$2" "$1" || {
        echo "Existing kiosk file differs: $1" >&2; exit 65;
    }
}
is_known_kiosk_unit() {
    [[ -f "$unit" && ! -L "$unit" ]] || return 1
    grep -Fqx 'Description=MAXiEMS BMS Chromium kiosk' "$unit" && \
        grep -Fqx 'User=admin' "$unit" && \
        grep -Fqx 'Group=admin' "$unit" && \
        grep -Fqx 'WantedBy=multi-user.target' "$unit" && \
        ! grep -Fqx 'User=root' "$unit" && \
        { grep -Fqx \
            'ExecStart=/usr/bin/python3 /opt/maxiems/current/remote/usr/local/libexec/maxiems-kiosk-supervisor' \
            "$unit" || grep -Fqx \
            'ExecStart=/usr/local/libexec/maxiems-kiosk-supervisor-selector' "$unit"; }
}

[[ -d /home/admin && ! -L /home/admin && "$(stat -c %U /home/admin)" == admin ]] || {
    echo 'Expected /home/admin owned by admin.' >&2; exit 65;
}
admin_group=$(id -gn admin)
for path in /home/admin/.config /home/admin/.config/sway /home/admin/.config/sway/config.d \
    /etc/sway \
    /etc/systemd/system/getty@tty1.service.d /etc/systemd/system/maxiems-kiosk.service.d \
    /usr/local/libexec /opt/maxiems "$standalone_root" "$standalone_root/releases"; do
    safe_dir_or_absent "$path"
done
for path in "$unit" "$getty" "$profile" "$selector" "$sway_include" "$sway_config" "$sway_defaults" "$dropin"; do
    if [[ "$path" == "$unit" && -L "$path" && "$(readlink -- "$path")" == /dev/null ]]; then
        continue
    fi
    safe_file_or_absent "$path"
done
if [[ -e "$sway_defaults" ]]; then
    [[ "$(stat -c '%U:%G' "$sway_defaults")" == root:root ]] && \
        grep -Fqx '# Managed by MAXiEMS: stock Sway defaults without the packaged background.' "$sway_defaults" || {
        echo 'Unknown managed Sway defaults; refusing to replace them.' >&2; exit 65;
    }
fi
if [[ ! -L "$unit" ]]; then
    if [[ -e "$unit" ]] && ! cmp -s -- "$unit" "$asset/etc/systemd/system/maxiems-kiosk.service" && \
        ! is_known_kiosk_unit; then
        [[ "$(stat -c '%U:%G' "$unit")" == root:root ]] || {
            echo "Unknown kiosk system unit is not root-owned: $unit" >&2; exit 65
        }
        unit_needs_backup=true
    else
        unit_needs_backup=false
    fi
else
    unit_needs_backup=false
fi
for runtime_unit in /run/systemd/system/maxiems-kiosk.service; do
    [[ ! -L "$runtime_unit" || "$(readlink -- "$runtime_unit")" == /dev/null ]] || {
        echo "Unknown runtime kiosk unit link: $runtime_unit" >&2; exit 65
    }
done
if [[ -e "$getty" ]] && \
    ! cmp -s -- "$getty" "$asset/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf" && \
    ! cmp -s -- "$getty" "$release/assets/legacy/90-maxiems-kiosk-autologin.conf"; then
    echo "Unknown tty1 autologin override: $getty" >&2; exit 65
fi
if [[ -e "$profile" ]] && \
    ! cmp -s -- "$profile" "$asset/etc/profile.d/90-maxiems-kiosk-sway.sh" && \
    ! cmp -s -- "$profile" "$release/assets/legacy/90-maxiems-kiosk-sway.sh"; then
    echo "Unknown tty1 Sway launcher: $profile" >&2; exit 65
fi
if [[ -e "$selector" ]] && \
    ! cmp -s -- "$selector" "$release/supervisor-selector.sh" && \
    ! cmp -s -- "$selector" "$release/assets/legacy/maxiems-kiosk-supervisor-selector"; then
    echo "Unknown kiosk supervisor selector: $selector" >&2; exit 65
fi
if [[ -e "$dropin" && "$(<"$dropin")" != "$dropin_text" ]]; then
    echo "Unknown kiosk service override: $dropin" >&2; exit 65
fi
if [[ -e "$sway_include" ]] && \
    ! cmp -s "$sway_include" "$asset/etc/sway/maxiems-kiosk.conf" && \
    ! cmp -s "$sway_include" "$release/assets/legacy/maxiems-sway-kiosk.conf" && \
    ! cmp -s "$sway_include" "$release/assets/legacy/maxiems-source-sway.conf" && \
    ! cmp -s "$sway_include" "$release/assets/legacy/maxiems-full-sway-before-gesture.conf" && \
    ! cmp -s "$sway_include" "$release/assets/legacy/maxiems-kiosk-sway-before-gesture.conf" && \
    ! cmp -s "$sway_include" "$release/assets/legacy/maxiems-sway-before-background.conf"; then
    echo "Unknown Sway kiosk include: $sway_include" >&2; exit 65
fi
if [[ -e "$sway_config" ]] && grep -Eq '^[[:space:]]*exec([[:space:]]|_).*chromium' "$sway_config"; then
    echo 'Chromium launcher in main Sway config conflicts with managed kiosk.' >&2; exit 65
fi
safe_dir_or_absent "$standalone_root/releases/$release_id"
if [[ -e "$standalone_root/releases/$release_id" ]] && \
    ! diff -qr -- "$asset" "$standalone_root/releases/$release_id/remote" >/dev/null; then
    echo 'Existing standalone kiosk release differs from this package.' >&2; exit 65
fi
[[ ! -e "$standalone_root/current" || -L "$standalone_root/current" ]] || {
    echo 'Standalone kiosk current path is not a symlink.' >&2; exit 65;
}
[[ ! -L "$standalone_root/current" ]] || {
    target=$(readlink -- "$standalone_root/current")
    [[ "$target" == releases/* && "$target" != *..* ]] || {
        echo 'Unsafe standalone kiosk current symlink.' >&2; exit 65;
    }
}

# On Ubuntu 24.04 /usr/bin/chromium-browser can be only a snap launcher.
chromium_ready() {
    [[ -x /usr/bin/chromium ]] && return 0
    if [[ -x /snap/bin/chromium ]] && command -v snap >/dev/null 2>&1 && \
        snap list chromium >/dev/null 2>&1; then
        return 0
    fi
    [[ -x /usr/bin/chromium-browser ]] && ! command -v snap >/dev/null 2>&1
}
if ! chromium_ready; then
    echo 'Chromium is missing; installing chromium-browser.'
    apt-get update
    if ! DEBIAN_FRONTEND=noninteractive apt-get install -y chromium-browser; then
        echo 'APT could not complete Chromium installation; trying snap directly.' >&2
    fi
    if ! chromium_ready && command -v snap >/dev/null 2>&1; then
        snap install chromium
    fi
fi
chromium_ready || {
    echo 'Chromium is still unavailable after installation.' >&2; exit 66;
}
if [[ ! -x /usr/bin/sway ]] || { grep -Fq 'logoAT_1280x800.png' "$asset/etc/sway/maxiems-kiosk.conf" && [[ ! -x /usr/bin/swaybg ]]; }; then
    echo 'Sway/background renderer is missing; installing sway and swaybg.'
    apt-get update
    DEBIAN_FRONTEND=noninteractive apt-get install -y sway swaybg
fi
[[ -x /usr/bin/sway ]] || { echo 'Sway is still unavailable.' >&2; exit 66; }
if grep -Fq 'logoAT_1280x800.png' "$asset/etc/sway/maxiems-kiosk.conf"; then
    [[ -x /usr/bin/swaybg ]] || { echo 'swaybg is still unavailable.' >&2; exit 66; }
fi

install -d -m 0755 /opt/maxiems "$standalone_root" "$standalone_root/releases" \
    "$standalone_root/backups" \
    /etc/systemd/system/maxiems-kiosk.service.d \
    /etc/systemd/system/getty@tty1.service.d /usr/local/libexec
if [[ "$unit_needs_backup" == true ]]; then
    backup="$standalone_root/backups/maxiems-kiosk.service.before-$release_id"
    [[ ! -e "$backup" ]] || cmp -s -- "$unit" "$backup" || {
        echo "Existing kiosk service backup differs: $backup" >&2; exit 65
    }
    [[ -e "$backup" ]] || install -o root -g root -m 0644 "$unit" "$backup"
    echo "Backed up previous kiosk service to $backup"
fi
if [[ ! -e "$standalone_root/releases/$release_id" ]]; then
    install -d -m 0755 "$standalone_root/releases/$release_id/remote"
    cp -a -- "$asset/." "$standalone_root/releases/$release_id/remote/"
    chown -R root:root "$standalone_root/releases/$release_id"
fi
ln -sfn -- "releases/$release_id" "$standalone_root/current"
systemctl unmask maxiems-kiosk.service
install -m 0644 "$asset/etc/systemd/system/maxiems-kiosk.service" "$unit"
printf '%s\n' "$dropin_text" > "$dropin"
chmod 0644 "$dropin"
install -m 0755 "$release/supervisor-selector.sh" "$selector"
install -m 0644 "$asset/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf" "$getty"
install -m 0644 "$asset/etc/profile.d/90-maxiems-kiosk-sway.sh" "$profile"
install -d -o admin -g "$admin_group" -m 0700 /home/admin/.config \
    /home/admin/.config/sway /home/admin/.config/sway/config.d
install -d -o root -g root -m 0755 /etc/sway
# shellcheck source=/dev/null
source "$asset/usr/local/libexec/maxiems-helper-common"
configure_managed_sway_defaults "$sway_config" /etc/sway/config "$sway_defaults" "$admin_group"
install -o admin -g "$admin_group" -m 0644 "$asset/etc/sway/maxiems-kiosk.conf" "$sway_include"
if [[ ! -e "$sway_config" ]]; then
    printf 'include %s\ninclude ~/.config/sway/config.d/maxiems-kiosk.conf\n' "$sway_defaults" > "$sway_config"
    chown admin:"$admin_group" "$sway_config"
    chmod 0644 "$sway_config"
elif ! grep -Fqx 'include ~/.config/sway/config.d/maxiems-kiosk.conf' "$sway_config" && \
    ! grep -Eq '^[[:space:]]*include[[:space:]]+.*config\.d/\*' "$sway_config"; then
    printf '\ninclude ~/.config/sway/config.d/maxiems-kiosk.conf\n' >> "$sway_config"
fi
systemctl daemon-reload
systemd-analyze verify getty@tty1.service maxiems-kiosk.service
systemctl enable getty@tty1.service maxiems-kiosk.service
systemctl show --property=ExecStart --value getty@tty1.service | \
    grep -Fq -- '--autologin admin' || {
    echo 'Effective tty1 service does not contain --autologin admin.' >&2
    systemctl cat getty@tty1.service >&2
    exit 66
}
if systemctl is-active --quiet maxiems-kiosk.service; then
    systemctl restart maxiems-kiosk.service
else
    systemctl start maxiems-kiosk.service
fi
if ! who | awk '$2 == "tty1" { found=1 } END { exit found ? 0 : 1 }'; then
    systemctl restart getty@tty1.service
fi
systemctl is-enabled --quiet maxiems-kiosk.service
[[ "$(systemctl show --property=LoadState --value maxiems-kiosk.service)" == loaded ]] || {
    echo 'Kiosk service is still masked or not loaded.' >&2; exit 66
}
systemctl is-active --quiet maxiems-kiosk.service || {
    echo 'Kiosk service did not remain active.' >&2; exit 66
}
echo 'Kiosk autostart installed. If tty1 already has a Sway session, reboot or log out there to load its new configuration.'

if grep -Fq 'logoAT_1280x800.png' "$asset/etc/sway/maxiems-kiosk.conf"; then
    reload_managed_sway
fi
