import Shared
import SwiftUI

/// The app's root on iOS: one tab per `TopLevelDestination`, each with its own `NavigationStack` of
/// `Route`s (CLAUDE.md → "Navigation: shared contract, native rendering").
///
/// Tab selection and paths are UI chrome, with no logic, so they live here. What gets pushed comes from
/// the screens' ViewModels (`navEvents`).
///
/// The browser-session layer is always mounted, *behind* the tabs: a Cloudflare challenge solves there
/// out of sight, and the layer comes to the front only if it needs the user (see `SiteSessionLayer`).
struct RootView: View {
    @State private var tab: TabKey = .home
    @State private var paths: [TabKey: [Route]] = [:]
    @State private var sessionOnTop = false
    @State private var colorScheme: ColorScheme?

    var body: some View {
        ZStack {
            SiteSessionLayer(onTop: $sessionOnTop)
                .zIndex(sessionOnTop ? 1 : -1)
            TabView(selection: $tab) {
                ForEach(TabKey.allCases.filter { $0 != .search }, id: \.self) { key in
                    Tab(key.title, systemImage: key.systemImage, value: key) {
                        stack(for: key)
                    }
                }
                // The system search tab: set apart at the bar's trailing edge, and its screen's
                // `.searchable` field moves into the Liquid Glass tab bar.
                Tab(value: TabKey.search, role: .search) {
                    stack(for: .search)
                }
            }
            .tabBarMinimizeBehavior(.onScrollDown)
        }
        .preferredColorScheme(colorScheme)
        // Starts WebKit a little after launch, so the first challenge doesn't pay for it mid-scroll.
        .task { try? await SiteSessionBrowserKt.warmUpWebEngine() }
        .task {
            for await preference in IosAppKt.observeThemePreference() {
                colorScheme = switch preference {
                case .system: nil
                case .light: .light
                case .dark: .dark
                }
            }
        }
    }

    private func stack(for key: TabKey) -> some View {
        let path = Binding(get: { paths[key] ?? [] }, set: { paths[key] = $0 })
        return NavigationStack(path: path) {
            DestinationView(destination: key.destination, path: path)
                .navigationDestination(for: Route.self) { route in
                    // The tab bar stays on pushed screens, as iOS users expect; only the reader hides it.
                    DestinationView(destination: route.destination, path: path)
                }
        }
    }
}

/// The tabs, in the iOS bar's order: Library, Activity, Home, Settings, then the search tab. Not
/// `TopLevelDestination.entries` order (Android's bar is Library, Home, Activity, Settings, Search). A Swift
/// enum because `TabView` selection and the path dictionary need a `Hashable` key, and the titles/icons are
/// the iOS dialect's own.
private enum TabKey: CaseIterable {
    case library, activity, home, settings, search

    var destination: any TopLevelDestination {
        switch self {
        case .library: TopLevelDestinationLibrary.shared
        case .activity: TopLevelDestinationActivity.shared
        case .home: TopLevelDestinationHome.shared
        case .settings: TopLevelDestinationSettings.shared
        case .search: TopLevelDestinationSearch.shared
        }
    }

    var title: LocalizedStringKey {
        switch self {
        case .library: "tab_library"
        case .activity: "tab_activity"
        case .home: "tab_home"
        case .settings: "tab_settings"
        case .search: "tab_search"
        }
    }

    var systemImage: String {
        switch self {
        case .library: "books.vertical"
        case .activity: "chart.line.uptrend.xyaxis"
        case .home: "house"
        case .settings: "gearshape"
        case .search: "magnifyingglass"
        }
    }
}
