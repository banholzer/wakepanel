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
# GitHub Pages instead of this machine: set WAKEPANEL_PAGES_URL (the site's base
# URL, e.g. https://<user>.github.io/wakepanel-updates/) and WAKEPANEL_PAGES_REPO
# (its git URL), in the environment or in ~/.config/wakepanel/updates.env
# (another file: $WAKEPANEL_CONFIG; values from the file win). Then
# publish builds that URL in, and also pushes the latest APK of each variant to
# that repository as a single commit (force-pushed, so its history stays small).
# With a custom domain as WAKEPANEL_PAGES_URL (https://updates.example.org/),
# each commit carries the CNAME file; the domain's DNS must point at
# <user>.github.io.
# Each version.properties names its URL as updateUrl; panels that still use
# another source switch to it on their next check.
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
CONFIG="${WAKEPANEL_CONFIG:-${XDG_CONFIG_HOME:-$HOME/.config}/wakepanel/updates.env}" # /dev/null: none
# shellcheck source=/dev/null
[[ -f "$CONFIG" ]] && source "$CONFIG"
PAGES_URL="${WAKEPANEL_PAGES_URL:-}"
PAGES_REPO="${WAKEPANEL_PAGES_REPO:-}"
if { [[ -n "$PAGES_URL" ]] && [[ -z "$PAGES_REPO" ]]; } || { [[ -z "$PAGES_URL" ]] && [[ -n "$PAGES_REPO" ]]; }; then
  echo "set both WAKEPANEL_PAGES_URL and WAKEPANEL_PAGES_REPO, or neither ($CONFIG)" >&2; exit 1
fi
[[ -z "$PAGES_URL" || "$PAGES_URL" == */ ]] || PAGES_URL="$PAGES_URL/"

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
  [[ -n "$PAGES_URL" ]] && url="$PAGES_URL$variant/"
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
updateUrl=$url
EOF
  mv "$out/version.properties.tmp" "$out/version.properties"
  # Keep the last three numbered APKs.
  ls -1t "$out"/wakepanel-[0-9]*.apk | tail -n +4 | xargs -r rm --
  rm -f "$out/wakepanel-$variant.apk" # fixed name used by earlier versions of this script
  write_index "$DIR"
  if [[ -n "$PAGES_URL" ]]; then push_pages; fi
  echo "published $pkg $name ($code) in $out, updates from $url"
}

# The latest APK of each variant, as one commit that replaces the repository's
# history. GitHub Pages serves it about a minute later.
push_pages() {
  local work v apk
  work="$(mktemp -d)"
  for v in debug release; do
    [[ -f "$DIR/$v/version.properties" ]] || continue
    # Only builds that point here; a variant last published for the LAN stays off the site.
    grep -qxF "updateUrl=$PAGES_URL$v/" "$DIR/$v/version.properties" || continue
    apk="$(sed -n 's/^apk=//p' "$DIR/$v/version.properties")"
    mkdir -p "$work/$v"
    cp "$DIR/$v/$apk" "$DIR/$v/version.properties" "$work/$v/"
  done
  write_index "$work"
  touch "$work/.nojekyll"
  # A custom domain (anything but <user>.github.io) must be in every commit, or
  # GitHub Pages drops it with the next force-push.
  local site="${PAGES_URL#*://}"; site="${site%%/*}"
  [[ "$site" == *.github.io ]] || echo "$site" > "$work/CNAME"
  printf '%s\n' '# WakePanel update source' '' \
    'Test builds of WakePanel, served by GitHub Pages. Written by `tools/updates.sh publish`;' \
    'each publish replaces the whole history of this repository.' > "$work/README.md"
  git -C "$work" init -q -b main
  git -C "$work" add -A
  # A neutral author: the repository is public, and this commit is generated.
  git -C "$work" -c user.name="tools/updates.sh" -c user.email="updates@wakepanel.invalid" \
    commit -q -m "Update source $(date -Is)"
  git -C "$work" push -q --force "$PAGES_REPO" main
  rm -rf "$work"
  echo "pushed to $PAGES_REPO"
}

# Download page for the first install: open http://<this-host>:8765/ on the tablet.
write_index() {
  local root="$1" v
  {
    echo '<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">'
    echo '<title>WakePanel</title><style>body{font:20px sans-serif;margin:2em;max-width:40em}a.b{display:inline-block;padding:.6em 1.2em;margin:.3em 0;background:#3b5bdb;color:#fff;border-radius:.4em;text-decoration:none}</style>'
    echo '<h1>WakePanel</h1>'
    for v in debug release; do
      [[ -f "$root/$v/version.properties" ]] || continue
      echo "<p><a class=b href=\"$v/$(sed -n 's/^apk=//p' "$root/$v/version.properties")\">Install $v build</a><br>$(sed -n 's/^versionName=//p' "$root/$v/version.properties") ($(sed -n 's/^versionCode=//p' "$root/$v/version.properties"))</p>"
    done
    echo '<p>Once installed, the app updates itself from here. In WakePanel, allow "May install updates" and "May start in the background".</p>'
  } > "$root/index.html.tmp"
  mv "$root/index.html.tmp" "$root/index.html"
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
  *) sed -n '3,22p' "$0"; exit 1 ;;
esac
