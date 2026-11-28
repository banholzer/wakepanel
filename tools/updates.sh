#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# A local update source for WakePanel panels (see app/.../update/Updater.kt).
#
#   tools/updates.sh publish [debug|release]  # build, then publish APK + version.properties
#   tools/updates.sh serve [port]             # serve the update directory over HTTP (default 8765)
#   tools/updates.sh status                   # what is published, and the URL for the panel
#   tools/updates.sh install-service          # run `serve` permanently as a systemd user service
#
# A published build has its update URL built in (http://<this-host>:8765/<variant>/,
# host from $WAKEPANEL_UPDATE_HOST or this machine's first address); debug builds
# also check every 5 minutes, also while the display is on. To set up a tablet,
# open http://<this-host>:8765/ in its browser and install the APK from there.
#
# Panels must already run a build of the same variant signed with the same key:
# debug builds are signed with this machine's ~/.android/debug.keystore, release
# builds with keystore.properties. The directory is $WAKEPANEL_UPDATES
# (default ~/wakepanel-updates), one subdirectory per variant.
set -euo pipefail
cd "$(dirname "$0")/.."
DIR="${WAKEPANEL_UPDATES:-$HOME/wakepanel-updates}"
PORT_DEFAULT=8765
EPOCH=1767225600 # 2026-01-01T00:00:00Z, same as app/build.gradle.kts

host() {
  local ip="${WAKEPANEL_UPDATE_HOST:-}"
  [[ -n "$ip" ]] || ip="$(hostname -I 2>/dev/null | awk '{print $1}')"
  echo "${ip:-localhost}"
}

sdk_dir() {
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -z "$sdk" && -f local.properties ]]; then sdk="$(sed -n 's/^sdk\.dir=//p' local.properties)"; fi
  echo "${sdk:-$HOME/Android/Sdk}"
}

build_tool() {
  local t
  t="$(ls -d "$(sdk_dir)"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"
  [[ -n "$t" ]] || { echo "no Android build-tools found" >&2; exit 1; }
  echo "${t%/}/$1"
}

publish() {
  local variant="${1:-debug}"
  case "$variant" in debug|release) ;; *) echo "variant must be debug or release" >&2; exit 1 ;; esac
  # Minutes since 2026, like the commit-time default, but from now: uncommitted
  # work gets a new code each time. Never lower than what is already published.
  local code=$(( ($(date +%s) - EPOCH) / 60 ))
  local out="$DIR/$variant"
  local current=0
  [[ -f "$out/version.properties" ]] && current="$(sed -n 's/^versionCode=//p' "$out/version.properties")"
  if (( code <= current )); then
    echo "versionCode $code is not above the published $current; wait a minute" >&2; exit 1
  fi
  local rev; rev="$(git rev-parse --short HEAD)"
  [[ -n "$(git status --porcelain)" ]] && rev="$rev-dirty"
  local name="0.1.0+$rev"
  local task="assembleDebug"; [[ "$variant" == release ]] && task="assembleRelease"
  local url="http://$(host):$PORT_DEFAULT/$variant/"
  local dev=false; [[ "$variant" == debug ]] && dev=true
  ./gradlew -q ":app:$task" -Pwakepanel.versionCode="$code" -Pwakepanel.versionName="$name" \
    -Pwakepanel.updateUrl="$url" -Pwakepanel.devUpdates="$dev"

  local apk="app/build/outputs/apk/$variant/app-$variant.apk"
  if [[ ! -f "$apk" ]]; then
    echo "$apk missing. A release build needs keystore.properties (see README, Building)." >&2; exit 1
  fi
  "$(build_tool apksigner)" verify "$apk" >/dev/null
  local badging pkg vcode
  badging="$("$(build_tool aapt2)" dump badging "$apk")"
  badging="${badging%%$'\n'*}" # first line; no pipe into head, which breaks pipefail
  pkg="$(sed -n "s/.*package: name='\([^']*\)'.*/\1/p" <<<"$badging")"
  vcode="$(sed -n "s/.*versionCode='\([^']*\)'.*/\1/p" <<<"$badging")"
  name="$(sed -n "s/.*versionName='\([^']*\)'.*/\1/p" <<<"$badging")" # with the variant's suffix
  [[ "$vcode" == "$code" ]] || { echo "built versionCode $vcode, expected $code" >&2; exit 1; }

  mkdir -p "$out"
  local file="wakepanel-$code.apk"
  cp "$apk" "$out/$file.tmp" && mv "$out/$file.tmp" "$out/$file"
  # The APK is in place before the manifest that points to it.
  cat > "$out/version.properties.tmp" <<EOF
