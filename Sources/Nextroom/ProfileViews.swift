import SwiftUI

import UniformTypeIdentifiers

/// Profile photos: a small square JPEG, so it fits one control frame (16 KiB) after base64.
enum Avatar {
    static let maxBytes = 10_000

    /// A peer's photo is accepted only if it is small and decodes as an image.
    static func checked(_ data: Data) -> Data? {
        guard data.count <= maxBytes, let rep = NSBitmapImageRep(data: data), rep.pixelsWide <= 256, rep.pixelsHigh <= 256 else { return nil }
        return data
    }

    /// Centre square of the picked image, 96 px, JPEG at the best quality that fits.
    static func make(from url: URL) -> Data? {
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                                                       kCGImageSourceCreateThumbnailWithTransform: true,
                                                                       kCGImageSourceThumbnailMaxPixelSize: 512] as CFDictionary) else { return nil }
        let side = min(image.width, image.height)
        guard let square = image.cropping(to: CGRect(x: (image.width - side) / 2, y: (image.height - side) / 2, width: side, height: side)),
              let ctx = CGContext(data: nil, width: 96, height: 96, bitsPerComponent: 8, bytesPerRow: 0,
                                  space: CGColorSpace(name: CGColorSpace.sRGB)!, bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue) else { return nil }
        ctx.interpolationQuality = .high
        ctx.draw(square, in: CGRect(x: 0, y: 0, width: 96, height: 96))
        guard let small = ctx.makeImage() else { return nil }
        let rep = NSBitmapImageRep(cgImage: small)
        for q in [0.85, 0.7, 0.5, 0.3] {
            if let data = rep.representation(using: .jpeg, properties: [.compressionFactor: q]), data.count <= maxBytes { return data }
        }
        return nil
    }

    static func pick() -> Data? {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.image]
        panel.message = "Choose a profile photo"
        return panel.runModal() == .OK ? panel.url.flatMap(make) : nil
    }
}

struct AvatarView: View {
    @Environment(AppModel.self) private var model
    let name: String
    let color: Int
    /// Whose photo to show: an install ID, this Mac's own, or none (initials only).
    var id: String?
    var photo: Data?
    var size: CGFloat = 28
    var online = false

    var body: some View {
        let base = Palette.color(color)
        let data = photo ?? id.flatMap { $0 == model.installID ? model.photo : model.avatars[$0] }
        Text(Profile.initials(name))
            .font(.system(size: size * 0.45, weight: .semibold))
            .foregroundStyle(.white)
            .frame(width: size, height: size)
            .background(Circle().fill(LinearGradient(colors: [base, base.opacity(0.7)], startPoint: .top, endPoint: .bottom)))
            .overlay {
                if let data, let image = NSImage(data: data) {
                    Image(nsImage: image).resizable().scaledToFill().frame(width: size, height: size).clipShape(Circle())
                }
            }
            .overlay(alignment: .bottomTrailing) {
                if online {
                    Circle().fill(Palette.online)
                        .frame(width: size * 0.3, height: size * 0.3)
                        .overlay(Circle().stroke(Color.black.opacity(0.6), lineWidth: 1.5))
                }
            }
            .accessibilityHidden(true)
    }
}

struct ProfileFields: View {
    @Binding var name: String
    @Binding var color: Int
    @Binding var photo: Data?

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 12) {
                AvatarView(name: name.isEmpty ? "?" : name, color: color, photo: photo, size: 44)
                Button(photo == nil ? "Add Photo…" : "Change Photo…") { if let p = Avatar.pick() { photo = p } }
                if photo != nil { Button("Remove") { photo = nil } }
            }
            .padding(.bottom, 6)
            Text("Display name").font(.callout).foregroundStyle(.secondary)
            TextField("Display name", text: $name)
                .textFieldStyle(.roundedBorder)
                .onChange(of: name) { if name.count > 32 { name = String(name.prefix(32)) } }
            Text("Profile colour").font(.callout).foregroundStyle(.secondary).padding(.top, 6)
            HStack(spacing: 10) {
                ForEach(Palette.profile.indices, id: \.self) { i in
                    Button { color = i } label: {
                        Circle().fill(Palette.profile[i]).frame(width: 24, height: 24)
                            .overlay { if color == i { Image(systemName: "checkmark").font(.caption.bold()).foregroundStyle(.black.opacity(0.7)) } }
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(Palette.names[i])
                    .accessibilityAddTraits(color == i ? .isSelected : [])
                }
            }
        }
    }
}

/// First run, and the offline screen afterwards.
struct ProfileSetupView: View {
    @Environment(AppModel.self) private var model
    @State private var name = ""
    @State private var color = 0
    @State private var photo: Data?
    @State private var openAtLogin = true

    var body: some View {
        let firstRun = model.profile == nil
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text(firstRun ? "Your local profile" : "You’re offline").font(.title2.bold())
                ProfileFields(name: $name, color: $color, photo: $photo)
                Text("People using Nextroom on this network can see your name and join the group chat.")
                    .font(.callout).foregroundStyle(.secondary)
                if model.identityFailed {
                    Label("Nextroom couldn’t create its secure device identity in your Keychain. Try again, or check Keychain Access.",
                          systemImage: "exclamationmark.triangle")
                        .font(.callout).foregroundStyle(.orange)
                }
                HStack {
                    if firstRun { Toggle("Open at login", isOn: $openAtLogin) }
                    Spacer()
                    Button("Go online") {
                        model.photo = photo
                        model.goOnline(Profile(name: name, color: color), openAtLogin: firstRun ? openAtLogin : nil)
                    }
                    .buttonStyle(.borderedProminent)
                    .keyboardShortcut(.defaultAction)
                    .disabled(!Profile.isValid(name))
                }
            }
            .padding(24)
            .frame(maxWidth: 400)
            .frame(maxWidth: .infinity)
        }
        .background(Palette.chat)
        .onAppear {
            if let p = model.profile { name = p.name; color = p.color }
            photo = model.photo
        }
    }
}

struct EditProfileSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var color = 0
    @State private var photo: Data?

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("Edit Profile").font(.title3.bold())
            ProfileFields(name: $name, color: $color, photo: $photo)
            HStack {
                Spacer()
                Button("Cancel") { dismiss() }.keyboardShortcut(.cancelAction)
                Button("Save") {
                    model.updateProfile(Profile(name: name, color: color))
                    if model.photo != photo { model.photo = photo }
                    dismiss()
                }
                    .keyboardShortcut(.defaultAction)
                    .disabled(!Profile.isValid(name))
            }
        }
        .padding(20)
        .frame(width: 320)
        .onAppear { if let p = model.profile { name = p.name; color = p.color }; photo = model.photo }
    }
}
