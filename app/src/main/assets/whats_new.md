### New
- **Phone Remote across every screen.** Your phone remote now controls Home, Live TV, Search, and Scorecards, with instant screen status updates. Select **Control Center → Phone remote**.
- **Phone apps in Search.** Sideloaded phone apps now appear alongside TV apps in Search results.

### Changed
- **Stronger security.** The debloat helper now runs only allowlisted commands without a shell, API keys live in private app storage, ADB uses per-device keys, and backups validate every field before restoring.
- **Faster feeds and startup.** Live TV, Search, Cricket, Football, Weather, and Bing now share conditional HTTP caching, parallel artwork prefetching, and an ART baseline profile for smoother 60fps scrolling.

### Fixed
- **Sturdier self-updates.** Velora checks install permission before downloading, verifies SHA-256 digests strictly, and cleans up downloaded APKs after handoff.
- **Smoother Live TV and background memory.** Rapid channel surfing cancels stale tunes cleanly, and returning to Home keeps warm artwork cached without memory spikes.
