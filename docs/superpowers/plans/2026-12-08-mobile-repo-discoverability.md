# Mobile Extension Repository Discoverability Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make adding and managing extension repositories immediately discoverable on the Android (`app`) UI via a compact banner card in **Browse → Extensions**, a visible top-bar action in **Extensions**, and an action button on the **Sources** empty state.

**Architecture:** Inject `GetExtensionStoreCountAsFlow` into `ExtensionsViewModel` to expose `reposCount` in `ExtensionsViewModel.State`. Add a dedicated `ExtensionStoresBanner` composable (with small, unit-tested presentation rules) rendered at the top of `ExtensionContent` when not actively searching, promote `ExtensionStoresRoute` to a visible `AppBar.Action` in `ExtensionsTab`, and wire an `EmptyScreenAction` to `ExtensionStoresRoute` in `SourcesScreen`/`SourcesTab`.

**Tech Stack:** Kotlin, Jetpack Compose, Material 3, Metro DI, MOKO Resources (`MR`), JUnit 5 + Kotest matchers.

**Spec:** `docs/superpowers/specs/2026-12-08-mobile-repo-discoverability-design.md`

## Global Constraints

- Follow existing Material 3 and Kybio/Mihon presentation patterns in `app`.
- Reuse existing `ExtensionStoresRoute`, `GetExtensionStoreCountAsFlow`, and existing i18n strings (`MR.strings.extensionStores`, `MR.strings.action_addExtensionStore`, `MR.strings.action_add`, `MR.plurals.num_repos`) without adding unnecessary new strings.
- Do not modify `ExtensionStoresScreen`, its dialogs, `desktopApp`, or `gradle/`.
- Run `./gradlew check` before committing and verify on device/emulator if available; add a plain-language `CHANGELOG.md` entry.

## Review Focus

- Blank-only or empty search bar (`searchQuery == null` or `searchQuery.isBlank()`): the repository banner stays visible until the user actually types a non-blank search query.
- Zero vs. non-zero `reposCount` in `ExtensionsScreen` empty state: shows `MR.strings.action_addExtensionStore` when `reposCount == 0` and `MR.strings.extensionStores` when `reposCount > 0`.
- Zero vs. non-zero `reposCount` in `ExtensionStoresBanner`: shows an explicit `Add` button when `reposCount == 0` and a chevron affordance when `reposCount > 0`, while the whole card is clickable in both states.
- `SourcesScreen` empty state: renders the `ExtensionStoresRoute` action button and navigates to `ExtensionStoresRoute` on tap.
- Live updates: adding or removing a repository updates `reposCount` in `ExtensionsViewModel.State` reactively via `GetExtensionStoreCountAsFlow`.

---

### Task 1: Expose `reposCount` in `ExtensionsViewModel` and create `ExtensionStoresBanner`

**Files:**
- Create: `app/src/main/java/eu/kanade/presentation/browse/ExtensionStoresBanner.kt`
- Modify: `app/src/main/java/eu/kanade/tachiyomi/ui/browse/extension/ExtensionsViewModel.kt:46-128,231-242`
- Test: `app/src/test/java/eu/kanade/presentation/browse/ExtensionStoresBannerTest.kt`

**Interfaces:**
- Consumes: `mihon.domain.extension.interactor.GetExtensionStoreCountAsFlow`
- Produces:
  - `ExtensionsViewModel.State.reposCount: Int` (default `0`)
  - `shouldShowExtensionStoresBanner(searchQuery: String?): Boolean`
  - `extensionStoresEmptyActionRes(reposCount: Int): StringResource`
  - `@Composable fun ExtensionStoresBanner(reposCount: Int, onClick: () -> Unit, modifier: Modifier = Modifier)`

- [ ] **Step 1: Write the failing unit tests**

Create `app/src/test/java/eu/kanade/presentation/browse/ExtensionStoresBannerTest.kt`:

