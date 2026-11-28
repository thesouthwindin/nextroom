#!/usr/bin/env swift
// Draws the Nextroom mark (an open doorway with a speech-bubble tail) into
// AppIcon.icns and the two menu bar template glyphs. Run from Nextroom/: ./Resources/make-icon.swift
import AppKit

let out = URL(fileURLWithPath: "Resources")

/// The mark in a 1024-unit square, y up.
func mark(in rect: CGRect) -> (body: NSBezierPath, knob: NSBezierPath) {
    let s = rect.width / 1024
    func p(_ x: CGFloat, _ y: CGFloat) -> NSPoint { NSPoint(x: rect.minX + (x + 38) * s, y: rect.minY + y * s) }
    let body = NSBezierPath()
    body.move(to: p(352, 250))
    body.line(to: p(672, 250))
    body.line(to: p(672, 600))
    body.appendArc(withCenter: p(512, 600), radius: 160 * s, startAngle: 0, endAngle: 180)
    body.line(to: p(352, 330))
    body.line(to: p(276, 196)) // bubble tail
    body.close()
    let knob = NSBezierPath(ovalIn: NSRect(origin: p(596, 404), size: NSSize(width: 52 * s, height: 52 * s)))
    return (body, knob)
}

func png(_ size: Int, _ draw: (CGRect) -> Void) -> Data {
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: size, pixelsHigh: size, bitsPerSample: 8,
                               samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB,
                               bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
    draw(CGRect(x: 0, y: 0, width: size, height: size))
    NSGraphicsContext.restoreGraphicsState()
    return rep.representation(using: .png, properties: [:])!
}

func appIcon(_ r: CGRect) {
    let s = r.width / 1024
    let tile = NSBezierPath(roundedRect: r.insetBy(dx: 100 * s, dy: 100 * s), xRadius: 185 * s, yRadius: 185 * s)
    NSGradient(starting: NSColor(red: 0.62, green: 0.53, blue: 0.95, alpha: 1),
               ending: NSColor(red: 0.30, green: 0.23, blue: 0.52, alpha: 1))!.draw(in: tile, angle: -90)
    // Warm light spilling from the doorway.
    let (body, knob) = mark(in: r)
    NSGraphicsContext.saveGraphicsState()
    let shadow = NSShadow()
    shadow.shadowColor = NSColor(red: 1, green: 0.85, blue: 0.55, alpha: 0.55)
    shadow.shadowBlurRadius = 60 * s
    shadow.set()
    NSColor(white: 1, alpha: 1).setFill()
    body.fill()
    NSGraphicsContext.restoreGraphicsState()
    NSColor(red: 0.35, green: 0.29, blue: 0.47, alpha: 1).setFill()
    knob.fill()
}

func glyph(alpha: CGFloat) -> (CGRect) -> Void {
    { r in
        // Crop to the mark so it fills the menu bar height.
        let (body, knob) = mark(in: CGRect(x: -230 / 564 * r.width, y: -196 / 564 * r.height,
                                           width: r.width * 1024 / 564, height: r.height * 1024 / 564))
        NSColor(white: 0, alpha: alpha).setFill()
        body.fill()
        NSGraphicsContext.current?.compositingOperation = .clear
        knob.fill()
    }
}

let iconset = out.appending(path: "AppIcon.iconset")
try? FileManager.default.removeItem(at: iconset)
try! FileManager.default.createDirectory(at: iconset, withIntermediateDirectories: true)
for base in [16, 32, 128, 256, 512] {
    try! png(base, appIcon).write(to: iconset.appending(path: "icon_\(base)x\(base).png"))
    try! png(base * 2, appIcon).write(to: iconset.appending(path: "icon_\(base)x\(base)@2x.png"))
}
let iconutil = Process()
iconutil.executableURL = URL(fileURLWithPath: "/usr/bin/iconutil")
iconutil.arguments = ["-c", "icns", iconset.path, "-o", out.appending(path: "AppIcon.icns").path]
try! iconutil.run(); iconutil.waitUntilExit()
try? FileManager.default.removeItem(at: iconset)

// 18 pt at 2x; the app loads these as template images.
try! png(36, glyph(alpha: 1)).write(to: out.appending(path: "MenuBarIcon.png"))
print("Wrote AppIcon.icns and MenuBarIcon.png")
