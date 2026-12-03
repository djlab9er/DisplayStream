# Google Home Control Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A "Devices" lens screen in Gemini Glasses that shows which lights and plugs are on and turns them off, working away from home.

**Architecture:** A pure Kotlin model (`HomeModel.kt`) turns a device list or failure into what the lens and phone show; it's unit-tested on the JVM. A thin adapter (`HomeControl.kt`) is the only code touching Google's Home APIs SDK, behind a small `HomeSource` interface. `Glasses.kt` and `MainActivity.kt` render the model.

**Tech Stack:** Kotlin, Android (minSdk 31), Google Home APIs Android SDK (downloaded, beta), Meta DAT 1.0.1 display DSL, JUnit 4, GitHub Actions.

**Spec:** `docs/superpowers/specs/2026-11-29-google-home-control-design.md`

## Global Constraints
- Package / applicationId: `app.displaystream.gemini`; debug key SHA-1 `8E:75:C3:12:87:F0:C7:3D:DC:1E:BE:D9:EF:D0:D3:E2:85:B7:A9:E6` (keep `app/debug.keystore` unchanged so APKs install over the old one).
- Stay on DAT SDK 1.0.1.
- All work on branch `feature/google-home`; merge to `main` only after CI "Build Gemini Glasses APK" passes and the glasses test succeeds.
- The Home APIs SDK file is never committed to DisplayStream (public). CI gets it from private repo `djlab9er/home-sdk` using secret `HOME_SDK_TOKEN`.
- Glasses tap handlers post to the main thread (existing rule in `Glasses.kt`).
- Never show "All off ✓" unless a read succeeded and every listed device is known-off.
- Log each read and command through the existing `say()`/`AppLog`.
- User-facing steps are written for a phone (or the laptop browser for the SDK upload).

## Review Focus
- Read fails or times out → "Couldn't reach Google Home" + Retry, never "All off ✓" (test in Task 2).
- Device offline → listed as "offline" in the on/unknown list, not treated as off (test in Task 2).
- Device state unknown (`isOn == null`) → listed with "?" and counted as needing attention (test in Task 2).
- Two devices with the same name in different rooms (e.g. several "lamp") → row shows the room too (test in Task 2).
- More rows than fit on the lens → paged with Next (test in Task 2, `PAGE_SIZE = 4`).

---

### Task 0: One-time setup (the user, with phone-friendly steps from Claude)

Not code. Claude walks the user through each item in chat and waits for confirmation.

