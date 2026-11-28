// Draws Drawshell's app icon: an original, plain glyph (one pen stroke and a dot on a solid
// field). It uses no tldraw artwork. Run from the repository root:
//
//   swift ios/tools/make-app-icon.swift ios/Drawshell/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png
//
// Output: a 1024x1024 opaque sRGB PNG. iOS applies the rounded mask itself.

import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

let arguments = CommandLine.arguments
guard arguments.count == 2 else {
    FileHandle.standardError.write(Data("usage: make-app-icon.swift <output.png>\n".utf8))
    exit(2)
}

let size = 1024
let colorSpace = CGColorSpace(name: CGColorSpace.sRGB)!
guard let context = CGContext(
    data: nil, width: size, height: size, bitsPerComponent: 8, bytesPerRow: 0,
    space: colorSpace, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue
) else { exit(1) }

func color(_ r: CGFloat, _ g: CGFloat, _ b: CGFloat) -> CGColor {
    CGColor(colorSpace: colorSpace, components: [r / 255, g / 255, b / 255, 1])!
}

// Field: deep slate blue.
context.setFillColor(color(36, 62, 99))
context.fill(CGRect(x: 0, y: 0, width: size, height: size))

// One loose pen stroke, bottom left to top right (CoreGraphics origin is bottom left).
let stroke = CGMutablePath()
stroke.move(to: CGPoint(x: 250, y: 330))
stroke.addCurve(to: CGPoint(x: 520, y: 560), control1: CGPoint(x: 300, y: 620), control2: CGPoint(x: 420, y: 300))
stroke.addCurve(to: CGPoint(x: 770, y: 690), control1: CGPoint(x: 600, y: 770), control2: CGPoint(x: 700, y: 520))
context.addPath(stroke)
context.setStrokeColor(color(248, 246, 240))
context.setLineWidth(84)
context.setLineCap(.round)
context.setLineJoin(.round)
context.strokePath()

// A dot, like a pen just lifted.
context.setFillColor(color(255, 196, 87))
context.fillEllipse(in: CGRect(x: 700, y: 250, width: 120, height: 120))

guard let image = context.makeImage(),
      let destination = CGImageDestinationCreateWithURL(
          URL(fileURLWithPath: arguments[1]) as CFURL, UTType.png.identifier as CFString, 1, nil
      )
else { exit(1) }
CGImageDestinationAddImage(destination, image, nil)
exit(CGImageDestinationFinalize(destination) ? 0 : 1)
