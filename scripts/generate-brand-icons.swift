#!/usr/bin/env swift
// Run on macOS: swift scripts/generate-brand-icons.swift [--preview /tmp/lework.png]
// Use the approved SVGs for the README, Apple icons and Android legacy launchers.
// Compose and Android adaptive vectors retain their native rendering paths.
import AppKit
import ImageIO
import UniformTypeIdentifiers

let repoRoot = URL(fileURLWithPath: CommandLine.arguments[0]).standardizedFileURL
    .deletingLastPathComponent().deletingLastPathComponent().path
let sRGB = CGColorSpace(name: CGColorSpace.sRGB)!

func artwork(_ suffix: String = "", fullBleed: Bool = false) throws -> NSImageRep {
    let url = URL(fileURLWithPath: "\(repoRoot)/assets/brand/lework-logo\(suffix).svg")
    var data = try Data(contentsOf: url)
    if fullBleed {
        // Extend only the background under the system mask. Do not scale the letterform.
        let doc = try XMLDocument(data: data)
        guard let tile = try doc.nodes(forXPath: "/*/*[@fill='url(#pine)']").first as? XMLElement,
              let path = tile.attribute(forName: "d") else {
            fatalError("Missing pine background in \(url.path)")
        }
        path.stringValue = "M0 0H128V128H0Z"
        data = doc.xmlData
    }
    guard let image = NSImage(data: data)?.representations.first else { fatalError("Cannot render \(url.path)") }
    return image
}

let standard = try artwork()
let small = try artwork("-32")
let micro = try artwork("-16")
let square = try artwork(fullBleed: true)

func bitmap(_ size: Int, opaque: Bool = false) -> CGContext {
    let alpha: CGImageAlphaInfo = opaque ? .noneSkipLast : .premultipliedLast
    return CGContext(data: nil, width: size, height: size, bitsPerComponent: 8,
                     bytesPerRow: 0, space: sRGB, bitmapInfo: alpha.rawValue)!
}

func draw(_ image: NSImageRep, in rect: CGRect, on ctx: CGContext) {
    NSGraphicsContext.saveGraphicsState()
    defer { NSGraphicsContext.restoreGraphicsState() }
    NSGraphicsContext.current = NSGraphicsContext(cgContext: ctx, flipped: false)
    guard image.draw(in: rect) else { fatalError("Cannot draw SVG") }
}

func renderFullBleed(size: Int) -> CGImage {
    let ctx = bitmap(size, opaque: true)
    draw(square, in: CGRect(x: 0, y: 0, width: size, height: size), on: ctx)
    return ctx.makeImage()!
}

func renderMacOsSquircle(size: Int) -> CGImage {
    let ctx = bitmap(size)
    let side = CGFloat(size)
    let inset = side * 100 / 1024 // 824/1024 Dock tile, with room for the shadow
    let rect = CGRect(x: 0, y: 0, width: side, height: side).insetBy(dx: inset, dy: inset)
    ctx.setShadow(offset: CGSize(width: 0, height: -side * 0.02), blur: side * 0.042,
                  color: CGColor(gray: 0, alpha: 0.35))
    ctx.beginTransparencyLayer(auxiliaryInfo: nil)
    draw(size <= 16 ? micro : size <= 32 ? small : standard, in: rect, on: ctx)
    ctx.endTransparencyLayer()
    return ctx.makeImage()!
}

func renderAndroidLegacy(size: Int, circular: Bool) -> CGImage {
    let ctx = bitmap(size)
    let pad = CGFloat(size) * 0.04
    let rect = CGRect(x: 0, y: 0, width: size, height: size).insetBy(dx: pad, dy: pad)
    if circular {
        ctx.addEllipse(in: rect)
        ctx.clip()
    }
    draw(circular ? square : standard, in: rect, on: ctx)
    return ctx.makeImage()!
}

func savePng(_ image: CGImage, to path: String) {
    let url = URL(fileURLWithPath: path)
    try? FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
    guard let dest = CGImageDestinationCreateWithURL(url as CFURL, UTType.png.identifier as CFString, 1, nil) else {
        fatalError("Failed to create PNG destination at \(path)")
    }
    CGImageDestinationAddImage(dest, image, nil)
    guard CGImageDestinationFinalize(dest) else {
        fatalError("Failed to write PNG at \(path)")
    }
}

// 1. Follow the actual iPhone, iPad (including 83.5 pt) and App Store catalog slots.
struct IconCatalog: Decodable {
    struct Slot: Decodable {
        let filename: String
        let size: String
        let scale: String
    }
    let images: [Slot]
}

let iosIconDir = "\(repoRoot)/app/iosApp/iosApp/Assets.xcassets/AppIcon.appiconset"
let catalog = try JSONDecoder().decode(IconCatalog.self, from: Data(contentsOf:
    URL(fileURLWithPath: "\(iosIconDir)/Contents.json")))
for slot in catalog.images {
    let sides = slot.size.split(separator: "x")
    guard sides.count == 2, sides[0] == sides[1], let points = Double(sides[0]),
          slot.scale.hasSuffix("x"), let scale = Double(slot.scale.dropLast()),
          let pixels = Int(exactly: points * scale), pixels > 0 else {
        fatalError("Invalid icon slot \(slot.filename)")
    }
    savePng(renderFullBleed(size: pixels), to: "\(iosIconDir)/\(slot.filename)")
}
print("Generated \(catalog.images.count) iOS AppIcon assets in \(iosIconDir)")