- [ ] **Step 1:** On the laptop, sign in at Google Home Developers and download the Home APIs Android SDK. Tell Claude what the download contains (file names), so Task 1 knows whether it's an AAR or a Maven-repo folder.
- [ ] **Step 2:** On github.com, create private repo `djlab9er/home-sdk` and upload the SDK files to its root through the website.
- [ ] **Step 3:** Create a fine-grained personal access token: repository access = only `home-sdk`, permission Contents = Read-only. Save it in DisplayStream → Settings → Secrets and variables → Actions as `HOME_SDK_TOKEN`.
- [ ] **Step 4:** Google Cloud console (phone browser, desktop site): create a project, set up the OAuth consent screen (External, Testing, add the user's Google account as a test user), create an OAuth client of type Android with package `app.displaystream.gemini` and the SHA-1 above. Note the project number for Task 3.

Done when: user confirms all four, and the SDK file list and project number are in the chat.

### Task 1: Build wiring (SDK from private repo + unit tests in CI)

**Files:**
- Modify: `.github/workflows/android-gemini.yml`
- Modify: `android-gemini/settings.gradle.kts`, `android-gemini/app/build.gradle.kts`
- Modify: `.gitignore` (ignore `android-gemini/home-sdk/`)

**Interfaces:**
- Produces: SDK classes available to `app`; `gradle testDebugUnitTest` runs in CI.

- [ ] **Step 1:** In the workflow, add an `actions/checkout@v4` step with `repository: djlab9er/home-sdk`, `token: ${{ secrets.HOME_SDK_TOKEN }}`, `path: android-gemini/home-sdk`. Change the build command to `gradle --no-daemon testDebugUnitTest assembleDebug`.
- [ ] **Step 2:** Point Gradle at the checkout: if Task 0 showed a Maven-repo folder, add `maven { url = uri("home-sdk/<folder>") }` to `dependencyResolutionManagement.repositories` and the SDK's coordinates to `dependencies`; if it's an AAR, use `implementation(files("../home-sdk/<file>.aar"))` plus the SDK's documented transitive dependencies. Add `testImplementation("junit:junit:4.13.2")`.
- [ ] **Step 3:** Push to `feature/google-home`. Expected: CI run "Build Gemini Glasses APK" on that branch passes. The resulting APK behaves exactly like today's (no Home code yet).
- [ ] **Step 4: Commit** `build: fetch Home APIs SDK from private repo; run unit tests in CI`.

### Task 2: Pure model (`HomeModel.kt`)

**Files:**
- Create: `android-gemini/app/src/main/java/app/displaystream/gemini/HomeModel.kt`
- Test: `android-gemini/app/src/test/java/app/displaystream/gemini/HomeModelTest.kt`

**Interfaces:**
- Produces:
  - `data class HomeDevice(val id: String, val name: String, val room: String?, val isOn: Boolean?, val online: Boolean)`
  - `sealed interface HomeState { object Loading; object NotConnected; data class Failed(val reason: String); data class Loaded(val devices: List<HomeDevice>) }`
  - `data class Row(val id: String, val label: String, val status: String, val canTurnOff: Boolean, val canTurnOn: Boolean)`
  - `data class HomeView(val title: String, val rows: List<Row>, val page: Int, val pageCount: Int, val showTurnAllOff: Boolean, val showRetry: Boolean)`
  - `fun homeView(state: HomeState, showAll: Boolean, page: Int = 0): HomeView`
  - `const val PAGE_SIZE = 4`

- [ ] **Step 1: Write the failing tests** (`HomeModelTest`):
  - `loadedWithTwoOn_listsOnlyThoseTwo`: devices Couch lamp(on), bedroom fan(on), Den Lamp(off) → title `"HOME — 2 things on"`, rows labels `["Couch lamp", "bedroom fan"]`, each status `"On"`, `canTurnOff == true`, `showTurnAllOff == true`.
  - `allOff_saysAllOff`: all known-off and online → title `"All off ✓"`, rows empty, `showTurnAllOff == false`.
  - `failed_neverSaysAllOff`: `Failed("timeout")` → title `"Couldn't reach Google Home"`, `showRetry == true`, title != `"All off ✓"`.
  - `notConnected_pointsToPhone`: title `"Open the phone app to connect Google Home"`.
  - `loading_saysChecking`: title `"Checking…"`.
  - `offlineDevice_isListedNotAssumedOff`: one off+offline device, rest off → rows contain it with status `"offline"`, title != `"All off ✓"`.
  - `unknownState_isListed`: `isOn = null` → status `"?"`, listed in the on/attention view.
  - `duplicateNames_showRoom`: two "lamp" (rooms Den, Bedroom), both on → labels `["lamp (Den)", "lamp (Bedroom)"]`; unique names have no room suffix.
  - `showAll_listsEverythingWithState`: `showAll = true` → all devices, off ones have `canTurnOn == true`, title `"HOME — all devices"`.
  - `paging`: 6 on devices → page 0 has 4 rows, `pageCount == 2`; page 1 has 2 rows.
- [ ] **Step 2:** Run `gradle testDebugUnitTest` (via CI push or locally). Expected: FAIL, unresolved `homeView`.
- [ ] **Step 3:** Implement `homeView` in `HomeModel.kt`. "Attention" = `isOn != false || !online`.
- [ ] **Step 4:** Push. Expected: CI passes, all `HomeModelTest` tests green in the log.
- [ ] **Step 5: Commit** `feat: home device model for lens and phone`.

### Task 3: SDK adapter (`HomeControl.kt`)

**Files:**
- Create: `android-gemini/app/src/main/java/app/displaystream/gemini/HomeControl.kt`
- Modify: `android-gemini/app/src/main/java/app/displaystream/gemini/App.kt` (call `HomeControl.init(this)`)

**Interfaces:**
- Consumes: `HomeDevice` (Task 2).
- Produces:
  - `interface HomeSource { suspend fun isConnected(): Boolean; suspend fun devices(): List<HomeDevice>; suspend fun setOn(id: String, on: Boolean): Boolean }`
  - `object HomeControl : HomeSource { fun init(context: Context); fun requestPermission(activity: ComponentActivity); suspend fun allOff(): Int /* number that failed */ }`

- [ ] **Step 1:** Implement with the SDK's `HomeClient` (Home.getClient with the light and on/off plug device types and the `OnOff` trait; follow the downloaded SDK's sample for exact names). `devices()` reads the first structure, keeps devices that have `OnOff`, maps name/room/onOff/online, and has a 10 s timeout that throws (the caller maps it to `HomeState.Failed`). `setOn` returns false on error. Log every call.
- [ ] **Step 2:** Permission: `requestPermission` uses the SDK's permission launcher registered from `MainActivity`; `isConnected` checks the permission state.
- [ ] **Step 3:** Push. Expected: CI passes.
- [ ] **Step 4: Commit** `feat: Google Home adapter`.

