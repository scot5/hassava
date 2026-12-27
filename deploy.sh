#!/usr/bin/env bash
# Deploy the debug build of the app to a device.
#
# Usage: ./deploy.sh <target>[:wear]
#
# Targets come from deploy-devices.yaml (gitignored, kept local): a list of
# entries with name and serial keys. Add a device by adding an entry there;
# no script change needed. If the file is missing, the script creates it with
# commented examples. Run without arguments to list the known targets.
# Append :wear to a target name to deploy the watch app (apps/wear/) instead
# of the phone app (apps/android/).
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

# - name: tablet
#   serial: ABC123DEF45
# - name: phone
#   serial: XYZ987UVW65
YAML
  echo "created $config, but it has no devices yet: add your device there, then run this again" >&2
  exit 1
}

# Read the config: emit "name<TAB>serial" for each entry. Entries look like
#   - name: tablet
#     serial: ABC123DEF45
devices=$(awk '
  /^[[:space:]]*-[[:space:]]*name:/ {
    name = $0; sub(/^[^:]*:[[:space:]]*/, "", name); gsub(/["\x27]/, "", name)
  }
  /^[[:space:]]*serial:/ && name != "" {
    serial = $0; sub(/^[^:]*:[[:space:]]*/, "", serial); gsub(/["\x27[:space:]]/, "", serial)
    print name "\t" serial; name = ""
  }
' "$config")

[[ -n "$devices" ]] || { echo "no devices set up in $config: add your device there, then run this again" >&2; exit 1; }

list_targets() {
  echo "known targets (from $config):" >&2
  printf '%s\n' "$devices" | cut -f1 | sed 's/^/  /' >&2
}

target="${1:-}"
if [[ -z "$target" ]]; then
  echo "usage: $0 <target>[:wear]" >&2
  list_targets
  echo "  append :wear to a target name to deploy the watch app instead" >&2
  exit 2
fi

# Target format: <name> for the phone app, <name>:wear for the watch app.
module=":apps:android"
apk_path="apps/android/build/outputs/apk/debug/android-debug.apk"
lookup_target="$target"
if [[ "$target" == *":wear" ]]; then
  lookup_target="${target%:wear}"
  module=":apps:wear"
  apk_path="apps/wear/build/outputs/apk/debug/wear-debug.apk"
fi

serial=$(printf '%s\n' "$devices" | awk -F '\t' -v t="$lookup_target" '$1 == t { print $2 }')
[[ -n "$serial" ]] || {
  echo "unknown target '$lookup_target'" >&2
  list_targets
  exit 2
}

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
