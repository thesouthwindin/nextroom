<p align="center">
  <img src="docs/icon.png" width="128" height="128" alt="Nextroom icon">
</p>

<h1 align="center">Nextroom</h1>

<p align="center">
  Chat and send big files to the Macs around you, over your own network.<br>
  No account, no server, no internet.
</p>

<p align="center">
  <a href="https://github.com/thesouthwindin/nextroom/releases/latest"><b>Download for Mac</b></a> ·
  <a href="https://thesouthwindin.github.io/nextroom/">Website</a> ·
  <a href="CHANGELOG.md">What’s new</a>
</p>

---

Nextroom is a small, native macOS app for people who share a space, like a flat, a studio or an
edit suite. Open it and everyone on the same Wi-Fi or Ethernet shows up. Talk to the whole room or to one
person, and hand over files and entire project folders without a USB drive, a cloud upload or a
shared server.

Built by **Amal Manoj**. Free for everyone to use and build. Not for resale (see [License](#license)).

## What it does

- **Finds people nearby on its own.** Bonjour discovery on the local network. Nothing to set up.
- **Profiles with photos.** A name, a colour, and an optional photo.
- **Room chat and direct chat.** Delivery receipts ("Delivered to 2 of 3"), retry, unread counts.
  Messages live in memory only and are gone when you quit.
- **Voice for game night.** A voice room in the room chat, 1:1 calls, and *Broadcast* to talk to
  everyone at once without them answering. WebRTC audio (Opus, adaptive jitter buffer, loss
  concealment) with Apple's echo cancellation and noise suppression, Mac to Mac with no servers.
  Pick your microphone in Settings. You join muted, the microphone is off whenever you're muted, and a global mute shortcut
  (⌃⌥M) works over full-screen games.
- **Sends anything, any size.** Drop files or folders on a person, a chat, or the menu bar icon, or
  right-click in Finder › *Share with Nextroom*.
- **Keeps projects intact.** Folder structure, empty folders, Finder tags, extended attributes,
  permissions (apps and scripts stay runnable) and links inside the project all arrive as sent.
- **Never leaves half a copy.** Data is checked with SHA-256 every 8 MiB and written to a hidden
  staging folder; the finished item appears in one step. Transfers pause and resume where they
  stopped, even after a restart.
- **Fast.** Several connections at once on Ethernet and through the router, LZ4 compression for
  data that shrinks, and a direct Mac-to-Mac Wi-Fi link (the kind AirDrop uses) when that's quicker.
  A built-in speed test shows what your network can carry, in Mbps.
- **Keeps itself up to date.** Signed in-app updates with Sparkle: one click to install and relaunch.
- **Stays out of the way.** Lives in the menu bar when its window is closed, pops a mini chat for
  new messages, plays gentle sounds, can start at login.

## Private by design

- Everything stays on your local network. There is no Nextroom server and no analytics.
- Every connection is mutual **TLS 1.3** (voice is WebRTC, set up over those links, so its DTLS keys are as trusted as chat). Each Mac has its own key; the first time two Macs meet,
  each pins the other's key, and you're warned if it ever changes.
- Chat history is never written to disk.

## Install

1. Download `Nextroom-x.y.z.zip` from the [latest release](https://github.com/thesouthwindin/nextroom/releases/latest)
   and unzip it.
2. Move **Nextroom.app** to Applications.
3. The first time you open it, macOS will say it can't check the app for malicious software,
   because Nextroom isn't notarized by Apple. Open **System Settings › Privacy & Security**, scroll
   down and click **Open Anyway** next to the Nextroom message. You only do this once per version.
4. Allow **Local Network** access when asked; that's how Nextroom finds the other Macs.
   For voice, allow the **Microphone** the first time you unmute.

From 1.2.0 on, Nextroom updates itself: it offers new versions and installs them in one click
(*Check for Updates…* in the menu bar's ⋯ menu or Settings).

Requires **macOS 26** or later. Everyone you want to reach needs Nextroom running on the same network.

### Android

The same release has `Nextroom-x.y.z.apk`: chat, files both ways and calls with the Macs on your
Wi-Fi (no broadcasts). Open it on the phone and allow your browser to install unknown apps when
asked. After that, Nextroom checks GitHub once a day while it's open and offers new versions; the
first update asks you to let Nextroom install apps. Needs Android 10 or later on a 64-bit ARM phone.
With Settings › Stay connected (on by default) the phone gets messages and calls with the app
closed; Android shows a small "Online for messages and calls" notice for that, which you can swipe
away. There's no push server, so the phone and the Macs need to be on the same Wi-Fi.

### Updating

Download the new release and replace the app in Applications. Your profile, pinned keys and
paused transfers carry over. Both Macs should run the same version for transfers.

## Build it yourself

You need Xcode 26 (Swift 6.2) on macOS 26.

```bash
git clone https://github.com/thesouthwindin/nextroom.git
cd nextroom
./build.sh                 # builds and signs build/Nextroom.app
open build/Nextroom.app
```

```bash
swift test                 # unit tests
```

Without a signing certificate `build.sh` signs the app ad hoc. That's fine: Nextroom keeps its
identity inside its own sandbox container, not the Keychain, so rebuilds never ask for your password.

To try two copies on one Mac, start `open -n build/Nextroom.app --args --instance A`, then the same
with `--instance B` a few seconds later.

## How it works

| Part | Where |
|---|---|
| Discovery, chat link, pinning | `AppModel+Network.swift`, `Wire.swift`, `Identity.swift` |
| Transfers (sender, receiver, lanes, resume) | `TransferEngine.swift`, `TransferWire.swift`, `TransferJobs.swift` |
| Offers, Finder service, drops | `FileOffers.swift` |
| Speed test and direct Wi-Fi link | `SpeedTest.swift` |
| Interface | `MainViews.swift`, `ChatView.swift`, `TransferViews.swift`, `MenuBarViews.swift`, `MiniChat.swift` |

Each transfer opens its own TLS connections. The sender streams a manifest of the tree, the
receiver answers with a resume point, then numbered frames go out on whichever connection is least
busy and the receiver puts them back in order. Every verified 8 MiB chunk is acknowledged, which
also bounds memory, and progress is checkpointed so a pause loses at most one window.

`bench/` holds the benchmark scripts used while tuning (`bench/README.md`).

## Releases and versions

Every release has a version (e.g. `1.2.0`) and a build number that goes up by one each time. Both
are in `Resources/Info.plist` and listed in the [changelog](CHANGELOG.md). Maintainers publish a
release with:

```bash
./release.sh 1.2.0
```

It checks that the work is committed and that `CHANGELOG.md` has a `## 1.2.0` section, bumps the
version and build number, runs the tests, builds, zips the app, signs the zip and writes the update
feed (`docs/appcast.xml`, served by GitHub Pages), tags `v1.2.0`, pushes, and creates the GitHub
release with the zip attached. Signing needs the EdDSA private key in the maintainer's Keychain
(made once with Sparkle's `generate_keys`); forks must make their own key and replace
`SUPublicEDKey` and `SUFeedURL` in `Resources/Info.plist`.

## Contributing

Issues and pull requests are welcome. Keep changes small and focused, run `swift test`, and
describe how you checked the change.

## License

Nextroom is source-available under the **MIT License with the Commons Clause**: you may use, copy,
modify, build and share it for free, including at work, but you may not sell it or a product or
service whose value comes substantially from it. See [LICENSE](LICENSE).

© 2026 Amal Manoj
