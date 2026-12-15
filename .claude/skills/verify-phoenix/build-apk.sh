#!/usr/bin/env bash
# Build records only digests. A later check can detect removed inputs as well as edits.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
apk=androidApp/build/outputs/apk/debug/androidApp-debug.apk
receipt=androidApp/build/verify-phoenix.sha256

fingerprint() {
    {
        git ls-files -z --cached --others --exclude-standard -- shared androidApp third_party gradle gradle.properties '*.gradle.kts' |
            while IFS= read -r -d '' file; do
                if [[ -f "$file" ]]; then printf '%s\0' "$file"; fi
            done
        if [[ -f local.properties ]]; then printf 'local.properties\0'; fi
    } | sort -zu | xargs -0 -r sha256sum | sha256sum
    for key in SUPABASE_{URL,ANON_KEY} ROUTINE_FEED_{REPO,PATH,TOKEN} FITNESS_HUB_{HOST,TOKEN}; do
        printf '%s\0' "${!key-}"
    done | sha256sum
}

if [[ ${1:-} == --check ]]; then
    [[ -f $receipt && -f $apk ]] || exit 1
    inputs=$(fingerprint)
    current=$(printf '%s\n' "$inputs"; sha256sum "$apk")
    [[ $current == "$(cat "$receipt")" ]]
    exit
fi

before=$(fingerprint)
./gradlew -Pskip.supabase.check=true :androidApp:assembleDebug
[[ $before == "$(fingerprint)" ]] || { echo "Inputs changed during the build. Rebuild." >&2; exit 1; }
{ printf '%s\n' "$before"; sha256sum "$apk"; } > "$receipt"