```kotlin
package eu.kanade.presentation.browse

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.i18n.MR

class ExtensionStoresBannerTest {

    @Test
    fun `banner is visible when search query is null or blank`() {
        shouldShowExtensionStoresBanner(null).shouldBeTrue()
        shouldShowExtensionStoresBanner("").shouldBeTrue()
        shouldShowExtensionStoresBanner("   ").shouldBeTrue()
    }

    @Test
    fun `banner hides when a non-blank search query is active`() {
        shouldShowExtensionStoresBanner("manga").shouldBeFalse()
    }

    @Test
    fun `empty action emphasizes adding a store when none are configured`() {
        extensionStoresEmptyActionRes(0) shouldBe MR.strings.action_addExtensionStore
        extensionStoresEmptyActionRes(-1) shouldBe MR.strings.action_addExtensionStore
    }

    @Test
    fun `empty action uses stores label when at least one store exists`() {
        extensionStoresEmptyActionRes(1) shouldBe MR.strings.extensionStores
        extensionStoresEmptyActionRes(3) shouldBe MR.strings.extensionStores
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "eu.kanade.presentation.browse.ExtensionStoresBannerTest"`
Expected: FAIL with unresolved references `shouldShowExtensionStoresBanner` and `extensionStoresEmptyActionRes`.

- [ ] **Step 3: Implement `ExtensionStoresBanner.kt`**

Create `app/src/main/java/eu/kanade/presentation/browse/ExtensionStoresBanner.kt` with:
- `internal fun shouldShowExtensionStoresBanner(searchQuery: String?): Boolean = searchQuery.isNullOrBlank()`
- `internal fun extensionStoresEmptyActionRes(reposCount: Int): StringResource = if (reposCount <= 0) MR.strings.action_addExtensionStore else MR.strings.extensionStores`
- `@Composable fun ExtensionStoresBanner(reposCount: Int, onClick: () -> Unit, modifier: Modifier = Modifier)`:
  - `ElevatedCard(onClick = onClick, modifier = modifier.fillMaxWidth().padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small))`
  - Inside a `Row` (`padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small)`, `verticalAlignment = Alignment.CenterVertically`, `horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.medium)`):
    - Leading `Icon(imageVector = MaterialSymbols.Rounded.Public, contentDescription = null, tint = MaterialTheme.colorScheme.primary)`
    - `Column(modifier = Modifier.weight(1f))`:
      - Title: `Text(text = stringResource(MR.strings.extensionStores), style = MaterialTheme.typography.titleSmall)`
      - Subtitle: `Text(text = pluralStringResource(MR.plurals.num_repos, reposCount, reposCount), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)`
    - Trailing affordance:
      - If `reposCount <= 0`: `FilledTonalButton(onClick = onClick)` with `MaterialSymbols.Rounded.Add` icon (18.dp) and `stringResource(MR.strings.action_add)` text.
      - Else: `Icon(imageVector = MaterialSymbols.Rounded.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)`.

- [ ] **Step 4: Inject `GetExtensionStoreCountAsFlow` into `ExtensionsViewModel`**

Modify `app/src/main/java/eu/kanade/tachiyomi/ui/browse/extension/ExtensionsViewModel.kt`:
- Add `private val getExtensionStoreCountAsFlow: GetExtensionStoreCountAsFlow` constructor parameter.
- Add `val reposCount: Int = 0` to `ExtensionsViewModel.State`.
- Combine the existing 5-flow `combine(...)` result with `getExtensionStoreCountAsFlow()` to populate `reposCount = count.toInt().coerceAtLeast(0)`.

- [ ] **Step 5: Run unit tests to verify they pass**

Run: `.\gradlew.bat :app:testDebugUnitTest --tests "eu.kanade.presentation.browse.ExtensionStoresBannerTest"`
Expected: PASS.

---

### Task 2: Surface Extension Stores in `ExtensionsScreen` and `ExtensionsTab`

**Files:**
- Modify: `app/src/main/java/eu/kanade/presentation/browse/ExtensionsScreen.kt:98-180`
- Modify: `app/src/main/java/eu/kanade/tachiyomi/ui/browse/extension/ExtensionsTab.kt:35-55`

**Interfaces:**
- Consumes: `ExtensionsViewModel.State.reposCount`, `ExtensionStoresBanner`, `shouldShowExtensionStoresBanner`, `extensionStoresEmptyActionRes`
- Produces: Visible `AppBar.Action` for `ExtensionStoresRoute` in `ExtensionsTab` and top-of-list `ExtensionStoresBanner` + count-aware empty action in `ExtensionScreen`.

