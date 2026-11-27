#!/usr/bin/env bash
# Remove MaxiEMS service integration while retaining data and release history.
set -euo pipefail

usage() {
	printf 'Usage: %s local\n' "${0##*/}" >&2
	exit 64
}

[[ $# == 1 && $1 == local ]] || usage
[[ ${EUID:-$(id -u)} == 0 ]] || { echo 'Run as root (use sudo).' >&2; exit 1; }

edge_unit=/etc/systemd/system/maxiems-edge.service
gpio_unit=/etc/systemd/system/maxiems-gpio-mode.service
kiosk_unit=/etc/systemd/system/maxiems-kiosk.service
getty_dropin=/etc/systemd/system/getty@tty1.service.d/90-maxiems-kiosk-autologin.conf
profile_launcher=/etc/profile.d/90-maxiems-kiosk-sway.sh
sway_include=/home/admin/.config/sway/config.d/maxiems-kiosk.conf
sway_config=/home/admin/.config/sway/config
nginx_site=/etc/nginx/sites-available/maxiems
nginx_link=/etc/nginx/sites-enabled/maxiems
current=/opt/maxiems/current
journal_config=/etc/systemd/journald@maxiems-edge.conf.d/60-maxiems-limits.conf
local_bootstrap_helper=/usr/local/libexec/maxiems-local-bootstrap-helper

refuse() { printf 'Refusing to remove unknown MaxiEMS asset: %s\n' "$1" >&2; exit 65; }
regular_or_absent() {
	[[ ! -e $1 && ! -L $1 ]] || [[ -f $1 && ! -L $1 ]] || refuse "$1"
}
known_file() {
	local path=$1 marker=$2
	regular_or_absent "$path"
	[[ ! -e $path ]] || grep -Fq -- "$marker" "$path" || refuse "$path"
}

# Local bootstrap normally removes its own helper on EXIT. Interrupted installers
# can leave it behind; install.sh deliberately refuses any existing helper.
# Never remove a custom file merely because it uses the same name. The digest
# recognizes the v0.0.44 helper when this patched uninstaller is copied alone;
# a byte-identical sibling supports subsequent verified release packages.
known_local_bootstrap_helper() {
	local sibling digest
	regular_or_absent "$local_bootstrap_helper"
	[[ -e $local_bootstrap_helper ]] || return 0
	[[ $(stat -c %u -- "$local_bootstrap_helper") == 0 ]] || refuse "$local_bootstrap_helper"
	local mode
	mode=$(stat -c %a -- "$local_bootstrap_helper")
	(( (8#$mode & 8#022) == 0 )) || refuse "$local_bootstrap_helper"
	sibling="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)/maxiems-local-bootstrap-helper"
	if [[ -f $sibling && ! -L $sibling ]] && cmp -s -- "$local_bootstrap_helper" "$sibling"; then
		return 0
	fi
	digest=$(sha256sum -- "$local_bootstrap_helper")
	[[ ${digest%% *} == f9aadcfbeea837035ad08df822a07f53b4acea7c887a171aba0b96008393cac3 ]] \
		|| refuse "$local_bootstrap_helper"
}

# Do not run install/deploy and uninstall together. Older installers have no
# shared lifecycle lock; this preflight detects an already-running deployment.
processes=$(ps -eo args=) || refuse 'deployment process inspection failed'
if awk '
{
	for (i = 1; i <= NF; i++) {
		n = split($i, parts, "/"); name = parts[n]
		if (name == "maxiems-local-bootstrap-helper" ||
			((name == "maxiems-deployer" || name == "maxiems-deployer-arm64") && $(i + 1) == "deploy")) found = 1
	}
}
END { exit !found }
' <<< "$processes"; then
	printf 'Refusing uninstall while a MaxiEMS deployment is running. Wait for it to finish.\n' >&2
	exit 65
fi

# Complete every ownership check before stopping services or removing files.
known_local_bootstrap_helper
known_file "$edge_unit" 'Description=MAXiEMS OpenEMS Edge'
[[ ! -e $edge_unit ]] || grep -Fq -- '-jar /opt/maxiems/current/edge/openems.jar' "$edge_unit" || refuse "$edge_unit"
known_file "$gpio_unit" 'Description=Restore MAXiEMS GPIO alarm or UART3 mode'
known_file "$kiosk_unit" 'Description=MAXiEMS BMS Chromium kiosk'
[[ ! -e $kiosk_unit ]] || grep -Fq -- 'ExecStart=/usr/bin/python3 /opt/maxiems/current/remote/usr/local/libexec/maxiems-kiosk-supervisor' "$kiosk_unit" || refuse "$kiosk_unit"
known_file "$getty_dropin" '# Managed by MAXiEMS BMS kiosk.'
known_file "$profile_launcher" '# Managed by MAXiEMS BMS kiosk.'
known_file "$nginx_site" 'root /opt/maxiems/current/ui;'
known_file /etc/sudoers.d/maxiems-deployer 'Cmnd_Alias MAXIEMS_DEPLOY'
known_file "$journal_config" 'SystemMaxUse='
if [[ -e $nginx_link || -L $nginx_link ]]; then
	[[ -L $nginx_link && $(readlink -- "$nginx_link") == "$nginx_site" ]] || refuse "$nginx_link"
fi
if [[ -e $current || -L $current ]]; then
	[[ -L $current && $(readlink -- "$current") == /opt/maxiems/releases/* ]] || refuse "$current"
fi
if [[ -e $sway_include || -L $sway_include ]]; then
	regular_or_absent "$sway_include"
	grep -Fqx '# MAXiEMS BMS kiosk: the system service discovers this Sway session safely.' "$sway_include" || refuse "$sway_include"
	grep -Fq 'maxiems-keyboard-controller' "$sway_include" || refuse "$sway_include"
	while IFS= read -r line || [[ -n $line ]]; do
		case "$line" in
			'# MAXiEMS BMS kiosk: the system service discovers this Sway session safely.'|\
			'output * bg /opt/maxiems/current/remote/usr/share/maxiems/logoAT_1280x800.png fit #ffffff'|\
			'output * bg /opt/maxiems/kiosk-autostart/current/remote/usr/share/maxiems/logoAT_1280x800.png fit #ffffff'|\
			''|'output * dpms on'|'output DSI-1 transform 270'|'input type:touch {'|'}'|\
			"exec /usr/bin/env sh -c '[ ! -x /opt/maxiems/current/helpers/maxiems-keyboard-gesture ] || exec /opt/maxiems/current/helpers/maxiems-keyboard-gesture'"|\
			"exec /usr/bin/env sh -c '[ ! -x /opt/maxiems/current/helpers/maxiems-keyboard-controller ] || exec /opt/maxiems/current/helpers/maxiems-keyboard-controller'") ;;
			*) [[ $line =~ ^[[:space:]]*calibration_matrix[[:space:]]+0[[:space:]]+-1[[:space:]]+1[[:space:]]+1[[:space:]]+0[[:space:]]+0[[:space:]]*$ ]] || refuse "$sway_include" ;;
		esac
	done < "$sway_include"
fi
regular_or_absent "$sway_config"
helpers=(
	"$local_bootstrap_helper"
	/usr/local/libexec/maxiems-helper-common
	/usr/local/libexec/maxiems-deploy-helper
	/usr/local/libexec/maxiems-deploy-ops
	/usr/local/libexec/maxiems-prerequisite-ops
	/usr/local/libexec/maxiems-runtime-config-ops
	/usr/local/libexec/maxiems-kiosk-ops
	/usr/local/libexec/maxiems-edge-healthcheck
	/usr/local/libexec/maxiems-network-ops
	/usr/local/libexec/maxiems-bms-setup
	/usr/local/sbin/maxiems-network-helper
	/usr/local/sbin/maxiems-time-helper
	/usr/local/sbin/maxiems-journal-helper
	/usr/local/sbin/maxiems-system-helper
	/usr/local/sbin/maxiems-wifi
	/usr/local/sbin/maxiems-netcfg
	/usr/local/sbin/maxiems-gpio
	/usr/local/sbin/maxiems-keyboard
)
for path in "${helpers[@]}"; do
	regular_or_absent "$path"
done

# Validate the remaining Nginx configuration before changing systemd assets.
nginx_backup=$(mktemp -d)
cleanup_nginx_backup() { rm -rf -- "$nginx_backup"; }
trap cleanup_nginx_backup EXIT
if [[ -f $nginx_site ]]; then cp -p -- "$nginx_site" "$nginx_backup/site"; fi
if [[ -L $nginx_link ]]; then readlink -- "$nginx_link" > "$nginx_backup/link"; fi
rm -f -- "$nginx_link" "$nginx_site"
if command -v nginx >/dev/null 2>&1; then
	if ! nginx -t || { systemctl is-active --quiet nginx.service && ! systemctl reload nginx.service; }; then
		[[ ! -f $nginx_backup/site ]] || cp -p -- "$nginx_backup/site" "$nginx_site"
		[[ ! -f $nginx_backup/link ]] || ln -s -- "$(<"$nginx_backup/link")" "$nginx_link"
		if systemctl is-active --quiet nginx.service; then systemctl reload nginx.service || true; fi
		refuse "$nginx_site (Nginx validation failed; site restored)"
	fi
fi

units=()
[[ ! -f $kiosk_unit ]] || units+=(maxiems-kiosk.service)
[[ ! -f $edge_unit ]] || units+=(maxiems-edge.service)
[[ ! -f $gpio_unit ]] || units+=(maxiems-gpio-mode.service)
if (( ${#units[@]} )); then systemctl disable --now "${units[@]}"; fi
rm -f -- "$kiosk_unit" "$edge_unit" "$gpio_unit" "$getty_dropin" "$profile_launcher"
/usr/bin/systemctl stop systemd-journald@maxiems-edge.service >/dev/null 2>&1 || true
rm -f -- "$journal_config"
rmdir --ignore-fail-on-non-empty -- "$(dirname "$journal_config")" 2>/dev/null || true

if [[ -e $sway_include ]]; then
	rm -f -- "$sway_include"
fi
if [[ -f $sway_config ]]; then
	python3 - "$sway_config" <<'PY'
import pathlib
import sys

path = pathlib.Path(sys.argv[1])
managed_line = 'include ~/.config/sway/config.d/maxiems-kiosk.conf'
lines = path.read_text(encoding='utf-8').splitlines(keepends=True)
remaining = [line for line in lines if line.strip() != managed_line]
if remaining != lines:
    path.write_text(''.join(remaining), encoding='utf-8')
PY
fi

# Keep operator packages, user accounts, passwords, PostgreSQL, ConfigAdmin,
# measurements, logs, UI files, and /opt/maxiems/releases for recovery.
# Retain /etc/sway/maxiems-base.conf: the retained personal Sway config may
# include these sanitized stock defaults after kiosk integration is removed.
rm -f -- /etc/sudoers.d/maxiems-deployer
for path in "${helpers[@]}"; do
	rm -f -- "$path"
done

if [[ -L $current ]]; then rm -- "$current"; fi
systemctl daemon-reload
trap - EXIT
cleanup_nginx_backup
echo 'Removed MaxiEMS services, managed kiosk integration, Nginx site, and helpers. Retained data, configuration, UI, logs, packages, and releases.'
