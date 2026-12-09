#!/usr/bin/env bash
# SPDX-License-Identifier: AGPL-3.0-only
# Releases of WakePanel (see docs/releasing.md).
#
#   tools/release.sh pin             # once: pin the release key's certificate (asks for the password)
#   tools/release.sh prepare 0.2.0   # version in app/build.gradle.kts, commit + tag (local), build
#   tools/release.sh build           # unsigned builds of the tagged commit into dist/<version>/unsigned
#   tools/release.sh sign            # sign them (asks for the keystore password)
#   tools/release.sh verify          # signatures, certificate, versions, permissions
#   tools/release.sh publish         # verify, push main + tag, GitHub release, release update channel
#   tools/release.sh upload          # only the GitHub release (CI signing uses this)
#
# dist/<version>/ then holds:
#   wakepanel-<version>.apk          github flavour: GitHub releases, updates itself
#   wakepanel-<version>-fdroid.apk   fdroid flavour: F-Droid (reproducible build) and IzzyOnDroid
#   wakepanel-<version>-play.aab     play flavour: upload to the Play Console
#
# Keys come from ~/.config/wakepanel/release.env (another file: $WAKEPANEL_RELEASE_CONFIG)
# or the environment:
#   WAKEPANEL_RELEASE_KEYSTORE, WAKEPANEL_RELEASE_KEY_ALIAS     the app signing key
#   WAKEPANEL_UPLOAD_KEYSTORE, WAKEPANEL_UPLOAD_KEY_ALIAS       Play upload key (optional;
#                                                               default: the app signing key)
# Passwords are never stored: `sign` asks for them unless WAKEPANEL_KEYSTORE_PASSWORD
# (and WAKEPANEL_UPLOAD_KEYSTORE_PASSWORD) are set, as in CI. For PKCS12 the key
# password is the keystore password.
# The app signing certificate's SHA-256 is pinned in tools/release-cert.sha256.
set -euo pipefail
cd "$(dirname "$0")/.."

CONFIG="${WAKEPANEL_RELEASE_CONFIG:-${XDG_CONFIG_HOME:-$HOME/.config}/wakepanel/release.env}"
# shellcheck source=/dev/null
[[ -f "$CONFIG" ]] && source "$CONFIG"
UPDATES_CONFIG="${WAKEPANEL_CONFIG:-${XDG_CONFIG_HOME:-$HOME/.config}/wakepanel/updates.env}"
CERT_FILE=tools/release-cert.sha256
GRADLE_FILE=app/build.gradle.kts

die() { echo "release: $*" >&2; exit 1; }

sdk_dir() {
  local sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
  if [[ -z "$sdk" && -f local.properties ]]; then sdk="$(sed -n 's/^sdk\.dir=//p' local.properties)"; fi
  echo "${sdk:-$HOME/Android/Sdk}"
}

build_tool() {
  local t
  t="$(ls -d "$(sdk_dir)"/build-tools/*/ 2>/dev/null | sort -V | tail -1)"
  [[ -n "$t" ]] || die "no Android build-tools found"
  echo "${t%/}/$1"
}

# keytool and jarsigner: from JAVA_HOME, Gradle's JDK (org.gradle.java.home) or PATH.
jdk_tool() {
  local home="${JAVA_HOME:-}"
  if [[ -z "$home" && -f "$HOME/.gradle/gradle.properties" ]]; then
    home="$(sed -n 's/^org\.gradle\.java\.home=//p' "$HOME/.gradle/gradle.properties")"
  fi
  if [[ -n "$home" && -x "$home/bin/$1" ]]; then echo "$home/bin/$1"; else command -v "$1" || die "$1 not found (set JAVA_HOME)"; fi
}

gradle_version() { sed -n 's/^ *versionName = "\([^"]*\)"$/\1/p' "$GRADLE_FILE"; }
gradle_code() { sed -n 's/^ *versionCode = \([0-9]*\)$/\1/p' "$GRADLE_FILE"; }

code_for() {
  local major minor patch
  IFS=. read -r major minor patch <<<"$1"
  (( minor < 100 && patch < 100 )) || die "minor and patch must be below 100"
  echo $(( major * 10000 + minor * 100 + patch ))
}

# The version of the tagged HEAD; builds and signatures belong to a tag.
tagged_version() {
  local tag
  tag="$(git describe --tags --exact-match --match 'v*' HEAD 2>/dev/null)" || die "HEAD is not a release tag (tools/release.sh prepare <version>)"
  [[ "${tag#v}" == "$(gradle_version)" ]] || die "tag $tag does not match versionName $(gradle_version) in $GRADLE_FILE"
  echo "${tag#v}"
}

