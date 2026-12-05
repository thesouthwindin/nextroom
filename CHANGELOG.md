# Changelog

Each release has a version (what people see, e.g. 1.2.0) and a build number that goes up by one
with every release and is never reused. Both are in `Resources/Info.plist`; `./release.sh` sets them.

## 1.4.4

Read receipts, typing, call screen and file actions.

- Ticks on your messages: one when sent, two when delivered, two blue when read. Every bubble
  shows its time, and bubbles get a tail and tighter grouping.
- "Typing…" with animated dots and a soft sound when the other person starts typing.
- Mac and phone icons next to people, so you can tell which device they're on.
- Image transfers show a thumbnail. On the Mac, click it for Quick Look. Transfer cards have a
  right-click menu (Open, Open With, Quick Look, Show in Finder, Copy, Copy Path, Details), and
  you can drop screenshot thumbnails and images from other apps into a chat.
- Android: a full-screen call screen with Mute, an audio menu (Phone, Speaker, headset) and a
  timer; the timer also shows in the call bar and the call notice. Contact photos on notices.
  New Settings and Profile pages, a Space section, and Settings › Check now for updates. Tap a
  received or sent file to open it; long-press for Open with, Share, Delete and Details.
- Protocol 4: typing and read frames are only sent to 1.4.4 or later, so older versions keep
  working, and the Mac now ignores message types it doesn't know instead of closing the link.

## 1.4.3

Mac: gentler reconnects.

- The Mac now backs off the same way the phone does since 1.4.2: when another Mac or phone keeps
  closing the connection right after saying hello, it waits longer between tries, up to 30
  seconds. A connection that held for more than 30 seconds reconnects within a second, as before.

## 1.4.2

Android: gentler reconnects.

- When a Mac on the network keeps closing the phone's connection right after saying hello (for
  example because it still remembers an older key for the phone), the phone now waits longer
  between tries, up to 30 seconds, instead of reconnecting every few seconds. Nothing changes
  on the Mac.

## 1.4.1

Android: fixes a crash on first launch.

- The Android app closed right away when opened for the first time, before you could enter your
  name. It now opens to the profile screen and goes online once you tap Go online. Nothing changes
  on the Mac.

## 1.4.0

Nextroom for Android, and steadier transfers on the Mac.

- New: an Android app (`Nextroom-1.4.0.apk` in this release) for chatting, sending and receiving
  files and folders, and calling the Macs on your Wi-Fi. It uses the same encrypted links, the
  same multi-lane transfers with pause and resume, and the same WebRTC voice as the Mac.
- On the phone: notices with Reply, Answer and Decline for calls, and a call screen that wakes
  a locked phone. You can share files to Nextroom from other apps, pick photos, files or a whole
  folder, choose where received files are saved, and set a profile photo.
- Stay connected (on by default): the phone keeps getting messages and calls with Nextroom
  closed. Android shows a small notice for this, and you can swipe it away.
- The phone checks for new versions once a day and installs them from inside the app.
- Mac: a transfer whose sender goes silent for 30 seconds (asleep, or off the Wi-Fi) now pauses,
  so it can resume later instead of hanging.

## 1.3.2

Reliable file transfers, and your call stays in view.

- Fixed transfers that could sit on "Connecting" forever. If the direct Mac-to-Mac Wi-Fi link
  doesn't connect within a few seconds, the transfer now switches to the normal network, and the
  receiving Mac accepts that retry instead of waiting or pausing.
- The call you're in now shows above every chat, with a button to jump back to it, and a green
  waveform marks that chat in the sidebar.
- The mini chat has Call and Broadcast buttons, so you can start either without opening the main
  window, and it shows the call you're in.

## 1.3.1

Much lower CPU and battery use.

- Fixed the chat view redrawing itself nonstop while idle, which kept the CPU busy (around 55%)
  with a chat open. Idle use is now close to zero.
- A thin line separates the toolbar from the chat again.

## 1.3.0

Smooth voice, profile photos, microphone choice.

- Voice is rebuilt on WebRTC: no more echo on speakers and no more breaking up. An adaptive jitter
  buffer smooths Wi-Fi hiccups, lost packets are concealed or rebuilt (Opus FEC), and audio is
  64 kbit/s. Echo cancellation and noise suppression run on the same audio engine as playback.
- Muting turns the microphone fully off.
- Settings › Microphone: use the system default or pick a device.
- Profile photos: add, change or remove one in Edit Profile; it shows in chats, the sidebar and
  the menu bar.
- Calls and photos work between Macs on 1.3.0 or later. Older versions still chat and share files.
- Calls are set up over the encrypted chat link with no outside servers; audio stays on your network.

## 1.2.0

In-app updates.

- Nextroom checks for new versions and offers to install them: one click downloads, installs and
  relaunches (Sparkle). Updates are signed, and the app refuses any that don't match the key.
- *Check for Updates…* in the app menu, the menu bar's ⋯ menu and Settings, where automatic
  checks can be turned off.
- From 1.1.0, install 1.2.0 by hand once; later versions arrive in the app.

## 1.1.0

Voice.

- A voice room in the space chat (Join Voice) and 1:1 calls from a direct chat, with Answer and
  Decline. Everyone joins muted; Mute and Leave are in the chat and the menu bar.
- Broadcast (megaphone button, or the menu bar): talk to the space or one person straight away;
  their Macs join muted and play it without answering, and leave when you stop.
- Joining and answering only listen, so they never wait on the microphone; macOS asks for the
  microphone on your first unmute. If it's off, the call bar says so and links to Settings.
- System-wide mute shortcut (⌃⌥M by default, change it in Settings), works over full-screen games.
- Opus audio with Apple's echo cancellation, sent Mac to Mac over DTLS with the same pinned keys
  as chat. No servers. The microphone is off whenever you're muted.
- Notifications show the Nextroom logo.
- Speeds (speed test and transfers) are shown in Mbps.
- Menu bar: a chat button next to each person opens the mini chat; sending files is now a paperclip.
- Voice needs 1.1.0 on both Macs; chat and transfers still work with 1.0.0.

## 1.0.0

First public release.

- Chat with everyone on the same network, or one to one. Messages stay in memory only.
- Finds people automatically over Bonjour; no account, server or internet needed.
- Every connection is mutual TLS 1.3 with a per-Mac key, pinned on first contact.
- Send files and whole project folders: drag onto a person, a chat or the menu bar icon, or use
  Finder's *Share with Nextroom* service.
- Transfers keep folders, tags, extended attributes, permissions and internal links, check every
  8 MiB with SHA-256, pause and resume where they stopped, and only appear in Downloads when complete.
- Parallel connections on Ethernet and through the router, LZ4 compression for files that shrink,
  and a direct Mac-to-Mac Wi-Fi link (like AirDrop) when that is faster.
- Built-in network speed test.
- Menu bar mode, mini chat for new messages, sounds, launch at login.
- No more Keychain password prompt after updating: the Mac's identity now lives in the app's own
  container. Updating from an earlier build asks one last time.
