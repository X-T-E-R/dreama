#!/usr/bin/env bash
# Builds "Dreama Host.app" (menu-bar only, LSUIElement) from the SwiftPM product and signs it
# ad hoc. Output: host/mac/build/Dreama Host.app
#
# usage: scripts/build-app.sh [--debug] [--sign <identity>]
#   --sign   a Developer ID / Apple Development identity; default "-" (ad hoc). Screen Recording
#            and Accessibility permissions are tied to the signature: an ad-hoc build that is
#            rebuilt counts as a new app and must be granted again.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PACKAGE_DIR="$(dirname "$SCRIPT_DIR")"
configuration=release
identity="-"
while [[ $# -gt 0 ]]; do
    case "$1" in
        --debug) configuration=debug; shift ;;
        --sign) [[ $# -ge 2 ]] || { echo "build-app: --sign needs a value" >&2; exit 2; }; identity="$2"; shift 2 ;;
        -h|--help) sed -n '2,8p' "$0"; exit 0 ;;
        *) echo "build-app: unknown option $1" >&2; exit 2 ;;
    esac
done

version="$(sed -n 's/.*static let string = "\(.*\)".*/\1/p' "$PACKAGE_DIR/Sources/DreamaHostCore/Version.swift")"
bundle_id="$(sed -n 's/.*static let bundleIdentifier = "\(.*\)".*/\1/p' "$PACKAGE_DIR/Sources/DreamaHostCore/Version.swift")"
[[ -n "$version" && -n "$bundle_id" ]] || { echo "build-app: cannot read Version.swift" >&2; exit 1; }

cd "$PACKAGE_DIR"
swift build -c "$configuration" --product DreamaHost
bin_dir="$(swift build -c "$configuration" --show-bin-path)"

app="$PACKAGE_DIR/build/Dreama Host.app"
rm -rf "$app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp "$bin_dir/DreamaHost" "$app/Contents/MacOS/DreamaHost"
# the strings go straight into Contents/Resources (L10n looks there first); a SwiftPM resource
# bundle at the app root would break the code signature
cp -R "$PACKAGE_DIR/Sources/DreamaHostCore/Resources/zh-Hans.lproj" "$app/Contents/Resources/"

cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleDevelopmentRegion</key><string>zh-Hans</string>
    <key>CFBundleExecutable</key><string>DreamaHost</string>
    <key>CFBundleIdentifier</key><string>${bundle_id}</string>
    <key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
    <key>CFBundleName</key><string>Dreama Host</string>
    <key>CFBundleDisplayName</key><string>Dreama Host</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>CFBundleShortVersionString</key><string>${version}</string>
    <key>CFBundleVersion</key><string>${version}</string>
    <key>CFBundleLocalizations</key><array><string>zh-Hans</string></array>
    <key>LSMinimumSystemVersion</key><string>13.0</string>
    <key>LSUIElement</key><true/>
    <key>NSHighResolutionCapable</key><true/>
    <key>NSLocalNetworkUsageDescription</key><string>Dreama Host 通过局域网把画面、声音和深度发给头显。</string>
    <key>NSBonjourServices</key><array><string>_dreama-host._tcp</string></array>
</dict>
</plist>
PLIST

codesign --force --sign "$identity" --timestamp=none --options runtime "$app"
codesign --verify --strict "$app"
echo "build-app: $app ($version, $bundle_id, signed: $identity)"
