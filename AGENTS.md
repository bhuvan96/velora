# Agent Guidelines for Velora

## Feature Tracking & Documentation Protocol

Whenever working on this codebase, you **MUST** adhere to the following rules:

1. **Consult `WHATS_BEEN_DONE.md` First**:
   - Before searching across the repository for what is already implemented, check [`WHATS_BEEN_DONE.md`](WHATS_BEEN_DONE.md). It contains the complete architectural map, catalog of implemented features, and platform compatibility notes for Fire OS / Android TV.

2. **Mandatory Logging Upon Implementation**:
   - As soon as you implement, modify, or fix any feature in Velora, you **MUST immediately log it** in [`WHATS_BEEN_DONE.md`](WHATS_BEEN_DONE.md) under the **Chronological Implementation Log** (and update the relevant feature section if applicable).
   - Each log entry must specify:
     - Date & Commit Hash (or change summary)
     - Component / Files touched
     - What was implemented / fixed
     - Verification performed (device screenshots, logcat, or test results)

3. **Hardware & OS Context**:
   - Primary testing target: Fire TV Stick 4K (Fire OS 7 / 8) accessible via ADB.
   - Preserves Leanback 10-foot TV navigation rules:
     - Hero card: `440x186 dp` (16:9 landscape backdrop `p.image`)
     - Small cards: `134x186 dp` (2:3 portrait poster `p.poster`)
   - Avoid blocking loopback ports on Fire OS 8 (`DebloatDaemon` uses port 5556).
