#!/usr/bin/env bash
# Deploy the debug build of the app to a device.
#
# Usage: ./deploy.sh <target>[:wear|:android]
#
# Targets come from deploy-devices.yaml (gitignored, kept local): a list of
# entries with name and serial keys, plus an optional "app: wear" key that
# makes the entry deploy the watch app (apps/wear/) by default instead of
# the phone app (apps/android/). Add a device by adding an entry there;
# no script change needed. If the file is missing, the script creates it
# with commented examples. Run without arguments to list the known targets.
# The :wear and :android suffixes override the entry's default app for one
# run.
#
# Needs a full JDK (with jlink) for Gradle: set JAVA_HOME, or the script
# picks the first JDK under ~/.jdks. The Android SDK comes from
# local.properties (sdk.dir) or ANDROID_HOME. On Windows, run it from Git
# Bash or through deploy.bat.
set -euo pipefail

cd "$(dirname "$0")"

config="deploy-devices.yaml"
[[ -f "$config" ]] || {
  cat > "$config" <<'YAML'
# Devices the deploy script can target. This file is gitignored: serials
# stay local. Uncomment an example and fill in your device; add more devices
# as more entries. Then run: ./deploy.sh <name>
#
# The serial is the adb device id ("adb devices" lists it).
# The optional "app: wear" key makes the entry deploy the watch app
# (apps/wear/) by default instead of the phone app (apps/android/).

# - name: tablet
#   serial: ABC123DEF45
# - name: watch
#   serial: adb-XXXXXX-XXXXXX._adb-tls-connect._tcp
#   app: wear
# - name: phone
#   serial: XYZ987UVW65
YAML
  echo "created $config, but it has no devices yet: add your device there, then run this again" >&2
  exit 1
}

# Read the config: emit "name<TAB>serial<TAB>app" for each entry, where app
# is "android" unless the entry has "app: wear". Entries look like
#   - name: tablet
#     serial: ABC123DEF45
#   - name: watch
#     serial: adb-XXXXXX-XXXXXX._adb-tls-connect._tcp
#     app: wear
devices=$(awk '
  /^[[:space:]]*-[[:space:]]*name:/ {
    if (name != "") print name "\t" serial "\t" app
    name = $0; sub(/^[^:]*:[[:space:]]*/, "", name); gsub(/["\x27]/, "", name)
    serial = ""; app = "android"
  }
  /^[[:space:]]*serial:/ && name != "" {
    serial = $0; sub(/^[^:]*:[[:space:]]*/, "", serial); gsub(/["\x27[:space:]]/, "", serial)
  }
  /^[[:space:]]*app:/ && name != "" {
    app = $0; sub(/^[^:]*:[[:space:]]*/, "", app); gsub(/["\x27[:space:]]/, "", app)
  }
  END { if (name != "") print name "\t" serial "\t" app }
' "$config")

[[ -n "$devices" ]] || { echo "no devices set up in $config: add your device there, then run this again" >&2; exit 1; }

list_targets() {
  echo "known targets (from $config):" >&2
  printf '%s\n' "$devices" | awk -F '\t' \
    '{ printf "  %s (deploys the %s app)\n", $1, ($3 == "wear" ? "watch" : "phone") }' >&2
}

target="${1:-}"
if [[ -z "$target" ]]; then
  echo "usage: $0 <target>[:wear|:android]" >&2
  list_targets
  echo "  the suffixes override the entry's default app for one run" >&2
  exit 2
fi

# Resolution: an explicit :wear/:android suffix wins; otherwise the entry's
# optional "app: wear" key decides, defaulting to the phone app.
lookup_target="$target"
app_override=""
case "$target" in
  *:wear)    lookup_target="${target%:wear}";    app_override="wear" ;;
  *:android) lookup_target="${target%:android}"; app_override="android" ;;
esac

row=$(printf '%s\n' "$devices" | awk -F '\t' -v t="$lookup_target" '$1 == t { print $2 "\t" $3 }')
[[ -n "$row" ]] || {
  echo "unknown target '$lookup_target'" >&2
  list_targets
  exit 2
}
serial=$(printf '%s\n' "$row" | cut -f1)
app="${app_override:-$(printf '%s\n' "$row" | cut -f2)}"

module=":apps:android"
apk_path="apps/android/build/outputs/apk/debug/android-debug.apk"
if [[ "$app" == "wear" ]]; then
  module=":apps:wear"
  apk_path="apps/wear/build/outputs/apk/debug/wear-debug.apk"
fi

# --- Android SDK / adb -------------------------------------------------------
if [[ -z "${ANDROID_HOME:-}" ]]; then
  sdk_dir=$(sed -n 's/^sdk\.dir=//p' local.properties | tr -d '\r\\')
  ANDROID_HOME=$(cygpath -u "$sdk_dir")
fi
adb="$ANDROID_HOME/platform-tools/adb.exe"
[[ -x "$adb" ]] || { echo "adb not found at $adb" >&2; exit 1; }

# --- JDK for Gradle ----------------------------------------------------------
if [[ -z "${JAVA_HOME:-}" ]]; then
  for jlink in "$HOME"/.jdks/*/bin/jlink.exe; do
    [[ -e "$jlink" ]] || continue
    JAVA_HOME=$(dirname "$(dirname "$jlink")")
    break
  done
fi
[[ -n "${JAVA_HOME:-}" ]] || { echo "set JAVA_HOME to a full JDK (with jlink)" >&2; exit 1; }
export JAVA_HOME

# --- Build and install --------------------------------------------------------
"$adb" devices | grep -q "^$serial[[:space:]]" \
  || { echo "device '$serial' ($lookup_target) is not connected" >&2; "$adb" devices >&2; exit 1; }

./gradlew "$module":assembleDebug --console=plain
"$adb" -s "$serial" install -r "$apk_path"

echo "deployed to $lookup_target ($serial)"
