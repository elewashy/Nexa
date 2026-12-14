# Changelog

All notable changes to Nexa are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/2.0.0/), and this project follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [1.5.0] - 2026-12-14

### Added

- **Browser:** Chrome-style horizontal tab strip and expanded toolbar controls on tablets and wide windows.
- **Browser:** Unified link and image long-press menu with open in new/incognito tab, copy, download, save, view, and share actions.
- **Browser:** Added **New incognito tab** to More Options and a snackbar switcher when opening links in a background tab.

### Changed

- **Native Rust Core:** Migrated the AdBlock filter engine (`mmap` snapshots, lock-free live reloads, embedded Mozilla PSL table) and parallel download resume verification (NEON-accelerated BLAKE3 with SHA-256 backward compatibility) to a 16 KB page-aligned Rust native library with automatic Kotlin fallback.
- **Performance:** Faster cold startup, lower memory footprint across WebViews, favicons, downloads, and ad blocking, and smoother scrolling across all screens.
- **Browser:** Replaced the wide-screen navigation rail with the tab strip, unified browser chrome styling, improved search bar contrast across themes, and switched the long-press menu to a centered panel.

### Fixed

- **Reliability:** Fixed a startup initialization crash in theme preferences, a download cancel/pause status race condition, and native segment hasher handle leaks.
- **Browser:** Fixed dropped omnibox keystrokes, history title overwrites on reload/SPA navigation, stale bookmark icons across tabs, private-tab download cookies, inline image saving, and premature tab/thumbnail eviction.
- **Ad blocking:** Fixed snackbar visibility across ad-blocker screens, negated host rule precedence (`~host`), and host matching with userinfo or trailing dots.
- **Bookmarks & History:** Fixed nested folder moves (with cycle protection) and preserved history scroll position after delete/undo.
- **Media & Updates:** Fixed media quality selection resets and update cancellation races.

## [1.4.3] - 2026-11-29

### Added

- Stable and pre-release update channel selection in Settings, with side-by-side pre-release and debug installs.

### Changed

- **Browser:** Preserved original format, quality, and transparency when saving or sharing inline images.
- **Development:** Updated AGP, Kotlin, KSP, Gradle, and dependencies to latest stable releases.

### Fixed

- **Browser:** Moved inline image processing off the UI thread and respected page-handled pull-to-refresh gestures.
- **Downloads:** Kept download notifications consistent across concurrent transfers, retries, and dismissed states.

## [1.4.2] - 2026-10-13

### Added

- **Downloads:** Missing-file detection with **Download again**, automatic expired-link refresh via media extraction, per-segment integrity checkpoints for safe resume, and localized failure messages (English, Arabic, French).
- **Development:** Added reproducible download benchmarks and architecture documentation.

### Changed

- **Downloads:** Rebuilt the download engine around the initial HTTP response with adaptive single-stream or parallel byte-range transfers, preserved source filenames, and captured request headers/cookies before permission prompts.
- **About:** Linked the developer card to LinkedIn.

### Fixed

- **Downloads:** Fixed stale progress on re-downloads, startup filesystem reconciliation, resume validation, pause/resume/cancel races, range-refusal fallback, and atomic completion checks.

## [1.4.1] - 2026-10-07

### Added

- **Browser:** Configurable home page, Chrome-style network/certificate error pages with auto-reload on reconnect, and long-press shortcuts on the tabs and search buttons.

### Changed

- **Browser & Ad blocking:** Redesigned the blocked-site page (with RTL support) and download button, moved the download sheet in-window, and enabled AdGuard Ads and Mobile Ads by default.

### Fixed

- **Browser & Ad blocking:** Fixed false error screens from subresource/prefetch failures, click-through on overlays and error pages, WebView fallback error flashing, and Back navigation on blocked tabs.

## [1.4.0] - 2026-10-05

### Added

- **Ad blocking:** Full uBlock Origin–compatible filter engine with scriptlets, redirect resources, cosmetic/procedural filters (`:others()`, `:shadow()`, `:matches-prop()`, `:watch-attr()`), `$popup`, `$removeparam`, `$csp`, custom rules, per-site controls, filter list catalog/imports, and blocking statistics.
- **Browser & Navigation:** Predictive back gestures (Android 14+), back-to-home animations (Android 15+), and tab self-closing support.
- **Share:** Multi-image post downloads for Instagram, TikTok, X/Twitter, Threads, and Facebook.

### Changed

- **Startup & Onboarding:** Removed loading/offline splash screens for direct browser launch, redesigned first-launch onboarding, and deferred permission prompts until needed.
- **Ad blocking:** Added compiled engine caching, uBlock Origin default filter lists, conditional list updates, and scriptlet API cloaking.
- **Browser & Tabs:** Improved state restoration after process death, tab opener/undo history handling, and YouTube toolbar behavior.
- **Share:** Switched X/Twitter to direct extraction, reduced memory usage with streaming/cancellable extraction, and improved failure reasons.

### Fixed