# Written by tools/updates.sh on $(date -Is)
packageName=$pkg
versionCode=$code
versionName=$name
apk=$file
sha256=$(sha256sum "$out/$file" | cut -d' ' -f1)
EOF
  mv "$out/version.properties.tmp" "$out/version.properties"
  # A fixed name for the first install from the tablet's browser.
  cp "$out/$file" "$out/wakepanel-$variant.apk.tmp" && mv "$out/wakepanel-$variant.apk.tmp" "$out/wakepanel-$variant.apk"
  # Keep the last three numbered APKs.
  ls -1t "$out"/wakepanel-[0-9]*.apk | tail -n +4 | xargs -r rm --
  write_index
  echo "published $pkg $name ($code) in $out, updates from $url"
}

# Download page for the first install: open http://<this-host>:8765/ on the tablet.
write_index() {
  {
    echo '<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">'
    echo '<title>WakePanel</title><style>body{font:20px sans-serif;margin:2em;max-width:40em}a.b{display:inline-block;padding:.6em 1.2em;margin:.3em 0;background:#3b5bdb;color:#fff;border-radius:.4em;text-decoration:none}</style>'
    echo '<h1>WakePanel</h1>'
    for v in debug release; do
      [[ -f "$DIR/$v/version.properties" ]] || continue
      echo "<p><a class=b href=\"$v/wakepanel-$v.apk\">Install $v build</a><br>$(sed -n 's/^versionName=//p' "$DIR/$v/version.properties") ($(sed -n 's/^versionCode=//p' "$DIR/$v/version.properties"))</p>"
    done
    echo '<p>Once installed, the app updates itself from here. In WakePanel, allow "May install updates" and "May start in the background".</p>'
  } > "$DIR/index.html.tmp"
  mv "$DIR/index.html.tmp" "$DIR/index.html"
}

serve() {
  local port="${1:-$PORT_DEFAULT}"
  mkdir -p "$DIR"
  status_url "$port"
  exec python3 -m http.server "$port" --bind 0.0.0.0 --directory "$DIR"
}

status_url() {
  local port="${1:-$PORT_DEFAULT}" ip
  ip="$(hostname -I 2>/dev/null | awk '{print $1}')"
  for v in debug release; do
    if [[ -f "$DIR/$v/version.properties" ]]; then
      echo "$v: $(sed -n 's/^versionName=//p' "$DIR/$v/version.properties") ($(sed -n 's/^versionCode=//p' "$DIR/$v/version.properties"))  ->  http://${ip:-<this-host>}:$port/$v/"
    fi
  done
}

install_service() {
  local unit="$HOME/.config/systemd/user/wakepanel-updates.service"
  mkdir -p "$(dirname "$unit")"
  # The unit in the repo assumes ~/src/browser; point it at this checkout.
  sed "s|^ExecStart=.*|ExecStart=$PWD/tools/updates.sh serve $PORT_DEFAULT|" tools/wakepanel-updates.service > "$unit"
  systemctl --user daemon-reload
  systemctl --user enable --now wakepanel-updates.service
  systemctl --user --no-pager status wakepanel-updates.service | head -5
}

case "${1:-}" in
  publish) shift; publish "$@" ;;
  serve) shift; serve "$@" ;;
  status) shift; status_url "$@" ;;
  install-service) install_service ;;
  *) sed -n '3,13p' "$0"; exit 1 ;;
esac
