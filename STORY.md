# Shopping List — the story (v0.1 → v1.6)

A source document for the LinkedIn article. Everything here is verified from
the repo history, PLAN.md and RESUME.md.

**Repo:** https://github.com/midhunmanohar/shopping-list (public)
**Releases:** https://github.com/midhunmanohar/shopping-list/releases
**Latest:** v1.6 (versionCode 8), released 2026-12-20 22:08 IST, commit `70c198a`
**Platform:** native Android (plain Views, no Compose), Firebase only — no server, no laptop in the runtime path.

---

## The one-liner

A shared shopping list + reminder app for a two-person household. One household,
two phones, real-time sync. Built because the WhatsApp memo bot it replaced
cost more attention than the shopping itself.

---

## Why it exists

Before the app there was an OpenWA "memo bot": a WhatsApp message became a line
in `shopping-list.md` via a Gemini classify step. It worked, but it lived on a
laptop, it was a black box, and it didn't answer the real question — *did I
already add it?*

Decision: replace it with a real app that holds the answer on both phones, with
no server to keep alive. The requirement that mattered: **no laptop dependency**
— the laptop is the build machine only.

---

## The build, version by version

### v1.0 — the skeleton that worked (2026-12-18)
- Firebase-only architecture: Firestore (data), Firebase Auth (Google sign-in),
  FCM (push), two Cloud Functions (`notifyOnEvent`, `reminderTick`).
  **Decided after asking "why do we need EC2 at all?"** — and answering it: the
  only thing EC2 did was authentication and scheduling, both of which Firebase
  does natively. One SQLite file on a box turned into a managed database.
- **Two lists**: Shopping and Reminders, in one model (`kind` field).
- **Household + invite code**: you create it (admin), she joins with a 6-char
  code. Two members, roles gated in Firestore security rules, not in code.
- **Push notifications**: every action fans out to *both* phones, actor
  included — "notify both, in sync" was a deliberate decision, not a default.
- **Release signing** with a real keystore, release SHA-1 registered in
  Firebase. Not debug.
- **Warm Paper theme** — chosen from four mockups (*Aurora Glass, Warm Paper,
  Midnight Neon, Soft Pastel*), because the brief was literally "a little fancy,
  the app should be nice to open for the aesthetics alone". Cream #F7F2E9,
  amber #C9803A, serif headings, flat fills, no gradients.

### v1.1 — the fixes that came from real use
- **"Shipping List" → "Shopping List"** — a typo shipped in v1.0; found by
  looking at the real APK label.
- **Duplicate prevention.** v1.0 let you add "Milk" four times. Fix: case-
  insensitive, trimmed, pending-only name gate (`isNamePending`). Ordered items
  do NOT block re-adding.
- **The add sheet didn't close.** Root cause: it stayed up until three
  sequential Firestore round trips finished. Fix: close on the first tap, write
  in the background.
- **Partner can pin tag widgets** (was admin-only).
- **NFC**: NTAG213 tag write, scan-to-add, 1×1 home-screen widget. Verified
  with a physical tag on the desk.

### v1.2 — self-update (still no Play Store)
- GitHub Releases as the distribution channel. A Firestore doc `config/app`
  `{versionCode, versionName, apkUrl, notes}` read on launch.
- Newer versionCode → "Update available" dialog → opens
  `releases/latest/download/ShoppingList.apk` → Android's installer updates
  over the install (same signing key, no uninstall, data kept).
- **The stable URL trick**: the release asset is always named
  `ShoppingList.apk`, so `releases/latest/download/ShoppingList.apk` never
  changes between releases.

### v1.3 — instant add
- She tapped "Add" again and again because the sheet took a second to
  disappear. Fix: `dlg.dismiss()` on the first tap, duplicate check + write on
  a background thread, `ItemsStore.DUPLICATE` sentinel so the caller can tell
  "already on list" from "couldn't save". Audit event fire-and-forget.

### v1.4 — Gemini enters (the pivot of the story)
- **Recipe segment** — a third segment in the add sheet: Shopping | Reminder |
  Recipe. Explicit choice, no auto-detect (Gemini guessing "is this a recipe?"
  would be wrong on a one-line input).
- **Dish name → recipe.** Type "Chole Bhature" or paste recipe text → Gemini
  returns `{recipeName, ingredients[{name, qty}]}`. Indian cuisine assumed,
  household units. The same call handles both inputs.
- **Recipe section** between Pending and Ordered — one collapsible group per
  dish, each row tagged with the recipe name, so ingredients never mix into
  the plain list.
- **One-way cascade**: ordering a recipe ingredient also orders the matching
  standalone pending item; ordering the standalone one does not touch the recipe.
- **Quick-add pills** — last 10 names as chips, from a local prefs ring.
- **One notification per recipe, not N**: per-ingredient events write
  `silent: true`, one `recipe_added` event carries the push.
- **The update-check gap found**: she never got the v1.3 prompt because v1.0
  predates `UpdateChecker` (first shipped in v1.2 — verified with `git ls-tree`).
  Added an `onResume` check so a backgrounded app still prompts.
