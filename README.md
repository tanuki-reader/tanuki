# Tanuki

A free and open source manga/comic reader for **Android and iOS**, built as a Kotlin Multiplatform
reimplementation of [Mihon](https://github.com/mihonapp/mihon). Kotlin is shared below the UI (domain,
data, sources, ViewModels, the navigation contract); the UI is native per platform: Jetpack Compose on
Android, SwiftUI with Liquid Glass on iOS. Sources are sandboxed WASM modules (Chicory on Android, wasmi
on iOS) installed from signed repos.

## Screenshots

Android:

<p>
  <img src="docs/screenshots/android-browse.jpg" width="260" alt="Browsing a source: Popular, Latest and New series rails">
  <img src="docs/screenshots/android-series.jpg" width="260" alt="Series page: metadata, tags, recommendations and chapter list">
  <img src="docs/screenshots/android-reader.jpg" width="260" alt="Reader with its controls: page scrubber, chapters and reader settings">
</p>

## Layout

| Path | What |
|---|---|
| `androidApp/` | Android host app |
| `iosApp/` | the SwiftUI iOS app (Xcode project) |
| `shared/` | app shell and DI graph, the iOS framework, Android's Compose shell |
| `core/` | `domain`, `data` (Room), `navigation`, `presentation` (ViewModel bases), `source` (WASM runtime, Cloudflare layer), `metadata` (AniList/MangaDex) |
| `features/<x>/` | one per slice: Compose screens in `features/<x>`, ViewModels in `features/<x>/logic` |
| `assets/designSystem/` | Android design system |
| `native/` | `wasmi-cabi` (Rust shim for the iOS WASM engine) and the `tanuki-sources` submodule (source SDK + first-party sources) |
| `docs/` | design notes and the decision log |

## Build and test

Prerequisites: Android SDK 36 (Gradle provisions its own JDK). For iOS also Xcode 26, Rust via rustup
(`rustup target add aarch64-apple-ios aarch64-apple-ios-sim`), and Sentry Cocoa resolved by SPM (open
`iosApp` in Xcode once) before Gradle links the framework. Details in `CLAUDE.md` → "Build & Run" and
`native/README.md`.

```bash
git submodule update --init                   # once per clone
./gradlew :androidApp:assembleDebug           # Android debug build
./gradlew testAndroidHostTest                 # JVM host tests, every module
./gradlew :core:domain:iosSimulatorArm64Test  # iOS simulator tests, per module
```

iOS: open `iosApp/` in Xcode and run.

## More

- [`CLAUDE.md`](CLAUDE.md): architecture, conventions and decisions
- [`docs/`](docs): design docs and the decision log ([`docs/decisions.md`](docs/decisions.md))

## License

Apache License 2.0 ([`LICENSE`](LICENSE)). Tanuki ports and adapts portions of Mihon's non-UI code; see
[`NOTICE`](NOTICE) for attribution. Tanuki is not affiliated with the Mihon project.
