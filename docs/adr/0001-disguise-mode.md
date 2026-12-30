# ADR 0001: Disguise mode (Hide as Tasks)

- Status: Proposed. It becomes Accepted when this ADR merges.
- Date: 2026-12-05
- Updated: 2026-12-06, after device testing on API 24, 30 and 34: the hand-off, the toggle's closing step, and payment-notification clearing
- Updated: 2026-12-11, after review: aligned with the product code in #796. This covers the Recents card, the cold start, the User PIN rule, Erase, the failed-switch rollback, and the plan and size.
- Target release: 6.1. This isn't part of 6.0.0.
- Code reviewed: `master` at `f715a59b9465209eefc995055d75a3a66d186a2e` (#765, committed 2026-12-04)
- Rebased onto `master` at `815605b734fe2317199c372563c6557901d302bb` (#781) on 2026-12-07. Later master changes don't alter the disguise-mode design recorded here.
- Source: the Sentinel Watch disguise mode design spec, version 2 of 5 December 2026 (referred to below as "the spec")
- Scope of this change: documentation only. No product code changes.

## Context

Some users want the phone's home screen to stop advertising a Bitcoin wallet. The usual cases are a border check, a theft, or someone else picking up the phone for a moment. Sentinel is watch-only, but its collections still show balances, addresses and transaction history, so a quick look can still reveal a lot.

The proposal is a setting called **Hide as Tasks**. It replaces Sentinel's launcher icon and label with a generic Tasks icon. Tapping that icon opens a small to-do app that actually works. Five quick taps on the Tasks title open Sentinel. If a User PIN is set, the PIN pad still appears.

This is plausible deniability against a quick look. It isn't forensic hiding. The package name `com.samourai.sentinel` and the application label Sentinel still show in Settings > Apps, in ADB and anywhere else the system lists installed apps.

Disguise mode mainly covers the app while it isn't open or running. While Sentinel is running it does only two things: it holds back payment notifications, and it keeps Sentinel's card in Recents reading "Tasks" with no thumbnail (see "Recents while hidden"). Hiding anything else about Sentinel while it is open or running is an explicit non-goal. That includes Sentinel's own network traffic, such as Tor.

### What the code looks like today

These points were checked against the commit above:

- **Build targets.** `app/build.gradle` sets `minSdkVersion 24`, `targetSdkVersion 33` and `compileSdkVersion 35` for both flavors. The production `applicationId` is `com.samourai.sentinel`, with the label Sentinel. Staging uses `com.samourai.sentinel.staging`, with the label Sentinel Beta.
- **Launcher.** MAIN/LAUNCHER sits on `com.samourai.sentinel.ui.MainActivity`, which is `exported="true"` and uses the `AppTheme.Splash` theme with the Sentinel splash logo. There's no `activity-alias` and no icon-switch code. `HomeActivity` still has its old launcher entry commented out.
- **PIN lock.** When `PrefsUtil.isPinConfigured()` is true, `MainActivity.onCreate` adds `LockScreenDialog` with `PURPOSE_UNLOCK` and the message "Enter pin code". Otherwise it goes straight on. The pad sets `FLAG_SECURE` on its host window while it shows.
- **Idle timeout.** `AccessFactory.TIMEOUT_DELAY` is 15 minutes. `SentinelActivity.onUserInteraction` refreshes it (#290, #408). `MainActivity` is a plain `AppCompatActivity`, so the pad itself never refreshes the timer.
- **Settings PIN gate.** `MainSettingsFragment.requirePin` already gates on `prefsUtil.isPinConfigured()` and checks the PIN through `PinVault.verify`. See "Status of the Export/Erase PIN gate" below.
- **Settings layout.** `res/xml/main_preferences.xml` has a Wallet category containing User PIN code, scramble, haptics, Street mode and Whirlpool auto labels.
- **Sentinel backup.** `PrefsUtil.export()` and `import()` use reflection over declared prefs and skip anything named in `PREFS_OMITTED_FROM_BACKUP`. A new pref goes into the backup unless it's added to that set.
- **System backup.** System backup and device-to-device transfer are already off. Since #695 the app sets `allowBackup="false"` and `fullBackupContent="false"`, and its `dataExtractionRules` exclude every domain.
- **Erase all Sentinel data.** This runs behind the PIN gate. It stops Tor, clears the Community Dojos list, the PayNym cache, database rows, Dojo state, prefs, PIN state and payload files, then restarts at `HomeActivity` with `NEW_TASK | CLEAR_TASK`.
- **Shortcuts and widgets.** The app publishes no static or dynamic shortcuts (no `shortcuts.xml` and no `ShortcutManager` calls) and has no app widgets.
- **kmp-tor and task removal.** `app/src/main/res/values/attrs_tor_kmp.xml` sets `tor_service_stop_service_on_task_removed` and `tor_service_if_foreground_exit_process_on_destroy_when_task_removed` to true. `app/src/main/AndroidManifest.xml` wires those values as kmp-tor meta-data (`io.matthewnelson.kmp.tor.stop_service_on_task_removed` and `io.matthewnelson.kmp.tor.if_foreground_exit_process_on_destroy_when_task_removed`). On paper, removing a task of the app could therefore stop Tor and then end the process. But Tor itself runs inside the app process through kmp-tor's `TorRuntime` (`SentinelTorManager`). The manifest declares no Tor service, so these flags have no service to act on, and the app posts no Tor notification. See risk 3 in "Mismatches and risks found in review".
- **Other components.** A `FileProvider` exists at `${applicationId}.provider` for existing share flows. `POST_NOTIFICATIONS` is already declared.

### Status of the Export/Erase PIN gate

The spec describes a bug in `requirePin`: it checked only `prefsUtil.pinHash`, so a PIN stored the newer way (after #317) skipped the pad for Export Sentinel Backup and Erase all Sentinel data. **That bug is fixed on `master`.**

- Issue #288 was addressed by #627, "Settings: ask for the PIN when it is stored in PinVault", merged in `8e13a6b4` on 2026-11-23. `requirePin` and the result handler now check `isPinConfigured()`, and they verify through `PinVault.verify`.
- #663, merged 2026-11-29, guards a dismissed gate pad and adds review tests.
- #752, for #708, merged 2026-12-03, ignores a late remove-PIN result after the pad is dismissed.

The release-order condition in the spec ("after the Export/Erase PIN-gate fix") is therefore already met. The first draft of the spec described the code as it was before #627; version 2 of the spec already records the fix.

## Decision

The following is the proposed design. The maintainer decisions that settle the review points are listed at the end of this ADR.

### Two launcher aliases, keeping the existing component name

- The real activity is renamed to `EntryActivity`. That's the existing `MainActivity` code, still using `AppTheme.Splash`, still portrait, and now `exported="false"`. Call sites that start the lock screen by class name (`SentinelActivity`, `MainActivity.relockIntent`, and the tests that name it) are updated to the new class name.
- MAIN/LAUNCHER sits on an activity-alias named `com.samourai.sentinel.ui.MainActivity`. That alias targets `EntryActivity`, is enabled by default, is exported, and keeps the Sentinel icon and label, with no overriding icon or label of its own. Launchers and pinned shortcuts store the component name, so existing home-screen icons keep working on the 6.1 update, including for users who never hide.
- A `StealthLauncher` alias (`com.samourai.sentinel.StealthLauncher`), disabled by default and exported, targets a new Tasks activity. It has a generic round-check icon and the label Tasks.
- The Tasks activity is not exported, is portrait, uses its own neutral theme, and declares its own `android:taskAffinity` (the application ID plus `.tasks`). It has no Sentinel branding in the window, status bar or task description.
- `TasksEntryActivity` is a tiny non-exported subclass of `EntryActivity` with a neutral theme (a plain window background in light and dark, and on API 31 and later a neutral system splash icon), the label Tasks and the generic icon. Only the Tasks hand-off starts it, so the Sentinel splash logo and the Android 12 system splash icon don't show before the PIN pad. Normal launches through the main alias are unchanged and still use `EntryActivity` with `AppTheme.Splash`.
- A small `DisguiseController` owns the switch. It reads each entry with `getComponentEnabledSetting`, treating the default state as the manifest value (main enabled, stealth disabled). It writes only when the state actually differs, including in the startup repair, so users who never hide cause no writes. It enables the destination alias first, reads that state back, and only then disables the other alias. It always passes `DONT_KILL_APP`. On API 30 and later it also passes `PackageManager.SYNCHRONOUS` and runs off the main thread. API 33 adds `setComponentEnabledSettings`, which can apply both changes atomically, but because older versions have no batch call, the same enable-then-disable order is used on every API level. If the read-back doesn't match, it stops without disabling anything. If disabling the other alias then fails, it puts the destination alias back to the state it had before, as far as it can, and only then reports the failure, so a failed switch doesn't leave both icons showing. The stored setting is restored as well, and the startup repair below tries again if the rollback itself fails. On startup it repairs any mismatch with the stored preference, for example after an upgrade, a crash mid-switch, a power loss before an asynchronous write finished, or a user who clears app data. Both aliases are never disabled at the same time.
- The toggle ends in a known state, whichever icon started Sentinel. After the confirmations and the PIN check, a dialog that can't be dismissed (not by a tap outside it, and not by Back) tells the user that Sentinel will close now. Nothing has changed at that point. When the user taps OK, the switch runs as above, and then Sentinel's whole task is closed: the app's tasks are removed through `ActivityManager.AppTask.finishAndRemoveTask()`, with `finishAffinity()` and `finishAndRemoveTask()` on the screen as a fallback. If the switch fails, Sentinel stays open and the icon and the setting are as they were. The dialog comes before the switch because disabling the launcher entry a task was started from makes Android 11 and later finish that whole task, so a dialog shown afterward is never seen. Calling `finishAndRemoveTask()` on Settings alone doesn't close Sentinel either, because Settings isn't the task root and the call acts like `finish()`. Device testing on API 24, 30 and 34 showed that removing the task doesn't stop Tor or end the process (see the kmp-tor risk below).
- The code is written fresh. The pattern is well known, for example from Photok's [PR #52](https://github.com/leonlatsch/Photok/pull/52), but no files are copied, which keeps Apache 2.0 code out of this tree.

### A Tasks app rather than a Phone, calculator or notepad disguise

Other apps already use the obvious decoys. Photok hides behind a Phone icon and a dialer code. Samourai's stealth mode, which Ashigaru inherits, offers a calculator, a VPN, a QR scanner and a notepad. Signal offers icon and name changes, but they still open Signal.

A dialer code depends on the phone delivering the code, which not every phone does. Copying Ashigaru's decoys would make Sentinel look like a known wallet disguise. A to-do list is ordinary on a home screen and needs no dialer or other system APIs. It has to stay a to-do app: one-line titles with a check, a due date and a priority. There's no notes field or free-text body, so it can't be mistaken for Ashigaru's notepad.

The Tasks screen is built with the Material Components already in the app (`com.google.android.material:material:1.4.0-beta01`), styled to look like Material You. There's no app-wide bump to Material 3.

### The five-tap title gesture, with no user-set code

- Five taps on the title "Tasks" in the top app bar open Sentinel, as long as the fifth tap lands within 3 seconds of the first. Those constants are final.
- The count is kept in memory only. It resets after 3 seconds, when the screen pauses, and on a match.
- The taps give no ripple, pressed state, sound, haptic or toast.
- Touches and accessibility click actions count toward the same five taps. A small custom title view overrides `performClick` and calls `super`, and it turns off its sound effect so a click stays silent. When a screen reader or switch access is on, the window is 10 seconds instead of 3, because five double-taps take longer. TalkBack will read the title as actionable; that's accepted.
- A match starts `TasksEntryActivity` with `FLAG_ACTIVITY_NEW_TASK` and `FLAG_ACTIVITY_CLEAR_TASK`, so Sentinel opens in its own task (or a cleared existing one) and the normal lock flow runs. The Tasks activity then calls `finishAndRemoveTask()`, which removes the Tasks task, so no Tasks card is left in Recents. Device testing with Tor on, on API 24, 30 and 34, showed that this doesn't stop Tor or end the process.
- There's no setup screen, no stored code and no Settings entry beyond the confirmation text.

Without a user-set code there's nothing to forget, nothing to store, and no new secret that needs protecting or backing up. The gesture is the same on every install and will be in the user docs, so it should be treated as public. The User PIN is still what unlocks the wallet.

### Features in scope and features left out

In scope:

- Four views by due date. Today shows tasks due today plus open overdue tasks. Tomorrow and Upcoming cover later dates, and Backlog holds tasks with no due date.
- An add and edit bottom sheet with a title (one line, up to 200 characters), a due date (Today, Tomorrow, Pick date or None) and a priority (High, Medium or Low, with Medium as the default).
- Round checks. Completed tasks are struck through and stay until cleared.
- Sorting puts open tasks first, then by priority, then oldest first.
- Each view shows "N of M done" with a progress indicator.
- Swipe to delete, with a 5-second Undo.
- An overflow menu with Import tasks, Export tasks and Clear completed.
- Light and dark themes that follow the system, using a static neutral palette with no Sentinel colors or typography.

Left out: sub-tasks, tags, repeating tasks, focus mode, streaks, keyboard shortcuts, drag-and-drop or custom sort, other bulk actions, a deleted-task view, reminders or notifications, accounts or sync, network access, widgets, notes, sharing, search and an in-app theme switch. The Tasks app posts no notifications, requests no permissions and makes no network calls. Starting the process from the Tasks icon makes none either; see "Cold start while hidden".

### A separate to-do store

Tasks are stored in their own app-private file, written atomically. The file isn't in `PrefsUtil` and isn't a payload file. It is never part of Export Sentinel Backup or Import Sentinel Backup. System backup is already disabled app-wide, so no extra backup rule is needed.

### JSON file format and the import-merge rule

Export uses `ACTION_CREATE_DOCUMENT` with the type `application/json` and the suggested name `tasks-export-YYYY-MM-DD.json`. Import uses `ACTION_OPEN_DOCUMENT` and accepts `application/json` and `text/plain`. Neither needs a storage permission, a `FileProvider` or a share intent. JSON uses the platform's `org.json`. The export format is version 1, as specified, and is treated as a stable public format.

```json
{
  "version": 1,
  "exported": "2026-11-27T06:13:00Z",
  "tasks": [
    {
      "id": "7b0f2c9e-3d41-4a8e-9f6a-2c1d5e8b7a10",
      "title": "Call dentist",
      "done": false,
      "created": "2026-11-26T02:10:00Z",
      "due": "2026-11-26",
      "priority": "high"
    }
  ]
}
```

| Field | Type | Rule |
|---|---|---|
| `version` | number | Required. Must be 1 |
| `exported` | string | Written on export, ignored on import. ISO 8601 UTC |
| `tasks` | array | Required. Up to 2,000 items |
| `id` | string | Required. A UUID, unique within the file |
| `title` | string | Required. 1 to 200 characters after trimming |
| `done` | boolean | Required |
| `created` | string | Required. ISO 8601 UTC with a trailing Z |
| `due` | string or null | Optional. `YYYY-MM-DD`, or null for Backlog |
| `priority` | string | Optional. `high`, `medium` or `low`. Medium when missing |

- **Import merges.** A task is added only if its `id` isn't already on the list. Existing tasks are never replaced, edited or deleted. Two tasks with the same title but different ids are both kept.
- **Rejection.** The whole file is rejected, with "Couldn't import this file" and no change to the list, when any of these is true:
  - it isn't valid JSON;
  - `version` isn't 1;
  - it's over 1 MB;
  - it holds more than 2,000 tasks;
  - any task is missing a required field or has a wrong type or format.
- **Cleanup.** Unknown fields are ignored and never written back. Line breaks in a title become spaces.
- **No Sentinel traces.** The file, its name and its MIME type carry no Sentinel string, package name or version. The file is plain, unencrypted text.

### PIN interaction

- The gesture always starts `TasksEntryActivity`, so `LockScreenDialog`, `PinVault` and the 15-minute timeout apply unchanged. The gesture isn't a second PIN.
- Hide as Tasks requires a User PIN. The gesture is the same on every install and should be treated as public, so a hidden install with no PIN would open the wallet for anyone who knows it. Turning it on with no PIN set stops at a "Set a User PIN first" dialog, and nothing changes.
- Turning it on is also PIN-gated through the existing unlock pad and `PinVault` check. The PIN is checked again after the confirmations and before the switch, in case it was removed in between. The code never reads `pinHash` alone and doesn't add a third "is a PIN set" check.
- Removing the User PIN is blocked while Hide as Tasks is on. The user has to turn Hide as Tasks off first.
- Turning it off still works without a PIN. That keeps an install that was hidden before this rule from getting stuck, so the way back is always open. When a PIN is set, turning it off is PIN-gated.
- From the first frame of the hand-off until the PIN is accepted, the task reads as Tasks in Recents, because the label and icon are set on `TasksEntryActivity` in the manifest. After unlock it keeps reading Tasks while Hide as Tasks is on; see "Recents while hidden".

### Settings

Hide as Tasks goes in the Wallet category after Street mode and is off by default. Turning it on shows a confirmation that covers:

- the icon change and launcher delay;
- that Sentinel will close when the change is done;
- that Tasks opens a to-do app;
- the gesture, which the user must acknowledge;
- the User PIN reminder (Hide as Tasks can only be turned on when a User PIN is set);
- that long-press, App info and the uninstall prompt still say Sentinel, as does Settings > Apps;
- that payment notifications are off while Hide as Tasks is on;
- that pinned shortcuts should be removed;
- that there's no hidden recovery gesture, and the way back is to uninstall and restore from a backup.

The confirm button has a 5-second countdown, followed by a final confirm. Turning it off uses a shorter confirm. Both directions end with the closing dialog described above, which comes before the switch. Street mode is unchanged and can be on at the same time.

### Erase

Erase all Sentinel data first restores the main alias, disables `StealthLauncher`, deletes the to-do list, and clears the payment notifications that are showing together with the ids recorded for them (those ids live in their own preferences file, which the wipe doesn't reach). Only then does it run the existing wipe. If the icon switch fails, the wipe doesn't run and the to-do list stays as it was, so the user is never left with a hidden, empty install.

When Hide as Tasks is on, or when the to-do list has items, the confirmation adds this warning:

> This also deletes your Tasks to-do list. It isn't included in Export Sentinel Backup and can't be restored afterward. To keep a copy, export it from Tasks first.

When Hide as Tasks is off and the list is empty, the extra warning isn't shown.

### Backup

The Hide as Tasks pref is added to `PREFS_OMITTED_FROM_BACKUP`. The to-do list is a separate file, so it stays out without a special case. Export Sentinel Backup holds nothing about disguise mode. Import Sentinel Backup never hides the icon and leaves the device's setting as it is. A new install, or a wipe, starts with Hide as Tasks off and an empty list.

### Notifications while hidden

- Payment notifications are not posted while Hide as Tasks is on, and any that are already posted are cleared when the user hides. The system prints the application name, Sentinel, above every notification, so even a neutral "Payment received" line would give the app away. Users lose payment alerts while hidden. Clearing cancels, by tag and id, each payment notification this version posted (their ids are kept in a short list), and also cancels what the system lists as a payment notification: the `payment` tag, or the payments channel on API 26 and later. Recording the ids is a robustness measure: the clear doesn't depend on the system's listing of active notifications. Notifications posted by an earlier version carry no tag, and on API 24 and 25 have no channel, so they may not be cleared; that case is not yet verified on device.
- Import notifications are unchanged. They come from a foreground service the user starts inside the app, and the service stops with the task.
- Tor has no notification to change. It runs inside the app process, and the app posts no Tor foreground notification.

### Recents while hidden

A card in Recents can show Sentinel's name and a screenshot of the last screen. That would undo the disguise after the user unlocks and presses Home. So while Hide as Tasks is on, every Sentinel screen shows as Tasks in Recents and keeps no thumbnail. This is an explicit decision, not part of the general "while running" non-goal. #796 ships it as follows:

- `HiddenSession` registers one `ActivityLifecycleCallbacks` in `SentinelApplication`. It covers every Sentinel screen, including the lock and PIN screens and the migration screens. It skips only `TasksActivity`, which already has its own label and icon.
- On create and on resume, while hidden, it sets `FLAG_SECURE` on all API levels (24 and later) and, on API 33 and later, calls `setRecentsScreenshotEnabled(false)`. So no live wallet thumbnail is kept.
- The screenshot policy, `screenshotsBlocked(displaySecure, hideAsTasks)`, treats Hide as Tasks like Disable screenshots. `SentinelActivity.onResume`, a closing PIN pad and the Disable screenshots switch therefore never clear `FLAG_SECURE` while hidden.
- It sets a neutral `TaskDescription`: the label "Tasks" and the Tasks icon. It uses `TaskDescription.Builder` on API 33 and later, the constructor that takes an icon resource on API 28 to 32, and a bitmap icon on API 24 to 27.
- Nothing changes while Hide as Tasks is off. Switching either way closes Sentinel's task, so the next screens start clean.

What this doesn't do:

- An unlocked screen is still visible to someone looking at the phone while the app is open.
- Recents still shows an entry, labeled Tasks. It isn't removed.
- The system's own pages, such as App info and Settings > Apps, still say Sentinel (risk 10).

### Cold start while hidden

Tapping the Tasks icon with no process running starts `SentinelApplication`. The Tasks screen itself makes no network calls, so the app must not make any either. While hidden:

- `SentinelApplication.onCreate` doesn't start Tor, and the foreground observer doesn't restart it while it's held back.
- Tor starts once, when the first Sentinel screen is created in that process, if Tor is enabled. On the hand-off that is `TasksEntryActivity` and the PIN pad.
- The rest of the local startup work, which is the launcher repair, the Tor setup and the label migration, makes no network calls.

When Hide as Tasks is off, Tor starts at launch as before.

### Size budget

The first estimate for the whole feature was about 750 to 1,100 lines of new Kotlin and XML, excluding tests and docs, with no new dependencies. That was too low. The feature ships as one product-code PR, #796, and the review points on it were fixed in that PR. It isn't split.

What #796 contains, compared with `master` at `815605b7`: 10 commits and 75 files, +6,074 and -72 lines in total.

| Part | Lines |
|---|---|
| Product code and manifest | +2,150, -53 |
| Resources | +767 |
| Tests | +3,157, -19 |

The product code covers the aliases, the hand-off, the Tasks app and the gesture, JSON import and export, Settings, the PIN rule, Erase, backup, payment notifications, the Recents handling and the cold-start Tor deferral. User docs aren't part of #796. There are no new dependencies. If the scope grows again, it gets cut rather than the budget raised: nothing from the left-out list, no second disguise, no secret-code receiver and no work on hiding Tor traffic.

### Decisions carried over from the spec

1. The user taps the title five times to open Sentinel. There is no code to set.
2. The Sentinel backup carries nothing about disguise mode, and a restore never hides the icon.
3. Erase restores the Sentinel icon first, then clears the to-do list and the payment notifications. It aborts if the switch fails, and it shows the to-do warning under the conditions above.
4. There's no hidden recovery gesture. If the gesture doesn't work, the way back is to uninstall and restore from a backup.
5. Tor has no notification to change, and the app's Tor traffic isn't hidden. See "Non-goals".
6. The feature ships in 6.1, after 6.0.0 and after the Export/Erase PIN-gate fix. The fix is already merged (#627). The feature doesn't depend on in-app updates.
7. The Tasks app is a lightweight to-do app with JSON import and export through the system file picker, built with the Material Components already in the app.
8. Hide as Tasks requires a User PIN, and the PIN can't be removed while it's on. Turning it off never needs one.
9. While hidden, Sentinel's card in Recents reads Tasks and keeps no thumbnail.
10. While hidden, a cold start makes no network calls. Tor starts on the first Sentinel screen.

## Non-goals

- **Hiding Sentinel's network traffic is a non-goal.** Tor runs inside the app process and the app posts no Tor notification, so there is nothing to retitle or suppress. Once Sentinel is unlocked and running, its Tor and Dojo traffic is not disguised, and Tor isn't stopped for the sake of the disguise. The only change is the cold-start deferral above, which keeps the Tasks icon itself from starting Tor. No follow-up work is planned. The import notification is treated the same way: it stays as it is, because the app is open or running.
- Hiding anything while Sentinel is open or running, other than the payment-notification rule and the Recents rule above.
- Hiding the package name, the application label in Settings > Apps, or anything visible over ADB or to a forensic inspection.
- A user-set code, a dialer or secret-code entry point, or a second disguise.
- Any feature from the left-out list above.

## Consequences

- Every user gets a main launcher alias, not only users who turn the feature on. Because that alias keeps the existing component name `com.samourai.sentinel.ui.MainActivity`, home-screen icons should survive the 6.1 update.
- Two exported launcher components exist. Only one is enabled at a time.
- Settings gains one row with a PIN gate built on the existing `requirePin` pattern. After a confirmed switch, Sentinel's task is closed on purpose, which can stop Tor and end the process.
- Erase gains a step before the wipe, plus a conditional warning.
- `PREFS_OMITTED_FROM_BACKUP` gains one entry.
- Payment notifications are off while the icon is hidden.
- Hide as Tasks needs a User PIN, and removing the PIN is blocked while it's on.
- While hidden, every Sentinel screen sets `FLAG_SECURE`, so screenshots and screen recording are blocked there whatever the Disable screenshots setting says. Recents shows a card labeled Tasks with no thumbnail.
- A process started from the Tasks icon doesn't start Tor until the first Sentinel screen opens.
- A device with Play Protect may warn about icon switching. That has to be tested on a sideloaded build before release.
- Users who rely on the gesture lose access if it fails on their device. The documented recovery is to uninstall and restore from a backup.

## Mismatches and risks found in review

1. **The launcher component name would have changed on upgrade for everyone.** Today's launcher component is `com.samourai.sentinel.ui.MainActivity`. Moving MAIN/LAUNCHER to a new name such as `com.samourai.sentinel.MainLauncher` would change the component every launcher has stored, even for users who never turn the feature on. Many launchers drop or break home-screen icons when the stored component disappears. This is settled by keeping the old name: `com.samourai.sentinel.ui.MainActivity` becomes the main alias, and the real activity class moves to `EntryActivity`.
2. **Task affinity, `NEW_TASK` and `finishAndRemoveTask()`.** If the Tasks activity and the lock activity shared the default task affinity, starting the lock activity with `FLAG_ACTIVITY_NEW_TASK` from inside the Tasks task could put it into that same task. `finishAndRemoveTask()` would then close Sentinel along with it. This is settled by giving the Tasks activity its own `taskAffinity` and starting the hand-off with `NEW_TASK | CLEAR_TASK`, then calling `finishAndRemoveTask()` on the Tasks activity, which removes only the Tasks task. Device testing confirmed the hand-off on API 24, 30 and 34, including with a Sentinel task already in the background.
3. **kmp-tor and task removal.** In the app's kmp-tor config, `stop_service_on_task_removed` and `if_foreground_exit_process_on_destroy_when_task_removed` are both true. Those flags are set in `app/src/main/res/values/attrs_tor_kmp.xml` and declared as meta-data in `app/src/main/AndroidManifest.xml`. Removing a task of the app, whether by `finishAndRemoveTask()` or by a swipe from Recents, could therefore be expected to stop Tor and then end the process once the foreground service is destroyed. Device testing with Tor on, on API 24, 30 and 34, showed that it doesn't: Tor kept running and the process never ended, with `finish()` and with `finishAndRemoveTask()` in the hand-off, after swiping the leftover Tasks card, and after confirming exit from the PIN pad. No Tor service exists to receive the task-removed callback. So the hand-off and the closing step after the toggle both remove the task. If the Tor integration changes later, this should be tested again.
4. **Disabling the alias behind the current task.** Users normally turn Hide as Tasks on from Settings, inside a task the system started through the main alias. Disabling that component, even with `DONT_KILL_APP`, makes Android 11 and later finish the task's activities before anything shown afterward can appear, and Android 7 does not. This is settled by ending the toggle on purpose, and asking first: the closing dialog comes before the switch, and OK runs the switch and closes the whole task. See also the kmp-tor risk above.
5. **Write order and read-back.** Before API 30, `setComponentEnabledSetting` updates the live state at once but persists the change to disk asynchronously, so a power loss in that window can undo it. `PackageManager.SYNCHRONOUS` arrived in API 30 (`PackageManager.DONT_KILL_APP` / `SYNCHRONOUS` flags). It writes the package-restriction state to disk before returning, and because that's synchronous disk I/O it must run off the main thread. API 33 only added `setComponentEnabledSettings`, the atomic batch call. Read the state back with `getComponentEnabledSetting`, write only when the state actually differs (including in the startup repair), use `SYNCHRONOUS` from API 30, and keep enable-then-disable on every API level.
6. **Launcher caching.** Launchers redraw icons and labels on their own schedule, sometimes only after a restart or reboot. The confirmation already says so. Tests should cover at least two launchers.
7. **Recents and the splash before the PIN pad.** `EntryActivity` (today's `MainActivity`) uses `AppTheme.Splash`, whose window background is the Sentinel splash logo. On API 31 and later, the system starting window may also use the Sentinel icon. Both appear before any of the activity's own code runs. This is settled for the Tasks hand-off by `TasksEntryActivity`, whose theme uses a plain window background and, on API 31 and later, a neutral system splash icon, and whose manifest label and icon are Tasks from the first frame. Normal launches through the main alias are unchanged. The pad's `FLAG_SECURE` blanks the Recents thumbnail while it shows. With no PIN set, the lock activity goes straight to `HomeActivity`, so "Tasks until unlock" only matters when a PIN is set. Device testing confirms that no Sentinel logo flashes before the pad. After unlock, the Recents card stays neutral; see "Recents while hidden".
8. **Material 3 isn't available at the current library version.** The app uses `com.google.android.material:material:1.4.0-beta01`, and Material 3 themes and components first shipped in 1.5.0. A bump isn't a new dependency, but it affects the whole app and needs its own review. This is settled by building the Tasks screen on the Material Components already in the app, styled to look like Material You. There's no Material 3 bump in this work.
9. **`ShortcutManager` has nothing to drop today.** The app publishes no static or dynamic shortcuts, so "drop app shortcuts before a switch" does nothing on current code. `ShortcutManager` is API 25 and later, so minSdk 24 needs a version check or `ShortcutManagerCompat` if that ever changes. Pinned shortcuts that a launcher created can't be removed by the app; a disabled target only leaves them broken. The confirmation text is the only real mitigation. No shortcut-management code is added.
10. **App info and uninstall still say Sentinel.** Most launchers offer App info on a long press of any icon, and it opens the system page titled Sentinel. Uninstall prompts also use the application label. This is a quick-look leak in the same category as Settings > Apps. The confirmation and the docs name it.
11. **The Storage Access Framework fits.** `ACTION_CREATE_DOCUMENT` and `ACTION_OPEN_DOCUMENT` exist on every supported API level and need no permission. The Tasks code must not use the existing `FileProvider`. Whether the system file picker or the media store records the creating app's name for an exported file wasn't checked in this review and is left for device testing.
12. **Gesture and accessibility.** A touch-only title that ignored accessibility actions would mean TalkBack and switch-access users couldn't open Sentinel while it was hidden, and it would also trigger the `ClickableViewAccessibility` lint check. This is settled by counting accessibility clicks toward the same five taps, with a 10-second window when a screen reader or switch access is on. TalkBack will read the title as actionable.
13. **Exported components on targetSdk 31 and later.** Both aliases carry intent filters, so each needs an explicit `android:exported`. A non-exported `EntryActivity` (and a non-exported `TasksEntryActivity`) behind an exported alias is the standard pattern, but it should be confirmed on device at both ends of the API range.
14. **Other platform rules.** None of these block the design:
    - Android 13 notification permission: the Tasks app posts no notifications, and `POST_NOTIFICATIONS` is already declared for the rest of the app.
    - Package visibility: only the app's own components are queried, so no `<queries>` entry is needed.
    - Staging: the staging flavor uses the same component class names under its own package.
15. **Other notifications posted while running.** Payment and import notifications are posted while the app runs and open `HomeActivity`. Payment notifications are not posted while hidden, and posted ones are cleared when hiding, because the system prints the application name on every notification. Import notifications stay as they are: the app is open or running. The app posts no Tor notification, so there is none to change.
16. **Play Protect.** Play Protect's behavior can't be settled in review. It has to be tested on a sideloaded build with Play Protect on before release, along with picker and media-store traces of the exported file and launcher differences. A fresh sideload of a build with `targetSdkVersion 33` was blocked by Play Protect on an API 34 Play image; that comes from the target SDK, not from disguise mode, and it's out of scope here.

## Maintainer decisions

These points were open for review and are now decided:

1. **Main launcher entry.** Do the rename. The real activity is renamed to `EntryActivity`, and an activity-alias named `.ui.MainActivity` points to it, so existing launcher icons keep working.
2. **Hand-off and Recents.** The hand-off calls `finishAndRemoveTask()` on the Tasks activity. The Tasks activity has its own task affinity, and the hand-off starts Sentinel with `NEW_TASK | CLEAR_TASK`. Device testing with Tor on showed it doesn't stop Tor or end the process.
3. **Closing Sentinel after the toggle.** The toggle ends by closing Sentinel's whole task, after the closing dialog and the switch, in that order.
4. **Material.** Stay on Material Components 1.4. There's no Material 3 bump.
5. **Splash before the PIN pad.** Keep `TasksEntryActivity` as specified: a tiny non-exported subclass of `EntryActivity` with a neutral theme, used only by the Tasks hand-off. Normal launches through the main alias are unchanged.
6. **Accessibility.** Accessibility clicks count toward the same five taps, with a 10-second window when a screen reader or switch access is on.
7. **Payment notifications while hidden.** Don't post payment notifications while hidden, and clear any that are already posted when the user hides.
8. **Import notifications and Tor.** Import notifications stay unchanged. The app posts no Tor notification, and hiding its Tor traffic is a non-goal. A cold start while hidden doesn't start Tor until the first Sentinel screen opens.
9. **Gesture constants.** Five taps within 3 seconds is final.
10. **File format.** The to-do store and the JSON export format are version 1, as specified, and are treated as a stable public format.
11. **Size and split.** The product code ships as one PR, #796, not split. Its size is recorded under "Size budget".
12. **Left for device testing.** Picker and media-store traces of the exported file, Play Protect behavior and launcher differences are not settled in this review. They stay for device testing. What closing the task does to Tor has been tested; see risk 3.
13. **Hide as Tasks needs a User PIN.** Turning it on is blocked until a User PIN is set, and the PIN can't be removed while it's on. Turning it off never needs one.
14. **Recents.** While hidden, every Sentinel screen shows as Tasks in Recents and keeps no thumbnail. See "Recents while hidden".
