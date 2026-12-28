#!/usr/bin/env bash
# Deploy to a device or server.
#
# Usage: ./deploy.sh <target>[:wear|:android] [--restart]
#
# Targets come from deploy-devices.yaml (gitignored, kept local). Three kinds
# of entries are supported:
#
#   Android phone/tablet (default): name + serial, deploys apps/android/
#   Android watch:                  name + serial + "app: wear", deploys apps/wear/
#   Home Assistant server:          name + "app: ha-integration" + ssh host,
#                                   deploys ha-integration/ over SSH
#
# Add a target by adding an entry there; no script change needed. If the file
# is missing, the script creates it with commented examples. Run without
# arguments to list the known targets.
#
# The :wear and :android suffixes override an Android entry's default app for
# one run. The --restart flag restarts Home Assistant after deploying to an
# ha-integration target (ignored for Android targets).
#
# Android targets need a full JDK (with jlink) for Gradle: set JAVA_HOME, or
# the script picks the first JDK under ~/.jdks. The Android SDK comes from
# local.properties (sdk.dir) or ANDROID_HOME.
#
# ha-integration targets need ssh and scp on the local machine, and SSH key
# auth to the remote host. The deploy does a full clean on the remote:
# removes the old backup tar, backs up the current installation to a fresh
# tar (hassava-backup.tar.gz next to the component), removes the old
# directory, then scp's the new files.
#
# On Windows, run it from Git Bash or through deploy.bat.
set -euo pipefail

cd "$(dirname "$0")"

config="deploy-devices.yaml"
[[ -f "$config" ]] || {
  cat > "$config" <<'YAML'
# Devices and servers the deploy script can target. This file is gitignored:
# serials and hosts stay local. Uncomment an example and fill in your device
# or server; add more entries as needed. Then run: ./deploy.sh <name>
#
# Android phone/tablet: name + serial (the adb device id, "adb devices"
# lists it). Deploys apps/android/.
#
# Android watch: add "app: wear". Deploys apps/wear/ instead.
#
# Home Assistant server: "app: ha-integration" + "ssh" (user@host) and an
# optional "base_path" (HA config dir on the remote, default ".").
# Deploys ha-integration/custom_components/hassava/ over SSH.

# - name: tablet
#   serial: ABC123DEF45
# - name: watch
#   serial: adb-XXXXXX-XXXXXX._adb-tls-connect._tcp
#   app: wear
# - name: phone
#   serial: XYZ987UVW65
# - name: ha-server
#   app: ha-integration
#   ssh: root@192.168.1.100
#   base_path: /config
YAML
  echo "created $config, but it has no targets yet: add your device or server there, then run this again" >&2
  exit 1
}

