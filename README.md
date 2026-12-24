# Medication Manager — Android

**Version 1.6** (versionCode 7) — status-bar inset fix (edge-to-edge top bar) — adds quantity-per-dose (e.g. take 2),
as-needed (PRN) medications logged on demand from Today, a month calendar
view with per-day adherence, and an optional PIN app lock (Settings →
App lock), on top of the home-screen widget, missed-dose follow-ups,
refill estimates, dark theme, day-of-week scheduling, Backup & Restore,
per-schedule "Take all" buttons, and the medical-cross icon. The version
is shown at the bottom of the Settings tab.

Developed by John Walker.

Native Android (Kotlin + Jetpack Compose) version of the web medication
manager in `~/Projects/medication-manager`. Same data model and JSON backup
format, so backups move freely between the web and Android versions.

## Features

- Today view: Morning / Lunch / Evening / Bedtime checklist with times taken,
  "mark all taken", progress, next-dose, due/past-due badges, stock decrement
  and low-stock refill warnings. Any single dose (Today, Calendar, or Missed
  yesterday) can be **Skipped** — excused from adherence/missed counts and
  reminders, reversible with Unskip — and adding a new med automatically
  skips today's already-past slots so they don't count as missed.
- Medications: quick-add/edit (name, dose, form, times of day, instructions,
  purpose, prescriber, pharmacy, stock/refill threshold, dates, notes),
  search, pause/resume, delete.
- Doctor: printable/shareable medication list — copy as text, share text, or
  share a CSV file.
- Reminders: per-schedule time + on/off (AlarmManager exact alarms with
  inexact fallback, rescheduled on boot/time change), notification
  permission + exact-alarm shortcuts, test reminder, and notification actions
  "Mark all taken" / "Snooze 10 min".
- Adherence: 7-day % plus a 14-day chart/history in Settings.

## Backup & Restore (Settings tab)

- **Export backup** — saves `medication-backup-YYYY-MM-DD.json` via the system
  file picker (same schema as the web app: meds, schedule times, reminder
  settings, taken history).
- **Share backup file** — sends the same JSON through the share sheet (e.g. to
  yourself by email/chat) for moving to another device.
- **Restore backup** — pick a backup file; the app first shows what's in it
  (medication/dose-record counts and current counts) and only replaces the
  current data after you confirm. Export a backup of the current data first
  if unsure.

## Build

Uses JDK 21 (the system Java 25 is too new for this Gradle/AGP):

```sh
cd ~/AndroidStudioProjects/MedicationManager
export JAVA_HOME=~/.local/share/jdks/temurin-21.0.13.1+2
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
