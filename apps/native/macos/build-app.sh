#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MACOS_DIR="$ROOT/macos"
BUILD_DIR="$MACOS_DIR/build"
APP_DIR="$BUILD_DIR/tldraw-home.app"
ICON_PNG="$ROOT/ios/Drawshell/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png"

# Build release binary via SwiftPM (uses local ios/WrapperCore; no network).
EXTRA_FLAGS=()
if [[ "${DRAWSHELL_WEB_INSPECTOR:-NO}" == "YES" ]]; then
  EXTRA_FLAGS+=(-Xswiftc -DDRAWSHELL_INSPECTABLE)
fi

swift build --package-path "$MACOS_DIR" -c release ${EXTRA_FLAGS[@]+"${EXTRA_FLAGS[@]}"}
BIN="$(swift build --package-path "$MACOS_DIR" -c release --show-bin-path)/DrawshellMac"

rm -rf "$APP_DIR"
mkdir -p "$APP_DIR/Contents/MacOS" "$APP_DIR/Contents/Resources"

cp "$BIN" "$APP_DIR/Contents/MacOS/tldraw-home"
cp "$MACOS_DIR/Info.plist" "$APP_DIR/Contents/Info.plist"
cp "$ROOT/shared/PageScripts/draw-pens.js" "$APP_DIR/Contents/Resources/draw-pens.js"

# Build macOS AppIcon.icns with standard Big Sur+ squircle inset & subtle shadow from AppIcon-1024.png.
ICONSET="$BUILD_DIR/AppIcon.iconset"
rm -rf "$ICONSET"
mkdir -p "$ICONSET"

swift - "$ICON_PNG" "$ICONSET" <<'SWIFT'
import Foundation
import CoreGraphics
import ImageIO
import UniformTypeIdentifiers

let srcPath = CommandLine.arguments[1]
let outDir = CommandLine.arguments[2]

guard let srcData = CGDataProvider(filename: srcPath),
      let srcImg = CGImage(pngDataProviderSource: srcData, decode: nil, shouldInterpolate: true, intent: .defaultIntent)
else { fatalError("Failed to read \(srcPath)") }

let cs = CGColorSpace(name: CGColorSpace.sRGB)!
let specs: [(String, Int)] = [
    ("icon_16x16.png", 16),
    ("icon_16x16@2x.png", 32),
    ("icon_32x32.png", 32),
    ("icon_32x32@2x.png", 64),
    ("icon_128x128.png", 128),
    ("icon_128x128@2x.png", 256),
    ("icon_256x256.png", 256),
    ("icon_256x256@2x.png", 512),
    ("icon_512x512.png", 512),
    ("icon_512x512@2x.png", 1024),
]

for (name, px) in specs {
    guard let ctx = CGContext(
        data: nil,
        width: px,
        height: px,
        bitsPerComponent: 8,
        bytesPerRow: 0,
        space: cs,
        bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
    ) else { fatalError("CGContext failed") }

    ctx.interpolationQuality = .high
    let s = CGFloat(px)
    // Apple macOS icon grid: ~80.5% tile centered inside canvas with ~22.37% corner radius and soft shadow.
    let inset = s * (100.0 / 1024.0)
    let tile = CGRect(x: inset, y: inset, width: s - inset * 2, height: s - inset * 2)
    let radius = tile.width * 0.2237
    let clipPath = CGPath(roundedRect: tile, cornerWidth: radius, cornerHeight: radius, transform: nil)

    // Soft ambient shadow
    ctx.saveGState()
    ctx.setShadow(
        offset: CGSize(width: 0, height: -s * 0.012),
        blur: s * 0.028,
        color: CGColor(colorSpace: cs, components: [0, 0, 0, 0.34])!
    )
    ctx.addPath(clipPath)
    ctx.setFillColor(CGColor(colorSpace: cs, components: [0.85, 0.3, 0.18, 1])!)
    ctx.fillPath()
    ctx.restoreGState()

    // Draw the crisp artwork clipped to the rounded squircle
    ctx.saveGState()
    ctx.addPath(clipPath)
    ctx.clip()
    ctx.draw(srcImg, in: tile)
    ctx.restoreGState()

    guard let outImg = ctx.makeImage() else { fatalError("makeImage failed") }
    let outURL = URL(fileURLWithPath: outDir).appendingPathComponent(name)
    guard let dest = CGImageDestinationCreateWithURL(outURL as CFURL, UTType.png.identifier as CFString, 1, nil) else {
        fatalError("CGImageDestination failed")
    }
    CGImageDestinationAddImage(dest, outImg, nil)
    guard CGImageDestinationFinalize(dest) else { fatalError("finalize failed") }
}
SWIFT

iconutil -c icns "$ICONSET" -o "$APP_DIR/Contents/Resources/AppIcon.icns"
rm -rf "$ICONSET"

# Local ad-hoc signature so macOS runs it cleanly without 7-day expiry.
codesign --force --deep --sign - "$APP_DIR"

echo "Built $APP_DIR"