// 2. Android legacy mipmap PNGs (all 5 densities, both square-squircle & circular)
let androidResDir = "\(repoRoot)/app/androidApp/src/main/res"
let androidDensities: [(String, Int)] = [
    ("mdpi", 48),
    ("hdpi", 72),
    ("xhdpi", 96),
    ("xxhdpi", 144),
    ("xxxhdpi", 192),
]
for (density, px) in androidDensities {
    savePng(renderAndroidLegacy(size: px, circular: false), to: "\(androidResDir)/mipmap-\(density)/ic_launcher.png")
    savePng(renderAndroidLegacy(size: px, circular: true), to: "\(androidResDir)/mipmap-\(density)/ic_launcher_round.png")
}
print("Generated Android mipmap PNGs across 5 densities in \(androidResDir)")

// 3. macOS .icns (Apple HIG squircle, standard PNG-embedded ICNS chunks for all Retina sizes)
let desktopResDir = "\(repoRoot)/app/desktopApp/src/jvmMain/resources"
try FileManager.default.createDirectory(atPath: desktopResDir, withIntermediateDirectories: true)
let icnsPath = "\(desktopResDir)/Lework.icns"

func encodePngData(_ image: CGImage) -> Data {
    let data = NSMutableData()
    guard let dest = CGImageDestinationCreateWithData(data as CFMutableData, UTType.png.identifier as CFString, 1, nil) else {
        fatalError("Failed to create in-memory PNG encoder")
    }
    CGImageDestinationAddImage(dest, image, nil)
    guard CGImageDestinationFinalize(dest) else {
        fatalError("Failed to encode PNG bytes")
    }
    return data as Data
}

// Standard Apple ICNS type codes embedding lossless PNGs for 16..1024px (1x & 2x Retina)
let icnsChunks: [(String, Int)] = [
    ("icp4", 16),   // 16x16 @1x
    ("ic11", 32),   // 16x16 @2x
    ("icp5", 32),   // 32x32 @1x
    ("ic12", 64),   // 32x32 @2x
    ("ic07", 128),  // 128x128 @1x
    ("ic13", 256),  // 128x128 @2x
    ("ic08", 256),  // 256x256 @1x
    ("ic14", 512),  // 256x256 @2x
    ("ic09", 512),  // 512x512 @1x
    ("ic10", 1024), // 512x512 @2x
]
var pngBySize: [Int: Data] = [:]
var body = Data()
for (fourCC, px) in icnsChunks {
    let png = pngBySize[px] ?? {
        let d = encodePngData(renderMacOsSquircle(size: px))
        pngBySize[px] = d
        return d
    }()
    let tag = fourCC.data(using: .ascii)!
    var chunkLen = UInt32(8 + png.count).bigEndian
    body.append(tag)
    withUnsafeBytes(of: &chunkLen) { body.append(contentsOf: $0) }
    body.append(png)
}
var icnsData = Data("icns".utf8)
var totalLen = UInt32(8 + body.count).bigEndian
withUnsafeBytes(of: &totalLen) { icnsData.append(contentsOf: $0) }
icnsData.append(body)
try icnsData.write(to: URL(fileURLWithPath: icnsPath))
print("Generated macOS icon bundle: \(icnsPath) (\(icnsData.count) bytes)")

// 4. Optional preview sheet for visual inspection / PR review
if let idx = CommandLine.arguments.firstIndex(of: "--preview"), idx + 1 < CommandLine.arguments.count {
    let previewPath = CommandLine.arguments[idx + 1]
    let W = 1600, H = 760
    let cs = CGColorSpaceCreateDeviceRGB()
    let ctx = CGContext(data: nil, width: W, height: H, bitsPerComponent: 8, bytesPerRow: 0, space: cs, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
    ctx.setFillColor(NSColor(srgbRed: 0.06, green: 0.08, blue: 0.09, alpha: 1).cgColor)
    ctx.fill(CGRect(x: 0, y: 0, width: W, height: H))

    let macImg = renderMacOsSquircle(size: 1024)
    let iosImg = renderFullBleed(size: 1024)

    // Dark macOS Dock tile
    ctx.draw(macImg, in: CGRect(x: 60, y: 150, width: 460, height: 460))
    // Light macOS wallpaper card
    let lightCard = CGRect(x: 560, y: 130, width: 480, height: 500)
    ctx.saveGState()
    ctx.addPath(CGPath(roundedRect: lightCard, cornerWidth: 36, cornerHeight: 36, transform: nil))
    ctx.setFillColor(NSColor(srgbRed: 0.92, green: 0.91, blue: 0.88, alpha: 1).cgColor)
    ctx.fillPath()
    ctx.draw(macImg, in: CGRect(x: 580, y: 150, width: 440, height: 440))
    ctx.restoreGState()
    // Android circle adaptive preview
    let circleRect = CGRect(x: 1120, y: 360, width: 320, height: 320)
    ctx.saveGState()
    ctx.addEllipse(in: circleRect)
    ctx.clip()
    ctx.draw(iosImg, in: circleRect)
    ctx.restoreGState()
    // Multi-size Dock scale checks
    ctx.draw(macImg, in: CGRect(x: 1120, y: 160, width: 128, height: 128))
    ctx.draw(macImg, in: CGRect(x: 1280, y: 192, width: 64, height: 64))
    ctx.draw(renderMacOsSquircle(size: 32), in: CGRect(x: 1376, y: 208, width: 32, height: 32))
    ctx.draw(renderMacOsSquircle(size: 16), in: CGRect(x: 1440, y: 216, width: 16, height: 16))

    savePng(ctx.makeImage()!, to: previewPath)
    print("Generated brand preview sheet: \(previewPath)")
}
