# Changelog

Each release has a version (what people see, e.g. 1.2.0) and a build number that goes up by one
with every release and is never reused. Both are in `Resources/Info.plist`; `./release.sh` sets them.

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