- **Gemini model gotcha**: `gemini-2.5-flash` 404s on this key; the working
  model is `gemini-3.5-flash`.

### v1.5 — the recipe card
- Gemini also returns **numbered cooking steps** + serves → stored in a new
  `recipes/{recipeId}` doc.
- **Progress indicator** on the header: `CHOLE · 13 · 1/14`.
- **Long-press the recipe header** → recipe view: ingredients with ✓/• bought
  state, the METHOD, serves, and **delete whole recipe**.
- **One notification per batch**: delete recipe → one `recipe_deleted` push
  (was 14); ordering a recipe ingredient → one push (the cascade twin is silent).

### v1.6 — search, and the icon (2026-12-20, released)
- **Search finally wired** — the field had been a dead `TextView` since v1.0.
  Now an `EditText` + `TextWatcher` filtering pending, ordered, and recipe
  groups; searching a recipe name auto-expands the group.
- **Header "Our List"**, bottom tab stays "Shop".
- **New storefront Shop tab icon** and a **purple kirana storefront app icon**
  (deep plum #60407F, light-plum awning stripes #C3A9DE) — designed as a set of
  candidates first, then corrected for centering inside the Androidadaptive
  icon's circular mask.
- **A bug found by testing**: switching to another tab left the search filter
  sticking; clearing on tab change.

---

## Things worth telling (the article's colour)

**Decisions that cut scope**
- Dropped Play Store + ads after evaluating them: a private two-person app
  doesn't need a store listing, and AdMob requires one. The manual APK on
  GitHub Releases is the whole distribution.
- "No laptop dependency" — killed the EC2 design mid-plan and made it Firebase
  only. One architecture decision removed an entire server.

**Bugs found by testing on a real phone** (good for the "why you test on device" beat)
- `setVerticalScrollBarEnabled(true)` on the recipe EditText → NPE in
  `View.onDrawScrollBars` because the theme has no scrollbar drawable. The fix
  was to delete both calls; a multi-line EditText scrolls on its own.
- Recipe rows blocked standalone adds: the duplicate gate scanned all pending
  items including recipe rows, so a recipe "Onion" refused a manual "Onion".
  Fix: both gates skip rows carrying a `recipeId`.
- The launcher caches app icons — a reinstall doesn't update the icon until
  the launcher is force-stopped.

**A process lesson** (maybe too candid? your call)
- A test run left the partner's FCM token unmuted, so 16 notifications reached
  her phone during testing. Fixed with a standing rule: mute the token, verify
  the log says `is muted — skipped`, unmute only when testing is done.

**The notifications idea that made it feel polished**
- Every action → both phones. A recipe add → one push ("added recipe Chole
  (18 ingredients)") not 18. Delete recipe → one push. Order an ingredient → one
  push. Silent per-ingredient events on the server side via a `silent: true`
  flag the Cloud Function respects.

---

## Numbers

| | |
|---|---|
| Versions built | 1.0 → 1.6 (7 builds: v1.0, v1.1, v1.2, v1.3, v1.4, v1.5, v1.6) |
| GitHub releases | **3**: v1.1, v1.3, v1.6 (v1.0/1.2/1.4/1.5 verdicts were untagged/local builds — the release process was automated down the line) |
| Time | 2026-12-17 (first mockup) → 2026-12-20 (v1.6) — ~4 days of sessions |
| Backend | Firebase only (Firestore, Auth, FCM, 2 Cloud Functions) |
| Server code | ~300 lines of Node (functions/index.js — 301) |
| App code | 20 Java files, plain Views, no Compose |
| Keystore | real release key, RSA 4096 |
| Distribution | GitHub Releases + in-app self-update from a Firestore doc |
| Git tags | v1.1, v1.2, v1.3, v1.6 (v1.0/1.4/1.5 shipped but never tagged separately) |

---

## The Gemini part (the article's hook)

Not "we called an LLM". The interesting bit:

1. **The LLM is a parser, not a chat box.** One prompt, one JSON shape. Dish
   name → ingredients + steps. Pasted text → extract. Same response contract.
2. **Everything degrades gracefully.** No key / no network → fall back to the
   exact-string duplicate gate; the app never breaks. A Gemini call that fails
   means an add is just slightly dumber, never lost.
3. **The AI has a hard boundary.** Recipe ingredients only enter the DB via the
   parse (no manual ingredient entry — a product decision). Normal adds only
   use the AI for name normalisation.
4. **Cost is ~₹0.** Free tier, two phones, one call per recipe add.
5. **The AI is also a plumbing decision.** The same call returns steps and
   ingredients, stored once per recipe — so both phones see the same method,
   and deleting the recipe deletes the method (a subcollection, not a field).

---

## Open threads (if asked)

- Recipe view is still an AlertDialog (plain text). A proper scrollable screen
  would come next.
- Play Store / ads — evaluated and dropped.
- Migration: this app is deliberately independent of the laptop (the laptop →
  AWS migration is a separate plan).