- [ ] **Step 1: Update `ExtensionsTab.kt` top-bar actions**

In `app/src/main/java/eu/kanade/tachiyomi/ui/browse/extension/ExtensionsTab.kt`:
- Promote `ExtensionStoresRoute` from `AppBar.OverflowAction` to `AppBar.Action`:
  - `title = stringResource(MR.strings.extensionStores)`
  - `icon = MaterialSymbols.Rounded.Public`
  - `onClick = { navigator.push(ExtensionStoresRoute) }`
- Keep `MR.strings.action_filter` as `AppBar.OverflowAction` (unchanged behavior).

- [ ] **Step 2: Update `ExtensionsScreen.kt` empty state and list header**

In `app/src/main/java/eu/kanade/presentation/browse/ExtensionsScreen.kt`:
- In `ExtensionScreen` when `state.isEmpty`:
  - Compute `actionRes = extensionStoresEmptyActionRes(state.reposCount)` and `actionIcon = if (state.reposCount <= 0) MaterialSymbols.Rounded.Add else MaterialSymbols.Rounded.Settings`.
  - Pass `EmptyScreenAction(stringRes = actionRes, icon = actionIcon, onClick = { navigator.push(ExtensionStoresRoute) })`.
- In `ExtensionContent`:
  - Add `onOpenExtensionStores: () -> Unit` parameter (wired to `{ navigator.push(ExtensionStoresRoute) }` from `ExtensionScreen`).
  - Before `state.items.forEach`, when `shouldShowExtensionStoresBanner(state.searchQuery)` is true, add:
    ```kotlin
    item(key = "extension-stores-banner", contentType = "banner") {
        ExtensionStoresBanner(
            reposCount = state.reposCount,
            onClick = onOpenExtensionStores,
            modifier = Modifier.animateItem(),
        )
    }
    ```

- [ ] **Step 3: Compile `app` debug to verify wiring**

Run: `.\gradlew.bat :app:compileDebugKotlin`
Expected: BUILD SUCCESSFUL.

---

### Task 3: Add Extension Stores action to `SourcesScreen` empty state & update `CHANGELOG.md`

**Files:**
- Modify: `app/src/main/java/eu/kanade/presentation/browse/SourcesScreen.kt:41-56`
- Modify: `app/src/main/java/eu/kanade/tachiyomi/ui/browse/source/SourcesTab.kt:44-54`
- Modify: `CHANGELOG.md`

**Interfaces:**
- Consumes: `mihon.core.navigation.ExtensionStoresRoute`, `tachiyomi.presentation.core.screens.EmptyScreenAction`
- Produces: `SourcesScreen(..., onOpenExtensionStores: () -> Unit)`

- [ ] **Step 1: Add `onOpenExtensionStores` to `SourcesScreen` and `SourcesTab`**

In `app/src/main/java/eu/kanade/presentation/browse/SourcesScreen.kt`:
- Add `onOpenExtensionStores: () -> Unit` parameter to `SourcesScreen`.
- In `state.isEmpty -> EmptyScreen(...)`, pass:
  ```kotlin
  actions = listOf(
      EmptyScreenAction(
          stringRes = MR.strings.extensionStores,
          icon = MaterialSymbols.Rounded.Add,
          onClick = onOpenExtensionStores,
      ),
  )
  ```
In `app/src/main/java/eu/kanade/tachiyomi/ui/browse/source/SourcesTab.kt`:
- Pass `onOpenExtensionStores = { navigator.push(ExtensionStoresRoute) }` to `SourcesScreen`.

- [ ] **Step 2: Add user-facing `CHANGELOG.md` entry**

Add a concise plain-language entry under the current unreleased section in `CHANGELOG.md` noting that extension repositories are now easier to find from the mobile Browse screen.

- [ ] **Step 3: Run full verification**

Run: `.\gradlew.bat check`
Expected: BUILD SUCCESSFUL with all unit tests and lint/ktlint checks passing.
If an Android emulator/device is connected (`adb devices`), install and walk through Browse → Sources (empty), Browse → Extensions (0 repos, 1+ repos, active search), and top-bar action.