dist_dir() { echo "dist/$1"; }

# The update URL built into the github flavour: the release channel of tools/updates.sh.
release_update_url() {
  if [[ -n "${WAKEPANEL_RELEASE_UPDATE_URL:-}" ]]; then echo "$WAKEPANEL_RELEASE_UPDATE_URL"; return; fi
  local pages=""
  # shellcheck source=/dev/null
  [[ -f "$UPDATES_CONFIG" ]] && pages="$(source "$UPDATES_CONFIG"; echo "${WAKEPANEL_PAGES_URL:-}")"
  if [[ -n "$pages" ]]; then [[ "$pages" == */ ]] || pages="$pages/"; echo "${pages}release/"; fi
}

prepare() {
  local version="${1:-}"
  [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "usage: $0 prepare <major.minor.patch>"
  [[ -z "$(git status --porcelain)" ]] || die "uncommitted changes"
  [[ "$(git rev-parse --abbrev-ref HEAD)" == main ]] || die "not on main"
  git rev-parse -q --verify "refs/tags/v$version" >/dev/null && die "tag v$version exists"
  local code current
  code="$(code_for "$version")"
  current="$(gradle_code)"
  local previous; previous="$(git describe --tags --abbrev=0 --match 'v*' 2>/dev/null || true)"
  if [[ -n "$previous" ]] && (( code <= current )); then die "versionCode $code is not above $current ($previous)"; fi
  local log="fastlane/metadata/android/en-US/changelogs/$code.txt"
  [[ -s "$log" ]] || die "$log missing: write what changed (at most 500 characters), commit it, then prepare again"
  (( $(wc -c <"$log") <= 500 )) || die "$log is longer than 500 characters (Play's limit)"

  sed -i "s/^\( *versionCode = \)[0-9]*$/\1$code/; s/^\( *versionName = \)\"[^\"]*\"$/\1\"$version\"/" "$GRADLE_FILE"
  [[ "$(gradle_code)" == "$code" && "$(gradle_version)" == "$version" ]] || die "could not set the version in $GRADLE_FILE"
  if [[ -n "$(git status --porcelain)" ]]; then
    git add "$GRADLE_FILE"
    git commit -q -m "Release $version"
  fi
  git tag -a "v$version" -F "$log"
  echo "tagged v$version ($code); building"
  build
}

build() {
  local version dir url
  version="$(tagged_version)"
  [[ -z "$(git status --porcelain)" ]] || die "uncommitted changes: a release builds the tagged commit only"
  dir="$(dist_dir "$version")"
  url="$(release_update_url)"
  ./gradlew -q :motion:test :esphome:test :app:testGithubDebugUnitTest \
    :app:lintGithubRelease :app:lintFdroidRelease :app:lintPlayRelease \
    :app:assembleGithubRelease :app:assembleFdroidRelease :app:bundlePlayRelease \
    ${url:+-Pwakepanel.updateUrl="$url"}
  rm -rf "$dir/unsigned"
  mkdir -p "$dir/unsigned"
  cp app/build/outputs/apk/github/release/app-github-release-unsigned.apk "$dir/unsigned/wakepanel-$version.apk"
  cp app/build/outputs/apk/fdroid/release/app-fdroid-release-unsigned.apk "$dir/unsigned/wakepanel-$version-fdroid.apk"
  cp app/build/outputs/bundle/playRelease/app-play-release.aab "$dir/unsigned/wakepanel-$version-play.aab"
  # apksigner keeps the alignment it finds; F-Droid compares against its own unsigned build.
  local apk
  for apk in "$dir"/unsigned/*.apk; do
    "$(build_tool zipalign)" -c -P 16 4 "$apk" >/dev/null || die "$apk is not aligned"
  done
  echo "built $version${url:+ (github build updates from $url)} into $dir/unsigned; next: $0 sign"
}

ask_password() { # variable prompt
  [[ -n "${!1:-}" ]] && return
  [[ -t 0 ]] || die "$1 is not set and there is no terminal to ask"
  local p
  read -rs -p "$2: " p; echo
  printf -v "$1" '%s' "$p"
  export "${1?}"
}

sign() {
  local version dir
  version="$(tagged_version)"
  dir="$(dist_dir "$version")"
  [[ -d "$dir/unsigned" ]] || die "$dir/unsigned missing: $0 build"
  local ks="${WAKEPANEL_RELEASE_KEYSTORE:-}" alias="${WAKEPANEL_RELEASE_KEY_ALIAS:-}"
  [[ -n "$ks" && -n "$alias" ]] || die "set WAKEPANEL_RELEASE_KEYSTORE and WAKEPANEL_RELEASE_KEY_ALIAS ($CONFIG)"
  ks="${ks/#\~/$HOME}"
  [[ -f "$ks" ]] || die "$ks missing"
  ask_password WAKEPANEL_KEYSTORE_PASSWORD "Password of $(basename "$ks")"
  export WAKEPANEL_KEY_PASSWORD="${WAKEPANEL_KEY_PASSWORD:-$WAKEPANEL_KEYSTORE_PASSWORD}"

  local name
  for name in "wakepanel-$version.apk" "wakepanel-$version-fdroid.apk"; do
    # Only the signing block is added (v2 + v3; v1 is not needed from Android 7 on):
    # everything before it stays byte for byte the unsigned build, so F-Droid can
    # put this signature on its own build of the same commit.
    "$(build_tool apksigner)" sign --ks "$ks" --ks-key-alias "$alias" \
      --ks-pass env:WAKEPANEL_KEYSTORE_PASSWORD --key-pass env:WAKEPANEL_KEY_PASSWORD \
      --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled true \
      --v4-signing-enabled false --alignment-preserved true \
      --out "$dir/$name" "$dir/unsigned/$name"
  done

  # The bundle carries a JAR signature with the Play upload key.
  local uks="${WAKEPANEL_UPLOAD_KEYSTORE:-$ks}" ualias="${WAKEPANEL_UPLOAD_KEY_ALIAS:-$alias}" pass_var=WAKEPANEL_KEYSTORE_PASSWORD
  uks="${uks/#\~/$HOME}"
  if [[ "$uks" != "$ks" ]]; then
    ask_password WAKEPANEL_UPLOAD_KEYSTORE_PASSWORD "Password of $(basename "$uks") (Play upload key)"
    pass_var=WAKEPANEL_UPLOAD_KEYSTORE_PASSWORD
  fi
  "$(jdk_tool jarsigner)" -storetype PKCS12 -keystore "$uks" -storepass:env "$pass_var" -keypass:env "$pass_var" \
    -sigalg SHA256withRSA -digestalg SHA-256 \
    -signedjar "$dir/wakepanel-$version-play.aab" "$dir/unsigned/wakepanel-$version-play.aab" "$ualias" >/dev/null

  (cd "$dir" && sha256sum wakepanel-*.apk wakepanel-*.aab > SHA256SUMS)
  echo "signed into $dir; next: $0 verify, then $0 publish"
}

# Once, after creating the release key: checks the password and pins the certificate
# in tools/release-cert.sha256 and the F-Droid recipe. PKCS12 keeps even the
# certificate encrypted, so this needs the password too.
pin() {
  local ks="${WAKEPANEL_RELEASE_KEYSTORE:-}" alias="${WAKEPANEL_RELEASE_KEY_ALIAS:-}" listing cert
  [[ -n "$ks" && -n "$alias" ]] || die "set WAKEPANEL_RELEASE_KEYSTORE and WAKEPANEL_RELEASE_KEY_ALIAS ($CONFIG)"
  ks="${ks/#\~/$HOME}"
  [[ -f "$ks" ]] || die "$ks missing"
  ask_password WAKEPANEL_KEYSTORE_PASSWORD "Password of $(basename "$ks")"
  listing="$("$(jdk_tool keytool)" -list -v -keystore "$ks" -alias "$alias" -storepass:env WAKEPANEL_KEYSTORE_PASSWORD)" \
    || die "cannot open $ks with this password and alias $alias"
  grep -q "^Entry type: PrivateKeyEntry" <<<"$listing" || die "$alias in $ks is not a private key"
  cert="$(sed -n 's/^.*SHA256: //p' <<<"$listing" | head -1 | tr -d ':' | tr 'A-F' 'a-f')"
  [[ "$cert" =~ ^[0-9a-f]{64}$ ]] || die "no SHA-256 fingerprint in the keytool output"
  if [[ -f "$CERT_FILE" && "$(tr -d ' :\n' <"$CERT_FILE")" != "$cert" ]]; then
    die "$CERT_FILE already pins another certificate; a new key cannot update existing installs"
  fi
  echo "$cert" > "$CERT_FILE"
  sed -i "s/^AllowedAPKSigningKeys: .*/AllowedAPKSigningKeys: $cert/" tools/fdroid/de.patrick_banholzer.wakepanel.yml
  grep -E '^(Owner|Valid from|Signature algorithm name|Subject Public Key Algorithm):' <<<"$listing"
  echo "pinned $cert in $CERT_FILE and tools/fdroid/; commit both"
}

cert_of_apk() {
  "$(build_tool apksigner)" verify --print-certs "$1" | sed -n 's/^Signer #1 certificate SHA-256 digest: //p'
}

verify() {
  local version dir code expected
  version="$(tagged_version)"
  dir="$(dist_dir "$version")"
  code="$(code_for "$version")"
  expected=""
  [[ -f "$CERT_FILE" ]] && expected="$(tr -d ' :\n' <"$CERT_FILE" | tr 'A-F' 'a-f')"
  local apk cert badging perms
  for apk in "$dir/wakepanel-$version.apk" "$dir/wakepanel-$version-fdroid.apk"; do
    [[ -f "$apk" ]] || die "$apk missing: $0 sign"
    "$(build_tool apksigner)" verify --min-sdk-version 26 "$apk" >/dev/null || die "$apk: signature invalid"
    cert="$(cert_of_apk "$apk")"
    if [[ -z "$expected" ]]; then
      die "no certificate pinned yet. If this is your release key, put it into $CERT_FILE:
  echo $cert > $CERT_FILE"
    fi
    [[ "$cert" == "$expected" ]] || die "$apk is signed with $cert, not the release key $expected"
    badging="$("$(build_tool aapt2)" dump badging "$apk")"
    grep -q "package: name='de.patrick_banholzer.wakepanel' versionCode='$code' versionName='$version'" <<<"$badging" \
      || die "$apk: package or version is not de.patrick_banholzer.wakepanel $version ($code)"
  done
  perms="$("$(build_tool aapt2)" dump permissions "$dir/wakepanel-$version-fdroid.apk")"
  ! grep -q "REQUEST_INSTALL_PACKAGES" <<<"$perms" || die "fdroid build asks for REQUEST_INSTALL_PACKAGES"
  perms="$("$(build_tool aapt2)" dump permissions "$dir/wakepanel-$version.apk")"
  grep -q "REQUEST_INSTALL_PACKAGES" <<<"$perms" || die "github build cannot update itself"

  local aab="$dir/wakepanel-$version-play.aab"
  [[ -f "$aab" ]] || die "$aab missing: $0 sign"
  # Not -strict: that rejects every self-signed certificate, which Android keys are.
  "$(jdk_tool jarsigner)" -verify "$aab" | grep -q "^jar verified" || die "$aab: signature invalid"
  local aab_cert
  aab_cert="$("$(jdk_tool keytool)" -printcert -jarfile "$aab" | sed -n 's/^.*SHA256: //p' | head -1 | tr -d ':' | tr 'A-F' 'a-f')"
  if [[ -z "${WAKEPANEL_UPLOAD_KEYSTORE:-}" ]]; then
    [[ "$aab_cert" == "$expected" ]] || die "$aab is signed with $aab_cert, not the release key"
  else
    echo "bundle signed with the upload key $aab_cert"
  fi
  (cd "$dir" && sha256sum --quiet -c SHA256SUMS) || die "SHA256SUMS does not match"
  echo "verified $version ($code): APKs signed with $expected"
}

upload() {
  local version dir
  version="$(tagged_version)"
  dir="$(dist_dir "$version")"
  local notes="fastlane/metadata/android/en-US/changelogs/$(code_for "$version").txt"
  local files=("$dir/wakepanel-$version.apk" "$dir/wakepanel-$version-fdroid.apk" "$dir/SHA256SUMS")
  if gh release view "v$version" >/dev/null 2>&1; then
    gh release upload "v$version" "${files[@]}" --clobber
  else
    gh release create "v$version" "${files[@]}" --verify-tag --title "WakePanel $version" --notes-file "$notes"
  fi
  echo "GitHub release v$version: $(gh release view "v$version" --json url -q .url)"
}

publish() {
  local version dir
  verify
  version="$(tagged_version)"
  dir="$(dist_dir "$version")"
  git push -q origin main "v$version"
  upload
  if [[ -n "$(release_update_url)" ]]; then
    tools/updates.sh add release "$dir/wakepanel-$version.apk"
  else
    echo "no release update channel configured ($UPDATES_CONFIG); skipped"
  fi
  echo "next: Play Console upload of $dir/wakepanel-$version-play.aab (docs/releasing.md)"
}

case "${1:-}" in
  pin) pin ;;
  prepare) shift; prepare "$@" ;;
  build) build ;;
  sign) sign ;;
  verify) verify ;;
  upload) upload ;;
  publish) publish ;;
  *) sed -n '3,26p' "$0"; exit 1 ;;
esac
