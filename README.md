# Shopping List

A shared shopping list and reminder app for a two-person household — built with
Firebase (Firestore + Auth + Cloud Messaging) and Jetpack-free plain Android
views in Java.

Both members see the same live list. Add items, tick them off, set dated
reminders that fire a push on both phones at the same time, and scan or tap an
NFC tag to add a staple. The 1×1 home-screen widget adds a tag's item in one
tap, without opening the app.

## What it does

- **Shared live list** — Firestore snapshot listener; changes appear on both
  phones instantly.
- **Households with an invite code** — one admin creates the household, the
  other joins with a short-lived code. No accounts to manage beyond Google
  sign-in.
- **Shopping + Reminders** — two list kinds. Shopping items go *pending →
  ordered*; reminders go *pending → done* and carry a due timestamp.
- **Server-side reminders** — a Cloud Function ticks every minute and pushes
  when a reminder is due, so both phones fire together even if the app is
  closed.
- **NFC tags** — write a blank NTAG213 from the admin screen, then a tap on the
  tag opens "Add <item>?" → one tap adds it. Duplicates are refused.
- **Home-screen widget** — a 1×1 widget per tag; tap it and the item is added
  with no app screen. Any household member can pin one.
- **Duplicate guard** — a pending item with the same name can't be added twice
  (case-insensitive). Ordered/done items don't block re-adding.
- **Next-day cleanup** — ordered/done rows are cleared the following calendar
  day, and every delete is logged so the other phone is notified.
- **Push on every change** — adding, ordering and deleting all fan out to both
  members' devices via FCM.

## Layout

```
app/src/main/java/com/midhun/shoppinglist/
  GateActivity.java        sign-in -> create/join household -> MainActivity
  MainActivity.java        tabs (Shop / Remind / Scan / Admin), live list, add sheet
  ScanActivity.java        NFC scan-to-add (private NDEF MIME type)
  TagAdminActivity.java    admin: write + manage NFC tags
  TagWidget.java           1x1 home-screen widget
  WidgetConfigActivity.java widget tag picker
  SettingsActivity.java    account, notifications, sign out
  auth/GoogleAuth.java     Credential Manager -> Firebase Auth
  data/Item.java           item model
  data/ItemsStore.java     add / complete / delete / cleanup + event log
  data/TagsStore.java      NFC tag config CRUD + duplicate check
  data/HouseholdStore.java households, members, invite codes, roles
  data/Repo.java           Firestore refs + queries
  nfc/NfcTag.java          tag UID <-> NDEF payload helpers
  push/PushRegistrar.java  writes devices/{uid}/tokens/{token}
  push/PushService.java    FCM service (foreground rendering)
  push/Notifications.java  channel + POST_NOTIFICATIONS + local notify
functions/index.js         notifyOnEvent + reminderTick (Cloud Functions)
firestore.rules            security rules: members read/write items, admin owns tags
firestore.indexes.json     the composite indexes the queries need
```

## Build

Requires JDK 17 and the Android SDK (compileSdk 35).

```bash
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./gradlew assembleRelease
```

Release signing reads `keystore.properties` from the project root:

```
release.storeFile=/abs/path/to/keystore.jks
release.storePassword=...
release.keyAlias=...
release.keyPassword=...
```

**That file, the keystore and `app/google-services.json` are not in this repo**
— bring your own (a Firebase project of your own with an Android app
registered under `com.midhun.shoppinglist`). The build fails loudly rather than
silently producing a debug-signed release if `keystore.properties` is missing.

## Deploy the backend

```bash
firebase deploy --only firestore:rules,firestore:indexes --project <your-project>
firebase deploy --only functions --project <your-project> --force
```

## Releases

APKs are attached to GitHub Releases. The `latest` URL is stable:

```
https://github.com/<owner>/shopping-list/releases/latest/download/ShoppingList.apk
```
