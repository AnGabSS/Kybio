# Mobile Extension Repository Discoverability — Design

## Intent & Why

On the Android (`app`) version, finding where to add or manage extension repositories (`ExtensionStoresRoute`) is currently hidden:
- In **Browse → Extensions**, it is tucked inside the 3-dot overflow menu (`⋮`), and an on-screen button only appears when the extensions list is completely empty.
- In **More → Settings → Browse**, it is buried three levels deep.
- In **Browse → Sources**, the empty state gives no action to add repositories.

The goal is to make discovering and opening repository management obvious on mobile, without changing the add-repository dialog or URL flow itself.

## Goals, Non-Goals, Anti-Goals

- **Goals:**
  - Make **Extension stores** immediately visible and self-explanatory in **Browse → Extensions**, whether the list is empty or populated.
  - Give users with no sources in **Browse → Sources** a direct path to **Extension stores**.
  - Promote repository management out of the 3-dot overflow menu on the **Extensions** top bar.
- **Non-goals:**
  - Changing `ExtensionStoresScreen`, its dialogs, or URL normalization/validation.
  - Changing the desktop app (`desktopApp`).
  - Adding a new top-level navigation item or duplicating repository management into the **More** tab.
- **Anti-goals:**
  - Floating action buttons that permanently cover extension list items.
  - Icon-only shortcuts with no visible text label as the sole entry point.

## Constraints

- Follow existing Material 3 and Kybio/Mihon presentation patterns in `app`.
- Reuse existing `ExtensionStoresRoute`, `GetExtensionStoreCountAsFlow`, and existing i18n strings (`MR.strings.extensionStores`, `MR.strings.action_addExtensionStore`, `MR.plurals.num_repos`, etc.) wherever possible; add new localized strings only if strictly needed.
- Stay within the existing `TabbedScreen` and `ExtensionScreen` / `SourcesScreen` architecture.

## Approaches Considered

1. **Approach A — Compact repository card at the top of Extensions + TopBar action + Sources empty-state action (Chosen)**
   - Shows a clickable card at the top of the **Extensions** list displaying `"Extension stores"`, the configured count (e.g. `0 repos` / `2 repos`), and a clear action button (`Add` / `Manage` leading to `ExtensionStoresRoute`). Scrolls with the list so it never takes permanent viewport space.
   - Moves **Extension stores** from `AppBar.OverflowAction` (`⋮`) to a visible `AppBar.Action` icon in the **Extensions** top bar.
   - Keeps a prominent add/manage action on the **Extensions** empty state and adds an **Extension stores** action button to the **Sources** empty state.
   - *Trade-off:* Adds one compact item at the top of the Extensions list, which scrolls away naturally. Chosen because explicit text right where users look for extensions makes discovery unmistakable for both new and returning users.
2. **Approach B — TopBar icon + Sources empty-state action only**
   - *Trade-off:* Minimal UI change, but an unlabeled icon in the top bar can still be overlooked by users looking for where to add a repository for the first time.
3. **Approach C — Shortcut in the More tab + FAB in Extensions**
   - *Trade-off:* Easy to find from More, but a persistent FAB covers list items and splits the concept of repositories across two main tabs.

## Design

- **`ExtensionsViewModel`** (`app/src/main/java/eu/kanade/tachiyomi/ui/browse/extension/ExtensionsViewModel.kt`):
  - Inject `GetExtensionStoreCountAsFlow` and expose `reposCount: Int` in `ExtensionsViewModel.State`.
- **`ExtensionsTab`** (`app/src/main/java/eu/kanade/tachiyomi/ui/browse/extension/ExtensionsTab.kt`):
  - Promote `ExtensionStoresRoute` from `AppBar.OverflowAction` to a visible `AppBar.Action` in the top bar (keeping Filter in overflow or as a companion action).
- **`ExtensionScreen`** (`app/src/main/java/eu/kanade/presentation/browse/ExtensionsScreen.kt`):
  - When `state.isEmpty` and there is no active search query, show the empty screen action with `MR.strings.action_addExtensionStore` (when `reposCount == 0`) or `MR.strings.extensionStores` (when `reposCount > 0`) opening `ExtensionStoresRoute`.
  - When `state.isEmpty` is false (or when `searchQuery` is empty), render a compact Material 3 card as the first item of `FastScrollLazyColumn` showing the title (`MR.strings.extensionStores`), count (`MR.plurals.num_repos`), and a tonal/text action button (`MR.strings.action_add` when `reposCount == 0`, or a chevron/manage affordance when `reposCount > 0`) that opens `ExtensionStoresRoute`. Hide the card while a search query is active so search results stay focused.
- **`SourcesScreen` / `SourcesTab`** (`app/src/main/java/eu/kanade/presentation/browse/SourcesScreen.kt`, `app/src/main/java/eu/kanade/tachiyomi/ui/browse/source/SourcesTab.kt`):
  - Pass an `onOpenExtensionStores` callback into `SourcesScreen` and wire an `EmptyScreenAction` (`MR.strings.extensionStores`) on the empty state.

## Left to the Builder

- Exact Material Symbols icon choice for the TopBar action and card leading icon (from existing `mihon.icons.materialsymbols.rounded` set).
- Exact card spacing/colors matching surrounding Material 3 surfaces in `app`.
- Unit/UI verification via `./gradlew check` and on-device/emulator walkthrough of empty and populated states.
