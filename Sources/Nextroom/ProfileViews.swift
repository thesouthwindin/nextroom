import SwiftUI

struct AvatarView: View {
    let name: String
    let color: Int
    var size: CGFloat = 28
    var online = false

    var body: some View {
        let base = Palette.color(color)
        Text(Profile.initials(name))
            .font(.system(size: size * 0.45, weight: .semibold))
            .foregroundStyle(.white)
            .frame(width: size, height: size)
            .background(Circle().fill(LinearGradient(colors: [base, base.opacity(0.7)], startPoint: .top, endPoint: .bottom)))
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

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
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
    @State private var openAtLogin = true

    var body: some View {
        let firstRun = model.profile == nil
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                AvatarView(name: name.isEmpty ? "?" : name, color: color, size: 44)
                Text(firstRun ? "Your local profile" : "You’re offline").font(.title2.bold())
                ProfileFields(name: $name, color: $color)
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
        }
    }
}

struct EditProfileSheet: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var color = 0

    var body: some View {
        VStack(alignment: .leading, spacing: 14) {
            Text("Edit Profile").font(.title3.bold())
            ProfileFields(name: $name, color: $color)
            HStack {
                Spacer()
                Button("Cancel") { dismiss() }.keyboardShortcut(.cancelAction)
                Button("Save") { model.updateProfile(Profile(name: name, color: color)); dismiss() }
                    .keyboardShortcut(.defaultAction)
                    .disabled(!Profile.isValid(name))
            }
        }
        .padding(20)
        .frame(width: 320)
        .onAppear { if let p = model.profile { name = p.name; color = p.color } }
    }
}