### Task 4: Phone app section + first real test

**Files:**
- Modify: `android-gemini/app/src/main/java/app/displaystream/gemini/MainActivity.kt`

**Interfaces:**
- Consumes: `HomeControl` (Task 3), `homeView`, `HomeState` (Task 2).

- [ ] **Step 1:** Add a "GOOGLE HOME" section (existing `section()`/`card()`/`button()` helpers): a "Connect Google Home" button when not connected; otherwise "Connected: N lights and plugs", a Refresh button and the `homeView(..., showAll = true)` rows with On/Off buttons.
- [ ] **Step 2:** Push; CI passes. Tell the user: download artifact `Gemini-Glasses-debug-apk` from the run named after this commit, install over the old app.
- [ ] **Step 3: First test (user, on the phone):** (a) Connect → Google's screen → pick home; (b) the list matches the Google Home app's on/off states; (c) toggle one Hue and one Cync light; (d) Wi-Fi off, mobile data on, repeat (b)-(c). Expected: all pass. If Hue/Cync are missing, stop and report before Task 5.
- [ ] **Step 4: Commit** `feat: Google Home section in phone app`.

### Task 5: Lens "Devices" screen

**Files:**
- Modify: `android-gemini/app/src/main/java/app/displaystream/gemini/Glasses.kt` (`home()`, `actions()`, new `devicesScreen()`)

**Interfaces:**
- Consumes: `HomeControl`, `homeView`, `HomeState`, `PAGE_SIZE`.

- [ ] **Step 1:** Add a "Devices" button to the Gemini start screen (keep Speak primary; if the button group can't fit 4, put "Devices" on its own row).
- [ ] **Step 2:** `devicesScreen(showAll: Boolean, page: Int)`: shows "Checking…", reads devices, renders `homeView`. Each row: label + status + Off (or On in Show all). Bottom: "Turn all off" (when `showTurnAllOff`), "Show all"/"On only", "Next" (when `pageCount > 1`), "Back" (to Gemini start). Retry button when `showRetry`. All taps go through `mainHandler.post`.
- [ ] **Step 3:** After any command: re-read after 2 s; if a device still hasn't changed, its status becomes `"didn't respond"` for that redraw.
- [ ] **Step 4:** Push; CI passes. Tell the user the run name and "install over".
- [ ] **Step 5: Glasses test (user):** Start Gemini → Devices: list matches reality; Off on one device works; Turn all off → "All off ✓"; Show all → turn one back on; repeat on mobile data with the phone app in the background. Pasted logs/screenshots are read before any fix.
- [ ] **Step 6: Commit** `feat: Devices screen on the lens`.

### Task 6: Merge and record

- [ ] **Step 1:** Merge `feature/google-home` into `main` (as "Merge feature/google-home"); confirm the CI run on main passes; tell the user that run name.
- [ ] **Step 2:** Update project docs `claude/gemini-glasses-status.md` and `claude/google-home-control.md` with how to use Devices and anything learned.
