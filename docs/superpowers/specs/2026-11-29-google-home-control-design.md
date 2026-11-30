# Google Home control on the glasses — design (2026-11-29)

## Intent
The user is away from home and wonders whether they left lights or the bedroom fan plug on. From the Meta Ray-Ban Display glasses they want to (1) **see at a glance what's on right now** and (2) **turn it off**. Checking is as important as switching. Buttons on the lens; no voice needed.

## Goals
- Lens screen "Devices": lists only lights and plugs that are **currently on**, each with an Off button; "All off ✓" when nothing is on.
- "Turn all off" button: turns off every light and plug. The user confirmed nothing in the house must stay on (DillsCam is a Tapo camera, not on a plug).
- "Show all": every light and plug with its state, so something can be turned on too.
- Works **away from home** (phone on mobile data), same as the Google Home app.
- Reuses the existing Gemini Glasses app (`android-gemini/`), its glasses link, lens screens and tap handling.

## Non-goals (for now)
- Brightness, colours, scenes, TV/speaker media, camera, dishwasher, automations.
- Voice control through Gemini.
- Publishing the app; this is a personal build for one Google account.

## Anti-goals
- Breaking the current Gemini modes (Speak / Look / Translate / Pictures).
- Showing a stale state as if it were live (if state is unknown, say so; never show "All off ✓" when the app couldn't read devices).
- An in-app sign-in/OAuth code flow. Google's own permission screen, shown once by the SDK, is acceptable.
- Paid services.

## Constraints
- User works from a phone; installs APKs from GitHub Actions ("Build Gemini Glasses APK", artifact `Gemini-Glasses-debug-apk`). Builds use the fixed debug key, so new APKs install over the old one.
- Work on a branch, CI must pass, then merge.
- Glasses taps arrive on a background thread: handle them on the main thread (existing rule in `Glasses.kt`).
- Lens content is built with the DAT display DSL (`flexBox`, `text`, `buttonGroup`, `button`) via `Glasses.show {}`.
- Google Home APIs (Android, public beta): no Developer Console registration needed for personal testing; needs a Google Cloud project with an OAuth consent screen (user added as test user) and an Android OAuth client for package `app.displaystream.gemini` with the debug key SHA-1 `8E:75:C3:12:87:F0:C7:3D:DC:1E:BE:D9:EF:D0:D3:E2:85:B7:A9:E6`. Test device must be Android 10+ (app minSdk is 31, fine).
- The Home APIs SDK is **not on Google Maven**; it must be downloaded after signing in to Google Home Developers. The DisplayStream repo is **public** (GitHub Pages), so the SDK file should not be committed there (see Open questions).

## Approaches considered
1. **Home APIs inside Gemini Glasses (chosen).** Same device list as the Google Home app, including Hue and Cync (cloud-to-cloud) and Matter lights via the TV Streamer hub; remote control expected through Google's cloud. Free. One-time Google Cloud setup and one permission screen. Risk: beta SDK; cloud-to-cloud devices may expose fewer traits.
2. Home Assistant on an always-on home computer + glasses web page. No Google setup, but needs 24/7 hardware and re-adding every Hue/Cync/Matter device. Rejected: more setup, second system to maintain.
3. Commands through Google Assistant/Gemini on the phone. Rejected: no reliable way.

## Design
- **New file `HomeControl.kt`** (object): wraps `HomeClient` from the Home APIs SDK.
  - `init(context)`: build `HomeClient` with the device types/traits needed (light types and on/off plug types; `OnOff` trait).
  - Permission: if not granted, the **phone app** shows a "Connect Google Home" button that calls the SDK's `requestPermissions()` (needs an Activity). Lens shows "Open the phone app to connect Google Home" if not granted.
  - `devices()`: one structure (the user's home). Collect lights and plugs with an `OnOff` trait: name, room, on/off, online/offline.
  - `setOn(device, on)` and `allOff()`.
- **Lens flow:** the Gemini home screen gets a way into "Devices" (e.g. a button). The Devices screen:
  ```
  HOME — 2 things on
  Couch lamp     [Off]
  bedroom fan    [Off]
  [Turn all off] [Show all] [Back]
  ```
  - Reads fresh state each time it opens and after each command; shows "Checking…" while loading.
  - After a command, re-read and redraw; if a device didn't change within a few seconds, show it with "didn't respond".
  - Offline/unreachable devices are shown as "offline", not as off.
  - If reading fails: "Couldn't reach Google Home" + Retry. Never "All off ✓" on failure.
- **Phone app:** "Google Home" section: Connect button / status ("Connected: N lights and plugs"), and the same list for testing without glasses.
- **Logging:** use the existing `AppLog` for each read/command so logcat/test logs show what happened.
- **Build:** add the SDK as a local Maven repo / AAR; CI fetches it from wherever we store it (see Open questions).

## First test (proves the risky parts before polishing)
1. Permission granted; phone app lists all lights and plugs with correct on/off.
2. Hue and Cync devices appear and toggle.
3. On mobile data (Wi-Fi off), reading and switching still work.
4. With the phone app in the background (only the glasses in use), the Devices screen still reads and switches.

## Left to the builder
- Exact SDK classes, trait/type names and version (from the downloaded SDK and its docs).
- How many buttons fit on the lens; paging if the list is long.
- "Turn all off" has no confirm tap (builder's call, agreed reasoning: user confirmed everything can safely go off, and a stray tap only turns off lights; "Show all" can turn them back on).
- The Google Cloud setup is not done yet (assumption): the plan starts with a phone-friendly walkthrough, and the builder must verify the OAuth client uses package `app.displaystream.gemini` and the SHA-1 above (a mismatch fails silently at the permission screen).
- Naming of the entry button on the Gemini home screen (avoid clashing with the existing "Home" = back-to-start button; "Devices" suggested).

## Decided: where the SDK lives
- A **private** GitHub repo (e.g. `djlab9er/home-sdk`) holds only the Home APIs SDK file(s). The user downloads the SDK on the laptop and uploads it there through the GitHub website.
- The DisplayStream CI checks out that repo using a fine-grained access token (read-only, that one repo) saved as a DisplayStream Actions secret, and Gradle reads the SDK from that checkout (local Maven repo or AAR, depending on what the download contains).
- Building locally on the laptop was considered and rejected: it would break the phone install-from-Actions workflow and need the user at the laptop for every build.