- **Share & Browser:** Fixed Android 10 storage permissions, background WebView pausing, media download button detection, and Instagram, Threads, X/Twitter, and YouTube extraction.
- **Ad blocking:** Fixed embedded player pop-up blocking, YouTube playback interference, `adoptedStyleSheets` persistence, and third-party video player compatibility.
- **Tabs:** Preserved full back/forward history across app restarts and tab unloading, and fixed Back navigation for child tabs.

## [1.3.1] - 2026-10-02

### Added

- **Search:** Configurable search engines (Google, Bing, DuckDuckGo, Yahoo, Brave Search, Startpage, Ecosia, Qwant).

### Changed

- **Search, History & About:** Applied selected search engine across omnibox/new tabs/Home, labeled search history by query, and redesigned the About screen.

### Fixed

- **Share:** Dismissed the quality sheet after tapping Download to prevent duplicate transfers.

## [1.3.0] - 2026-09-06

### Added

- **Browser:** Persistent and private tabs (pinning, reordering, search, multi-select), omnibox suggestions, searchable bookmarks with folders, date-grouped history, top-toolbar option, and configurable download controls.

### Changed

- **Data & UI:** Migrated app data to Room, improved adaptive Material 3/RTL layouts, and required confirmation before permanently deleting downloads.

### Fixed

- **Settings, Downloads & Tabs:** Eliminated settings startup flicker via shared DataStore state, stabilized download notifications, and fixed tab/bookmark sync, private data clearing, and tab-overview spacing.

## [1.2.2] - 2026-08-19

### Changed

- Stopped retry loops when foreground services are blocked and skipped corrupt legacy download records individually.

### Fixed

- Fixed download history loss in minified builds, discarded progress on temporary probe failures, and false unavailable errors behind restrictive CDNs.

## [1.2.1] - 2026-08-11

### Changed

- Added exponential-backoff download retries and immediate state persistence on lifecycle changes.

### Fixed

- Fixed download loss after app swipe-away, interrupted downloads restarting instead of resuming, and connectivity-wait auto-resume.

## [1.2.0] - 2026-08-11

### Added

- Video downloads from supported pages/shared links, offline startup mode, About credits/licenses/issue reporting, update checksum verification, file uploads, and page-load error recovery.

### Changed

- Improved video extraction, download persistence/resume, Android 10 storage handling, filter status refreshes, and large-screen navigation parity.

### Fixed

- Fixed Threads/X redirect extraction, repeated ad-block notifications, fullscreen video rotation, unsafe URL scheme blocking (`javascript:`, `data:`, `file:`), segmented resume corruption, and download notification targets.

## [1.1.0] - 2026-07-18

### Added

- Adaptive browser navigation for tablets, foldables, Chromebooks, and large windows.

### Changed

- Aligned language search and browser navigation with Material 3 behavior.

### Fixed

- Fixed a startup crash while restoring address-field state.

## [1.0.3] - 2026-06-29

### Changed

- Redesigned download-quality selection, improved TikTok detection/labeling and browser download feedback, and made download deletion undoable.

## [1.0.2] - 2026-06-27

### Fixed

- Fixed pull-to-refresh indicator persisting after returning to the browser.

## [1.0.1] - 2026-06-27

### Changed

- Improved pull-to-refresh behavior and visual feedback.

### Fixed

- Prevented pull-to-refresh gestures from leaking into page content.

## [1.0.0] - 2026-06-26

### Added

- Initial release with browsing, ad blocking, safer link handling, large-file downloads, filter updates, and GitHub release updates.

[Unreleased]: https://github.com/elewashy/Nexa/compare/v1.5.0...HEAD
[1.5.0]: https://github.com/elewashy/Nexa/compare/v1.4.3...v1.5.0
[1.4.3]: https://github.com/elewashy/Nexa/compare/v1.4.2...v1.4.3
[1.4.2]: https://github.com/elewashy/Nexa/compare/v1.4.1...v1.4.2
[1.4.1]: https://github.com/elewashy/Nexa/compare/v1.4.0...v1.4.1
[1.4.0]: https://github.com/elewashy/Nexa/compare/v1.3.1...v1.4.0
[1.3.1]: https://github.com/elewashy/Nexa/compare/v1.3.0...v1.3.1
[1.3.0]: https://github.com/elewashy/Nexa/compare/v1.2.2...v1.3.0
[1.2.2]: https://github.com/elewashy/Nexa/compare/v1.2.1...v1.2.2
[1.2.1]: https://github.com/elewashy/Nexa/compare/v1.2.0...v1.2.1
[1.2.0]: https://github.com/elewashy/Nexa/compare/v1.1.0...v1.2.0
[1.1.0]: https://github.com/elewashy/Nexa/compare/v1.0.3...v1.1.0
[1.0.3]: https://github.com/elewashy/Nexa/compare/v1.0.2...v1.0.3
[1.0.2]: https://github.com/elewashy/Nexa/compare/v1.0.1...v1.0.2
[1.0.1]: https://github.com/elewashy/Nexa/compare/v1.0.0...v1.0.1
[1.0.0]: https://github.com/elewashy/Nexa/releases/tag/v1.0.0