# Read the config: emit "name<TAB>serial<TAB>app<TAB>ssh<TAB>base_path" for
# each entry. app is "android" unless the entry has "app: wear" or
# "app: ha-integration". base_path defaults to ".".
targets=$(awk '
  /^[[:space:]]*-[[:space:]]*name:/ {
    if (name != "") print name "\t" serial "\t" app "\t" ssh "\t" base_path
    name = $0; sub(/^[^:]*:[[:space:]]*/, "", name); gsub(/["\x27]/, "", name)
    serial = ""; app = "android"; ssh = ""; base_path = "."
  }
  /^[[:space:]]*serial:/ && name != "" {
    serial = $0; sub(/^[^:]*:[[:space:]]*/, "", serial); gsub(/["\x27[:space:]]/, "", serial)
  }
  /^[[:space:]]*app:/ && name != "" {
    app = $0; sub(/^[^:]*:[[:space:]]*/, "", app); gsub(/["\x27[:space:]]/, "", app)
  }
  /^[[:space:]]*ssh:/ && name != "" {
    ssh = $0; sub(/^[^:]*:[[:space:]]*/, "", ssh); gsub(/["\x27[:space:]]/, "", ssh)
  }
  /^[[:space:]]*base_path:/ && name != "" {
    base_path = $0; sub(/^[^:]*:[[:space:]]*/, "", base_path); gsub(/["\x27]/, "", base_path)
  }
  END { if (name != "") print name "\t" serial "\t" app "\t" ssh "\t" base_path }
' "$config")

[[ -n "$targets" ]] || { echo "no targets set up in $config: add your device or server there, then run this again" >&2; exit 1; }

list_targets() {
  echo "known targets (from $config):" >&2
  printf '%s\n' "$targets" | awk -F '\t' '{
    if ($3 == "ha-integration")
      printf "  %s (HA server, ssh: %s, base_path: %s)\n", $1, $4, $5
    else if ($3 == "wear")
      printf "  %s (watch app)\n", $1
    else
      printf "  %s (phone app)\n", $1
  }' >&2
}

# Parse arguments: target with optional :wear/:android suffix, and --restart.
target=""
restart=false
for arg in "$@"; do
  case "$arg" in
    --restart) restart=true ;;
    *)         target="$arg" ;;
  esac
done

if [[ -z "$target" ]]; then
  echo "usage: $0 <target>[:wear|:android] [--restart]" >&2
  list_targets
  echo "  :wear and :android override an Android entry's default app for one run" >&2
  echo "  --restart restarts Home Assistant after deploying to an ha-integration target" >&2
  exit 2
fi

# Resolution: an explicit :wear/:android suffix wins; otherwise the entry's
# optional "app:" key decides, defaulting to the phone app.
lookup_target="$target"
app_override=""
case "$target" in
  *:wear)    lookup_target="${target%:wear}";    app_override="wear" ;;
  *:android) lookup_target="${target%:android}"; app_override="android" ;;
esac

row=$(printf '%s\n' "$targets" | awk -F '\t' -v t="$lookup_target" '$1 == t { print $2 "\t" $3 "\t" $4 "\t" $5 }')
[[ -n "$row" ]] || {
  echo "unknown target '$lookup_target'" >&2
  list_targets
  exit 2
}
serial=$(printf '%s\n' "$row" | cut -f1)
app="${app_override:-$(printf '%s\n' "$row" | cut -f2)}"
ssh_host=$(printf '%s\n' "$row" | cut -f3)
base_path=$(printf '%s\n' "$row" | cut -f4)

# --- ha-integration: deploy over SSH -----------------------------------------
if [[ "$app" == "ha-integration" ]]; then
  [[ -n "$ssh_host" ]] || { echo "target '$lookup_target' has no ssh host configured" >&2; exit 1; }

  base_path="${base_path:-.}"
  base_path="${base_path%/}"
  src_dir="ha-integration/custom_components/hassava"
  cc_dir="$base_path/custom_components"
  dest_dir="$cc_dir/hassava"
  backup_tar="$cc_dir/hassava-backup.tar.gz"
  [[ -d "$src_dir" ]] || { echo "source directory $src_dir not found" >&2; exit 1; }

  echo "deploying $src_dir -> $ssh_host:$dest_dir"
  echo "backup will be at: $ssh_host:$backup_tar"

  # Step 1: Remove old backup tar
  ssh "$ssh_host" "rm -f '$backup_tar'"

  # Step 2: Back up existing installation if present
  if ssh "$ssh_host" "[ -d '$dest_dir' ]"; then
    echo "--- backing up existing installation..."
    ssh "$ssh_host" "tar -czf '$backup_tar' -C '$cc_dir' hassava && echo 'backup: $backup_tar'"
  else
    echo "--- no existing installation, skipping backup"
  fi

  # Step 3: Remove old directory and recreate empty
  echo "--- removing old directory..."
  ssh "$ssh_host" "rm -rf '$dest_dir' && mkdir -p '$dest_dir'"

  # Step 4: Copy new files
  scp -r "$src_dir"/* "$ssh_host:$dest_dir/"

  # Step 5: Remove any __pycache__ that came along
  ssh "$ssh_host" "rm -rf '$dest_dir/__pycache__'"

  echo "deployed to $lookup_target ($ssh_host:$dest_dir)"

  if $restart; then
    echo "restarting Home Assistant on $lookup_target..."
    if ssh "$ssh_host" "command -v ha &>/dev/null" 2>/dev/null; then
      ssh "$ssh_host" "ha core restart"
    else
      ssh "$ssh_host" "docker restart homeassistant 2>/dev/null || docker restart hass 2>/dev/null || echo 'could not restart: no ha CLI or docker container found' >&2"
    fi
    echo "restart requested"
  fi
  exit 0
fi

# --- Android: build and install via adb ---------------------------------------
if $restart; then
  echo "warning: --restart is only valid for ha-integration targets, ignoring" >&2
fi

module=":apps:android"
apk_path="apps/android/build/outputs/apk/debug/android-debug.apk"
if [[ "$app" == "wear" ]]; then
  module=":apps:wear"
  apk_path="apps/wear/build/outputs/apk/debug/wear-debug.apk"
fi

# Android SDK / adb
if [[ -z "${ANDROID_HOME:-}" ]]; then
  sdk_dir=$(sed -n 's/^sdk\.dir=//p' local.properties | tr -d '\r\\')
  ANDROID_HOME=$(cygpath -u "$sdk_dir")
fi
adb="$ANDROID_HOME/platform-tools/adb.exe"
[[ -x "$adb" ]] || { echo "adb not found at $adb" >&2; exit 1; }

# JDK for Gradle
if [[ -z "${JAVA_HOME:-}" ]]; then
  for jlink in "$HOME"/.jdks/*/bin/jlink.exe; do
    [[ -e "$jlink" ]] || continue
    JAVA_HOME=$(dirname "$(dirname "$jlink")")
    break
  done
fi
[[ -n "${JAVA_HOME:-}" ]] || { echo "set JAVA_HOME to a full JDK (with jlink)" >&2; exit 1; }
export JAVA_HOME

# Build and install
"$adb" devices | grep -q "^$serial[[:space:]]" \
  || { echo "device '$serial' ($lookup_target) is not connected" >&2; "$adb" devices >&2; exit 1; }

./gradlew "$module":assembleDebug --console=plain
"$adb" -s "$serial" install -r "$apk_path"

echo "deployed to $lookup_target ($serial)"
