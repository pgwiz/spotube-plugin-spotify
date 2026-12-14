# Feature Roadmap & SDD Progress Matrix
_Last updated: 2026-10-27_

## Done
- [x] **Universal Plugin Packaging**: Dual asset generation (`plugin.smplug` and `plugin-production.smplug`) via `backport-legacy-plugin.sh`.
- [x] **Release 1.0.0 Published**: Official GitHub release `1.0.0` published on `pgwiz/spotube-plugin-spotify` with universal and production assets.
- [x] **GitHub Actions Release Pipeline**: Automated packaging and idempotent asset uploading on workflow dispatch and semantic git tags.
- [x] **Copyable Plugin Installation URLs**: Documented in `README.MD`, `RealCoreAPI.kt` support text, and Spotube `README.md`.
- [x] **Spotube Verified Plugin Badge**: Added `pgwiz` and `sonic-liberation` to `VERIFIED_PLUGIN_OWNERS` in Spotube's `PluginScreen.kt`.

## In Progress
- [ ] **Fast track/session (PR, unmerged, untested on device)**: TTL+SWR response cache, timeouts/bounded retry, optimistic remembered-login restore, 401 refresh. Needs Gradle test + on-device login/playback verification before merge.

## Planned
- [ ] Auto-discovery topic tags optimization for GitHub Search API in Spotube.

## Removed

