#!/usr/bin/env bash
set -euo pipefail
if [[ $# -lt 1 || $# -gt 2 || ( $# == 2 && "$2" != '--cli-only' ) ]]; then
    echo 'Usage: verify-linux-release.sh RELEASE_DIRECTORY [--cli-only]' >&2
    exit 64
fi
release=$1
mode=${2:-full-release}
cd -- "$release"
[[ -f SHA256SUMS && -x maxiems-deployer ]] \
    || { echo 'Missing release executable or checksums.' >&2; exit 2; }
if [[ "$mode" == full-release ]]; then
    [[ -f install.sh && ! -L install.sh && -x install.sh \
        && -f uninstall.sh && ! -L uninstall.sh && -x uninstall.sh \
        && -f maxiems-local-bootstrap-helper && ! -L maxiems-local-bootstrap-helper \
        && -x maxiems-local-bootstrap-helper ]] \
        || { echo 'Missing local installer assets.' >&2; exit 2; }
fi
# This one file is local editable operator input, never part of signed/hashed executable assets.
if [[ -e openems-management-password.txt || -L openems-management-password.txt ]]; then
    [[ -f openems-management-password.txt && ! -L openems-management-password.txt \
        && "$(stat -c %a openems-management-password.txt)" =~ ^(400|600)$ ]] \
        || { echo 'Management password file must be regular and private (chmod 600).' >&2; exit 2; }
    ! grep -Eq '[[:space:]][*]?([.]/)?openems-management-password[.]txt$' SHA256SUMS \
        || { echo 'Editable management password file must not be included in SHA256SUMS.' >&2; exit 2; }
fi
sha256sum --check --strict SHA256SUMS
if [[ -f payload.zip.manifest.json ]]; then
    metadata_file=release.txt
    [[ ! -f build-info.txt ]] || metadata_file=build-info.txt
    if jq -e '.releaseVersion != null' payload.zip.manifest.json >/dev/null; then
        metadata_file=build-info.txt
        [[ -f release.txt && ! -L release.txt ]] || { echo 'Missing cumulative release.txt.' >&2; exit 2; }
        cmp --silent release.txt <(unzip -p payload.zip release.txt) \
            || { echo 'release.txt does not match payload history.' >&2; exit 2; }
        version=$(jq -er '.releaseVersion' payload.zip.manifest.json)
        [[ "$version" =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]] \
            && grep -Eq "^${version//./\\.} - [0-9]{4}-[0-9]{2}-[0-9]{2}$" release.txt \
            || { echo 'Invalid release version/history.' >&2; exit 2; }
        cmp --silent <(jq -S '{releaseVersion, releaseId, buildTimestampUtc, gitRevision, payloadHash}' payload.zip.manifest.json) \
            <(unzip -p payload.zip manifest.json | jq -S '{releaseVersion, releaseId, buildTimestampUtc, gitRevision, payloadHash}') \
            || { echo 'Payload manifest identity mismatch.' >&2; exit 2; }
    fi
    [[ -f "$metadata_file" && ! -L "$metadata_file" ]] || { echo 'Missing build metadata.' >&2; exit 2; }
    cmp --silent "$metadata_file" <(jq -r '"releaseId=\(.releaseId)\nbuildTimestampUtc=\(.buildTimestampUtc)\ngitRevision=\(.gitRevision)\npayloadHash=\(.payloadHash)"' payload.zip.manifest.json) \
        || { echo 'Build metadata does not match payload manifest.' >&2; exit 2; }
fi
# Empty runtime location proves the self-contained executable does not use a system SDK/runtime.
DOTNET_ROOT=/nonexistent DOTNET_ROOT_X64=/nonexistent DOTNET_MULTILEVEL_LOOKUP=0 ./maxiems-deployer --help
if [[ "$mode" == full-release ]]; then
    DOTNET_ROOT=/nonexistent DOTNET_ROOT_X64=/nonexistent DOTNET_MULTILEVEL_LOOKUP=0 \
        ./maxiems-deployer verify-payload ./payload.zip
fi
