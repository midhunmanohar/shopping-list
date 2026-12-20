# Shopping / Reminder List Android App — Plan

**Status:** **PHASES 0–5 COMPLETE + RELEASE-SIGNED 2026-12-18 13:55 IST — v1.0
(versionCode 2), signed with a real release key (not debug).** Rules + functions
live, push verified e2e on the phone, portrait locked, NFC (NTAG213) admin write
+ scan-to-add + 1×1 widget verified on the device, polish (invite share, members,
settings, collapsible history) built and verified on device. Release SHA-1
registered in Firebase. See `RESUME.md`.
**Owner:** Midhun. **Priority:** key priority BEFORE the laptop→AWS migration (replaces OpenWA memo bot).
**Backend host:** **Firebase only (no EC2, no server, no laptop).** Decided 2026-12-18 — replaces the EC2+SQLite design. See §13.

---

## 1. One-liner

A small native Android app (sideloaded, same toolchain as the commute app, plain Views,
no Compose) on **two phones**, backed by **Firebase** (Firestore + Auth + FCM).
One household (`HH1`), two members: **you = admin**, **wife = invited member**.
Two lists: **Shopping** and **Reminders**. NFC tags are written/set up **only by you (admin)**,
and **readable by both** once configured (tags sync to both phones).

## 2. What OpenWA did, and what this replaces

The existing `~/hermes/workspace/openwa/listener.py` is a **memo bot**: OpenWA
`message.received` → Gemini classify (regex fallback) → appends to `shopping-list.md`
(Pending / Ordered), plus `rules.json` aliases/prefs and `nudge_pending.json`.
The app must absorb **both halves** (shopping + reminders), or the "memo" half is lost.

| OpenWA memo bot | New app |
|---|---|
| `shopping-list.md` Pending / Ordered history | `items` table, same two-state split, `added_by`, `added_at`, `ordered_at` |
| Reminders (memo) | `kind=reminder` items, optional due date + notify time |
| Gemini free-text classification | **none** — typed input + NFC scan only |
| `rules.json` aliases/prefs | optional later: alias map (`"maggi" → "Maggie"`) on typed input |
| `nudge_pending.json` | list-level "ordered?" prompt: ≥3 items pending >3 days → one reminder push |
| WhatsApp in-thread reply | in-app + notification; list state is the source of truth |
| `classifications.jsonl` | `events` audit table |

## 3. Data model (Firestore — no server, no SQLite; decided 2026-12-18, §13)

One `households/{hid}` doc holds the two-member list; everything else is a
subcollection. Security rules do the role gating that a Python API used to do.

```
households/{hid}            { name, inviteCode, inviteExpiresAt, createdAt,
                              memberIds: [uid, uid] }
  members/{uid}             { email, displayName, role: admin|member, joinedAt }
  items/{itemId}            { kind: shopping|reminder, name, note,
                              status: pending|ordered|done,
                              addedBy, addedAt, orderedAt, orderedBy,
                              source: manual|nfc, nfcTagId, sortOrder,
                              dueAt, notifiedAt }
  tags/{tagId}              { uidHex, label, itemName, active,
                              createdBy, createdAt, lastUsedAt }
  events/{eventId}          { type, actorUid, payload, createdAt }
devices/{uid}/tokens/{id}   { fcmToken, platform, lastSeen }
```

**Why this is the same design, minus the server:** every §4 endpoint becomes a
direct Firestore read/write with security rules; "notify the other phone"
becomes a Firestore trigger (§6); "server-side scheduler" becomes a Cloud
Function cron (Blaze plan). Nothing is lost except the HTTP layer — which was
the part you'd have to keep alive.

**Role gating is in the rules, not in Python.** `role` lives on the member doc;
tag writes check `role == 'admin'`, item writes check membership. A non-admin
attempt is rejected by Firestore itself, not by a service that could be down.

**NFC tag design (key to sync):**
- **`uidHex`** = NFC tag hardware UID (read-only, cannot be cloned accidentally,
  independent of NDEF). Label→item-name mapping lives **in Firestore**, keyed by
  `(householdId, uidHex)`.
- So the "configuration synced between both apps" = you change the label in the
  admin screen; Firestore resolves the current name for both phones on scan. **The item
  name is never written onto the tag itself.**
- We write only a tiny NDEF marker: `mimeType=application/vnd.midhun.tagv1` +
  UID hex. Private MIME → Android hands it only to our app (no "open with browser"
  sheet, no collision with web links).
`items.nfcTagId` nullable → NFC-sourced items traceable + de-dupe: if that tag
already has a `pending` item, scan **ignores + shows "already on list"**
(decision #3 — closed).
- `events` replaces `classifications.jsonl` (audit log, feeds notification fan-out).

## 4. No API layer — Firestore + security rules (decided 2026-12-18, §13)

**There is no Python service and no `/api/*`.** The app talks to Firestore
directly through the Firebase SDK, with security rules enforcing the same
matrix the old endpoint list encoded. Mapping from the old design:

| old endpoint | now |
|---|---|
| `POST /api/auth/google` | Firebase Auth (Google provider) — SDK sign-in, no server |
| `POST /api/household/invite` | admin writes `inviteCode` + `inviteExpiresAt` on the household doc |
| `POST /api/household/join` | client queries `households where inviteCode == X and inviteExpiresAt > now` |
| `GET /api/items?kind=` | Firestore query `items where kind == … orderBy addedAt desc` |
| `POST /api/items` | `items.add(...)` (source=manual) |
| `POST /api/items/{id}/order|done` | `items/{id}.update(status)` |
| `DELETE /api/items/{id}` | soft-delete field on the item |
| `POST /api/nfc/resolve` | query `tags where uidHex == X` → read `itemName` |
| `POST/PATCH/GET /api/nfc/tags` | Firestore write/read; rules gate writes to `role==admin` |
| `POST /api/devices/register` | write `devices/{uid}/tokens/{id}` |
| `POST /api/notify/test` | a Firestore trigger on an `events` doc (see §6) |
| `GET /api/health` | **gone** — nothing to health-check; Firestore's own uptime is the uptime |

**Scan path is one query regardless of who scans** — role only gates tag
*setup*. That is how "wife can scan but not configure" falls out: the resolve
query checks membership, tag writes check `role==admin` in the rules.

### 4b. The rules file — `firestore.rules` (Phase 1, shipped 2026-12-18)

Full rules live at `~/hermes/workspace/shopping-list-app/firestore.rules`.
Design summary:

- **households/{hid}** — read: any signed-in user (needed to look up an invite);
  create: signed-in, `memberIds` must contain the creator; update: admin only;
  delete: never from the client.
- **households/{hid}/members/{uid}** — read: household members; create: self
  only, either the creator path (`memberIds` contains `uid`) **or** the join
  path (live invite **and** the typed code matches); update: admin only;
  delete: admin or self (leave).
- **items** — read/write: members; `addedBy` must be the caller on create and
  is immutable on update; hard delete admin only.
- **tags** — read: members; **write/update/delete: admin only** (`role ==
  'admin'`) — this is "wife can scan but not configure".
- **events** — read: members; create: members with `actorUid == uid()`;
  update/delete: never (append-only; Cloud Function triggers on create).
- **devices/{uid}/tokens/{tid}** — owner only (Cloud Function reads with
  Admin SDK).

### 4c. The invite-join contract (rules can't read query filters)

Firestore rules cannot see the `where("inviteCode","==",code)` filter, so the
join is enforced on the *write*, not the *read*:

1. Client queries `households where inviteCode == X` (read is open to signed-in
   users; the doc holds no item data).
2. Client writes `households/{hid}/members/{uid}` with `inviteCodeUsed = X`.
3. Rules check `inviteCodeUsed == household.inviteCode` **and** the invite is
   live (`inviteExpiresAt > request.time`).
4. `inviteCodeUsed` is a write-time assertion only — the app must **not** leave
   it on the member doc (strip before/after, or rules tolerate it).

Also set in `firebase.json` / `.firebaserc`: project `shopping-list-2dac9`,
`functions` source `functions/` (nodejs20), `firestore.indexes.json` with the
composite indexes for the planned queries (kind+addedAt, kind+status+addedAt,
kind+dueAt+notifiedAt, tags+uidHex).

## 5. Auth — Firebase Auth, Google provider (both members)

**Decision #1: BOTH members sign in with Google + invite.** No separate admin
login path, no session token issued by us — Firebase Auth issues and refreshes it.

### Setup (one-time, your Google account)
- Create the **fresh Firebase project** (decision #6). Add an **Android app**
  `com.midhun.shoppinglist` with the debug **SHA-1**; download `google-services.json`
  → `app/`.
- Enable **Google** as a sign-in provider in Firebase Auth.
- The Android OAuth client is auto-created by Firebase when the Android app is
  registered (no separate OAuth client to hand-make). Consent screen: add your
  email + wife's email as **test users** while the app is in "Testing" mode.

### Flow
- First run: **Google sign-in** → "Create household" (you become `admin`) or
  "Join with code" (wife types the invite code → `member`).
- Invite code: random 6–8 chars written to the household doc with a 24h
  `inviteExpiresAt`; join = `query(households, where("inviteCode","==",code))`
  + expiry check.
- **No session token code** — `FirebaseUser.getIdToken()` is the credential; the
  SDK attaches it to every Firestore call. Logout = `signOut()`.
- `role` lives on `households/{hid}/members/{uid}` and is read by the security
  rules for tag writes.

## 6. Notifications — FCM + Cloud Function (no EC2)

- Both phones' FCM tokens are written to `devices/{uid}/tokens/{id}` (client SDK).
- **Decision #5: notify BOTH, in sync.** Every item event (add / order / NFC
  scan / reminder due) notifies **every** household member's tokens, *including
  the actor*.
- **Delivery = a Firestore-triggered Cloud Function** (`onDocumentCreated` on
  `households/{hid}/events/{eventId}`) → FCM HTTP v1 `sendEachForMulticast` to
  all tokens in the household. Payload `{title, body, data:{itemId}}`.
  *This is the one thing that needs the Blaze plan* (Cloud Functions are not on
  Spark) — see §13.
- **Decision #4: reminders fire on both phones at the same time** → a
  **scheduled Cloud Function** (`onSchedule`, every minute) scans
  `items where kind=='reminder' and dueAt <= now and notifiedAt == null`, fans
  out FCM to all household tokens, sets `notifiedAt`. Same cron semantics as the
  old systemd timer, no box to keep alive.
- Android 13+: runtime `POST_NOTIFICATIONS` grant once per phone.
- Refresh on `onNewToken`; prune `UNREGISTERED`; 270-day FCM token expiry.
- No service-account JSON to place on a server — the Cloud Function runs inside
  the Firebase project and already has the FCM permission.

## 7. NFC — the honest flow

**Setup (admin / your phone):** Admin → Tags → "Scan new tag" → hold tag → app reads
UID + writes NDEF marker → type label → Save → Firestore stores `(uidHex, label,
itemName)`. Tags = **NTAG213/215 stickers** (144 bytes, plenty for 1 record).

**Scan-to-add (both phones):** hold phone to tag → *"Scan to add Pumpkin"* screen
appears (Android NFC dispatch, `ACTION_NDEF_DISCOVERED`) → tap button → query
`tags where uidHex == X` → item added → notification to both phones. Unknown tag
→ "Not configured", nothing added.

**"No opening app" — the real version:**
- Works out of the box: scan **opens app directly to a one-tap "Add Pumpkin" screen**
  via `ACTION_NDEF_DISCOVERED` filter. You don't hunt for/launch the app; hold tag,
  tap once. That is the practical reading of "no opening app".
- Does **not** work: silent zero-tap add **from the lock screen** — modern Android
  blocks an intent-filter app from acting on the lockscreen without auth (you get the
  lock-screen "tap to open" sheet). Zero-tap background NFC is a rooted-device thing.
- **Zero-tap unlock path to test (safe, known):** a **home-screen 1×1 widget** on both
  phones — tap → resolves that tag → item added, no app screen. 1 tap, no app launch,
  unlocked. Combined with intent-filter path it covers both habits.
- **Verify on the actual Nothing Phone** with a bought NTAG213 (~30-min test) before
  promising the exact combination. Widget path is the safe known one.

**NDEF record:** `application/vnd.midhun.tagv1` + payload = UID hex (private MIME).

## 8. Android app shape (plain Views, same as commute app)

- **Screens / tabs:** Shopping (Pending + collapsible Ordered history); Reminders
  (optional due, done); Add item (text box + kind toggle); Scan (big "hold tag to
  phone" prompt); **Admin (you only, `member.role==admin`)** — Tags list/add/edit
  label/deactivate, Invite (code + share), Members (remove); Settings (notifications
  on/off, self-notify toggle, logout). Sign in via Google button → Credential Manager.
  First run: "Create household" (you → HH1 + admin) or "Join with code" (wife).
- **Offline: FREE with Firestore.** The SDK ships a local cache; reads work
  offline and writes queue + sync on reconnect automatically. No code for this
  (the old EC2 design needed a hand-rolled queue).
- **Package:** `com.midhun.shoppinglist` (or similar). minSdk 26, targetSdk 35,
  AGP 8.7.3, no Compose.

## 9. Firebase project shape (no server, no EC2, no laptop — §13)

**There is nothing to deploy, host, tunnel, or keep alive.** The whole backend
is a Firebase project you own in the console:

| Piece | Where it lives | What it does |
|---|---|---|
| Firestore | Firebase project (`asia-south1`) | the DB — households / items / tags / events |
| Firebase Auth (Google) | Firebase project | sign-in for both members |
| Security rules | `firestore.rules` in the repo, deployed via console/CLI | role gating (admin vs member) |
| Cloud Function `notifyOnEvent` | Firebase project (Blaze) | on `events` create → FCM to all phones |
| Cloud Function `reminderTick` | Firebase project (Blaze) | every minute: due reminders → FCM |
| FCM | Firebase project | push delivery |

**Build-time assets in the repo (no secrets on any box):**
`app/google-services.json` (client config — public by design),
`firestore.rules`, `functions/` (the two Cloud Functions),
`.firebaserc` / `firebase.json`.

**Deploy is one command from the laptop (and it is not a long-lived dependency
— the laptop is only the dev machine that uploads; the app never touches it):**
`firebase deploy --only firestore:rules,functions`. Midhun can also paste the
rules + deploy the functions from the Firebase console if he prefers no CLI.

**No EC2 access was needed for this decision — the EC2 box was unreachable from
the laptop at decision time (port 22 timed out, 13.232.226.194).** That is a
side note, not a blocker: Firebase needs nothing from EC2.

## 10. Phases (Firebase-only, est. 3–4 working days + your console setup)

| Phase | Work | Est |
|---|---|---|
| 0 | **Your console (~20 min):** fresh Firebase project; add Android app `com.midhun.shoppinglist` + debug SHA-1; download `google-services.json`; enable Google sign-in; **upgrade to Blaze** (needed for Cloud Functions — decision #4/#5) | your console |
| 1 | **Security rules + Firestore model:** write `firestore.rules` (members, roles, tags admin-only, items), deploy; verify with the rules simulator / test queries | ½ day |
| 1b | **Phase 1 SHIPPED + DEPLOYED 2026-12-18:** `firestore.rules` + `firestore.indexes.json` + `rules.test.mjs`; **20/20 rules tests pass** locally; deployed via `firebase deploy` — live ruleset verified byte-identical to local, 3 composite indexes READY. | done |
| 2 | **Android skeleton:** Google sign-in (Firebase Auth), create/join household via invite code, Shopping + Reminders manual add/order/done, device token write | 2–3 days |
| 2b | **Phase 2 SHIPPED 2026-12-18:** `GateActivity` (Google sign-in → create/join household), `MainActivity` rebuilt on live Firestore snapshot listeners (Shopping + Reminders, add via sheet, tap-to-complete, long-press delete), `Repo`/`HouseholdStore`/`ItemsStore`/`GoogleAuth`/`PushRegistrar`/`PushService`. `assembleDebug` + `assembleRelease` green; release APK 8.8 MB. Rules tests extended to 24/24 (added the real create-household path + hostile-memberIds test). | done |
| 2c | **Ordered-list next-day clear (Midhun tweak, 2026-12-18 02:22):** ordered shopping items + done reminders are **hard-deleted** from Firestore when their `orderedAt` falls on a calendar day before today (device-local timezone). Runs in `MainActivity.onResume`, guarded once-per-day per process; also callable via `ItemsStore.cleanupPreviousDay`. **Rules changed:** item delete is now `isMember(hid)` (was admin-only) so both phones can clean up. **Every delete logs an `item_deleted` event** (long-press delete + cleanup) so the Phase 3 Cloud Function notifies all household members. Rules tests 27/27 (3 new delete tests); rules redeployed; verified on device — a seeded yesterday-ordered item was deleted on resume, today's ordered item stayed, `item_deleted` event present. | done |
| 3 | **Cloud Functions + notifications e2e:** `notifyOnEvent` (on events create → FCM to all tokens) + `reminderTick` (onSchedule, dueAt <= now → FCM, set notifiedAt); deploy; verify push on both phones | ½–1 day |
| 4 | **NFC:** Admin tags CRUD (rules-gated), scan→resolve query→add, `ACTION_NDEF_DISCOVERED` intent filter, home-screen widget; test with your blank NTAG213 | 1–2 days + 30-min device test |
| 5 | **Polish:** wife invite flow, settings, history/nudge | 1 day |

**Note on the model change:** there is no "backend first" phase anymore — the
"backend" is provisioned in Phase 0 as a Firebase project + rules. Phase 1
(rules) is the new gate; everything else is client + two small functions.

## 10b. Visual design — "open it just for the aesthetics" (added 2026-12-17)

**Requirement from Midhun:** the app should look good enough that opening it is
pleasant in itself, not merely functional.

> **✅ THEME CHOSEN 2026-12-17: Warm Paper (#2).** Midhun picked it after seeing
> the 4-theme sheet. This is now the app's only skin in v1 — the other three
> are dropped, not carried as alternates. Consequences: light-only (no
> `values-night/`), no blur, no gradients, no glow — the whole skin is
> flat-cream + amber + shadows, so it is the cheapest of the four to build.
> **Token set is fixed below (§10c) and should be treated as the spec.**

Mockups: `~/hermes/workspace/shopping-list-app/mockups/themes.html`
(render: `themes.png`, 4 phones in a 2×2 sheet). Each mockup is the real
Shopping screen — same lists, same copy — so only the *skin* differs.
Warm Paper screens (all tabs): `mockups/warm-paper.html` → `warm-paper.png`.

### The four candidates

| # | Name | Look | Fits |
|---|---|---|---|
| 1 | **Aurora Glass** | near-black navy, blue→violet→cyan radial glows, frosted translucent cards, violet FAB | the "wow" pick; gradient + blur is the most expensive to fake on plain Views (needs `RenderEffect`/blur layer, or pre-baked gradient drawable) |
| 2 | **Warm Paper** | cream `#F7F2E9`, serif heading, amber `#C9803A` accent, soft-shadow cards | calm, readable in sunlight, cheapest to build (no blur, no gradients) |
| 3 | **Midnight Neon** | pure black `#06070A`, cyan `#00E5CC` accent + glow, hairline borders | best battery on OLED, most "instrument panel"; dimmest micro-text |
| 4 | **Soft Pastel** | lilac→rose gradient, white cards, lavender `#B79AD6` accent | friendliest for a two-person household; lowest contrast of the light pair |

### Implementation note (plain Views, no Compose)

All four are a **theme token set**, not four layouts — one screen layout, one
`colors.xml` + `themes.xml` per skin, values swapped by a `theme` pref:

```
res/values/colors.xml            <- default tokens
res/values/themes.xml            <- Theme.ShippingList (parent Material3)
res/drawable/bg_card.xml         <- shape + stroke, tinted per theme
res/drawable/bg_fab.xml          <- shape + gradient (or flat)
```

- **Shapes are shared**: 15dp cards, 17dp FAB, 24dp checkbox, 999dp pills. Only
  colour, elevation and the FAB fill differ. One layout file, four palettes.
- **Gradients** = `res/drawable/*.xml` `<gradient>` (Aurora / Pastel). A radial
  multi-glow like Aurora's is 2–3 layered `layer-list` shapes, not a bitmap.
- **Blur** (Aurora's frosted cards) is the only genuinely costly bit: real
  backdrop blur needs API 31 `RenderEffect` or a blur library. Cheaper honest
  version: a flat translucent fill `#14FFFFFF` + 1dp `#1FFFFFFF` stroke, which
  reads as "glass" on a dark gradient without the blur. Decide at build time.
- **Fonts**: Warm Paper's serif heading is a single `fontFamily="serif"` (system
  serif) — no bundled font file needed. Others use default sans.
- **Dark/light**: Aurora + Midnight are dark; Paper + Pastel are light. A
  `values-night/` variant is *not* in scope — the chosen theme is the app's only
  skin in v1.
- **Status bar / nav bar** colour must be set per theme in the Activity
  (`WindowCompat` / `window.setStatusBarColor`) — on targetSdk 35 the system
  draws them, so each theme ships its own scrim colour.

### What "fancy" must NOT cost (lessons from the commute app)

## 10c. Warm Paper — the fixed token set (spec, build straight off this)

Sampled straight out of mockup #2. Light-only, flat fills, one accent, shadows
only on cards.

| Token | Hex | Used for |
|---|---|---|
| `bg_window` | `#F7F2E9` | screen background (cream) |
| `bg_card` | `#FFFDF8` | item cards, search field, tab bar, sheets |
| `stroke_card` | `#EAE0CF` | card hairline (1dp) |
| `stroke_field` | `#E8DDCB` | search field hairline |
| `text_primary` | `#332C22` | item names |
| `text_title` | `#2F2A22` | **serif** screen heading |
| `text_meta` | `#97886F` | "added by …" secondary line |
| `text_section` | `#A3917A` | `PENDING · 4` section labels (letter-spacing 1.1, 11sp, 700) |
| `accent` | `#C9803A` | FAB fill, active tab, checked checkbox, amber sparkle |
| `accent_soft` | `#F2E6CF` | pill backgrounds |
| `accent_text` | `#A56F2D` | pill text |
| `checkbox_fill` | `#F0E7D7` | unchecked box fill |
| `checkbox_stroke` | `#C9A86A` | unchecked box stroke (1.6dp) |
| `shadow` | `rgba(80,60,30,.06)` | card elevation only (2dp rise, 6dp blur) |

**Type scale (fixed):** screen heading 22sp serif bold · item name 15sp 600 ·
meta 11sp 500 · section label 11sp 700 caps · tab label 10sp 600 · FAB glyph
26sp.

**Shape scale (fixed):** card 15dp · search field 14dp · FAB 17dp · checkbox
8dp · pill 999dp · phone frame radius 38dp (frame is mockup-only, not in app).

**Elevation:** cards only — 2dp / 6dp shadow. Nothing else is elevated; the
FAB gets `rgba(180,110,40,.35)` shadow to sit above the cream.

**Contrast check (done):** `#332C22` on `#FFFDF8` ≈ 12.6:1 ✓ · `#97886F` on
`#FFFDF8` ≈ 3.3:1 ✗ for body text but OK for 11sp *non-essential* metadata
(passes AA large-text & is decorative); if it reads too faint on the phone,
bump meta to `#8A7C6A` (≈4.6:1) — that is the one pre-approved tweak.
`#A3917A` section labels are decorative-uppercase and only need to be legible
as a divider, not read as prose.

### What "fancy" must NOT cost (lessons from the commute app)
1. **Don't animate on the hot path.** A list refresh that re-lays-out cards
   with an enter animation will stutter on a kitchen-tap. Animate only on
   add/remove, never on poll.
2. **Contrast is a feature, not a taste.** Midnight Neon's `#4F6A75` meta text on
   `#0B0F14` is ~4.4:1 — near the 4.5:1 floor. If Midnight is chosen, raise meta
   text to `#6E8794` (~6:1) before shipping. Same check for Soft Pastel's
   section headers.
3. **Don't let the skin break the glance test.** The whole point of the app is
   "did I already add it" in 2 seconds. Item *name* stays 15sp/600 in every
   theme; only decoration changes.
4. **No blur/gradient on the item rows.** Aurora's glass look belongs on the
   header and FAB; per-row blur is a scroll-performance trap.

## 10d. Two polish changes (Midhun, 2026-12-17, after first on-device look)

1. **Tab-bar icons enlarged, and switched from text glyphs to vector drawables.**
   - The original tab icons were unicode marks (`◫ ◷ ⌁ ◈`) set as `TextView`
     text. **Finding: glyph ink is much smaller than the sp box** — measured on
     the 1080px screen, 28sp produced only ~10dp of visible ink. Bumping `sp`
     made them look *slightly* bigger but still like specks, and the crop
     confirmed they read as smaller than the 11sp labels at every size.
   - **Fix (shipped):** four real vector drawables —
     `ic_tab_shop` (two panels), `ic_tab_remind` (clock), `ic_tab_scan`
     (contactless waves), `ic_tab_admin` (gear) — rendered as `ImageView`
     26dp, tinted with `setColorFilter(accent | text_section)`.
   - Tab bar height `56dp → 70dp`; label `10sp → 11sp`; slot padding `7 → 8dp`.
   - **Rule:** never use Unicode text as an icon on Android. It cannot be
     sized predictably (`setTextSize` = em box, not ink) and it has no weight
     control. Use a `<vector>` + `ImageView` + `colorFilter`.
2. **NFC attribution shows the member name plus `(NFC)`.**
   - Format: `"added by " + addedByLabel(name, fromNfc)` where
     `addedByLabel(d, true) = d + " (NFC)"`. So a tag-scanned row reads
     `added by Midhun (NFC) · 2d ago`; a manual add stays `added by Midhun`.
   - Both members follow it: `Midhun (NFC)`, `Malavika (NFC)`.
   - Mirrors the server contract already in §3: `items.source = manual|nfc` and
     `added_by_member_id` → display name. The `(NFC)` suffix is a **client-side
     render rule**, not a stored string — keep the DB value as the plain name.
   - Sample row updated: "Dish soap · added by Midhun (NFC) · 2d ago".

**Pitfall hit while making change 1** (worth remembering for this codebase):
`setTextSize()` defaults to **sp**, and a `View`'s measured `bounds` in a
`uiautomator dump` is the **view box**, not the glyph ink. To judge icon size
you must measure the ink in the screenshot (scan for non-background pixels per
row band) — a dump reports the `TextView` at 73px tall while the glyph inside
is only ~20px. I sized icons off dump bounds twice and both times vision
correctly said "still looks small."

## 11. Decisions — ALL 8 CLOSED (answered by Midhun, 2026-12-18 00:36)

| # | Decision | Answer |
|---|---|---|
| 1 | **Login (both members)** | **Google + invite for BOTH.** Admin (Midhun) signs in with Google too — same flow, no separate admin login path. First run: "Create household" → admin; wife: Google sign-in → type invite code. |
| 2 | **App name / package** | `Shopping List` / `com.midhun.shoppinglist` (already the build's appId) |
| 3 | **Scan duplicate** | **Ignore** — if the tag's item is already `pending`, add nothing and show "already on list". No timestamp bump, no second row. |
| 4 | **Reminders** | **Due dates + scheduled notification.** Fires on **both phones at the same time** (server-side scheduler job → FCM fan-out to every household member's tokens, not a device-local alarm). |
| 5 | **Notifications** | **Notify both, in sync** — every event fans out to ALL household members' devices, including the actor. No self-notify toggle in v1 (drop the §6 "other member only" default). |
| 6 | **Firebase / GCP** | **FRESH Firebase project** for this app (not societytrack). Console work still on Midhun: create project, add Android app `com.midhun.shoppinglist` with debug SHA-1, download `google-services.json`, create Android OAuth client. |
| 7 | **NTAG213 tags** | **Has blanks already** — no purchase needed. Safe to build the tag-CRUD + resolve flow. |
| 8 | ~~**Theme**~~ | **Warm Paper** (decided 2026-12-17, §10c). |

### Consequences of #4 and #5 on the design (Firebase-ified)
- `events` fan-out is *all-members* — the Cloud Function reads every token in
  `devices/*/tokens/*` for the household, no actor filter.
- Reminder scheduling is a **scheduled Cloud Function** (`onSchedule` every
  minute) that scans `items where kind=='reminder' and dueAt<=now and
  notifiedAt==null`, fans out FCM, then sets `notifiedAt`. A device-local alarm
  would drift and could not fire "at the same time on both phones".
- Keep FCM token pruning (`UNREGISTERED`) and the 270-day expiry as written.
- **Cloud Functions require the Blaze plan** (they are not available on Spark).
  This is the one cost of Firebase — pay-as-you-go with a free tier; at this
  usage the bill should be ₹0–10/month.

## 12. Related context (migration note)

This app is the **key priority BEFORE the laptop→AWS migration**. It replaces the
OpenWA memo bot (`~/hermes/workspace/openwa/listener.py` — Gemini classify →
shopping-list.md). OpenWA is **not** being migrated. Wife's Telegram/phone access and
the two-phone fan-out are the crux: the app must work off Wi-Fi via Firebase
(no LAN, no EC2, no laptop needed).

## 13. Architecture decision — Firebase, not EC2 (2026-12-18)

**Asked:** "If we are using SQLite on EC2, why is Firebase required? Also note no
part of the project should be dependent on the laptop, all backend should be on EC2."
Then: "if Firebase is a better option for database instead of relying on EC2, then
can we think that way and come out of EC2 for this app?" → **"let's go with Firebase."**

### Why Firebase was in the plan at all
SQLite and Firebase are not competing for the same job. SQLite was the **database**;
Firebase was only the **push-delivery pipe** (FCM) — Android has no self-hosted way
to wake a phone, so Google's FCM is the only channel. So the original design was
never "SQLite vs Firebase", it was "SQLite + FCM".

### The comparison that led to the switch

| | EC2 + SQLite | Firebase (Firestore + Auth + Functions) |
|---|---|---|
| Data | one SQLite file on the box | Firestore (managed) |
| Auth | I write Google ID-token verification (~80 lines) | Firebase Auth SDK |
| Push | I call FCM HTTP v1 with a service-account JSON | Cloud Function trigger |
| Scheduled reminders | my scheduler (systemd timer / service loop) | `onSchedule` Cloud Function |
| Realtime sync to both phones | I write polling | Firestore listeners — free |
| Offline cache/queue | I write it | SDK — free |
| Tunnel / subdomain | needs cloudflared route | none |
| Server to keep alive | systemd unit + Python process | **none** |
| Free tier fits? | yes | yes (Spark), but Cloud Functions need Blaze |
| Cost | ₹0 (box already exists) | Blaze pay-as-you-go; ~₹0 at this volume, card required |
| Lock-in | none | Google ecosystem |

### Decision
**Firebase only.** No EC2, no server process, no tunnel, no laptop dependency
anywhere in the runtime path. The laptop is only the dev machine that builds the
APK and runs `firebase deploy` for rules/functions — the app never talks to it.

### What this deletes from the build
- §4's entire Python API (all `/api/*` endpoints)
- the §9 EC2 systemd unit + cloudflared route
- the session-token code (Firebase Auth replaces it)

### What this adds
- `firestore.rules` (and the rules deploy step)
- two Cloud Functions: `notifyOnEvent` + `reminderTick`
- a **Blaze plan upgrade** on the Firebase project (needed for Functions)

### Note on EC2 access at decision time
The EC2 box `13.232.226.194` was **unreachable from the laptop** (port 22 timed out)
when this decision was made — which independently supports removing it from the
runtime path. Not a blocker: Firebase needs nothing from EC2.

---

## 14. v1.4 — AI recipes, quick-add pills, quiet testing (planned 2026-12-20)

**Status: SPEC — not built.** Owner's decisions closed 2026-12-20 (see §14.8).
Everything below is what gets built for the next release.

### 14.1 The seven items

1. **Quick-add pills** in the add sheet — last ~10 distinct item names as
   tappable chips; one tap prefills the field. Source of truth = a local
   `SharedPreferences` ring (`recent_names`), appended on every successful add.
   No schema change, no Firestore read.
2. **Recipe segment** — a third segment in the existing `segment` control:
   `Shopping | Reminder | Recipe`. Recipe is **only available on the Shopping
   tab** (reminders have no recipe form).
3. **Large scrollable recipe input** — in Recipe mode the input becomes a
   ~180 dp multi-line editor (`minLines=6`, `maxLines=6`, internal vertical
   scroll, `gravity=top|start`, Enter = newline, no `actionDone`). Large enough
   for a pasted recipe, scrolls inside the box so the Add button stays reachable.
4. **Gemini parse — dish name OR pasted recipe** → `{recipeName, ingredients[]}`.
   Indian-cuisine assumption in the system prompt. This is the ONLY way recipe
   ingredients enter the DB (no manual ingredient entry).
5. **Recipe section** — a new headline between `PENDING` and `ORDERED`, one
   collapsible group per recipe (`recipeName`).
6. **Recipe-name pill** on every ingredient row (reuses `item_pill`, same as
   `DUE`); survives into ORDERED. `source="recipe"`, `recipeId`, `recipeName`.
   **One-way cascade**: ordering a recipe ingredient also orders the pending
   twin by normalised name; ordering the pending twin does NOT touch the recipe.
7. **`onResume` update check** (guarded once/day) — the launch-only check missed
   releases when the app sat in the background for days.

### 14.2 Data model additions (items)

```
items/{id}
  recipeId    "2026-12-20-chole-bhature"   // grouping key; null for normal items
  recipeName  "Chole Bhature"              // the visible pill / section header
  source      "manual" | "nfc" | "recipe"
```

Recipe rows **bypass the pending-name duplicate gate** — a recipe ingredient may
duplicate a standalone pending item (they are different lists, Midhun 2026-12-20).
They still go through the tag-id gate where relevant.

### 14.3 Recipe section rendering

`renderList()` gains a third bucket. Order on the Shopping tab:

```
Pending · N
Ordered · M   (collapsible, as today)
Chole Bhature · 8   (collapsible per recipeId, between Pending and Ordered)
```

Collapse state per recipe in prefs `recipe_open_<recipeId>` (default collapsed,
mirrors `history_open_<kind>`). An empty group (all ingredients ordered) is
hidden. Next-day cleanup already deletes `ordered` rows — recipe rows ride along.

### 14.4 The Gemini contract

One call, one response shape, for both inputs:

- *system*: "Assume Indian home cooking. Use Indian ingredient names and
  household units (g, kg, tbsp, tsp, cups, pieces). If the input is a dish name,
  produce the standard Indian recipe's ingredients. If it is recipe text,
  extract its ingredients as-is."
- *input*: the single text field contents (dish name, or pasted recipe text)
- *output*: `{ recipeName: string, ingredients: [{ name: string, qty?: string }] }`

Normal adds also use Gemini for **normalisation/dedupe** ("maggi"→"Maggie",
"curd"/"yogurt") so `isNamePending` catches variants; **fallback to the current
exact-string gate if the call fails** — adding must never break on a network error.

### 14.5 Notifications — one push per recipe (ALREADY LIVE, 2026-12-20)

Deployed to `functions/index.js` today and verified in logs:

- `recipe_added` event → **one** FCM: `"<Actor> added recipe <Name> (N ingredients)"`
- each ingredient's `item_added` event is written with **`silent: true`** →
  the audit row lands but `notifyOnEvent` skips the fan-out.

**App-side contract for the recipe write path (to implement):**
1. write N items (`recipeId`, `recipeName`, `source="recipe"`, `status=pending`)
2. for each, `logEventAsync(..., "item_added", id, name, silent=true)` ← **silent flag**
3. write ONE `recipe_added` event with `name=recipeName`, `count=N`
4. one lettered push reaches both phones.

### 14.6 Quiet testing (ALREADY LIVE, 2026-12-20)

Mechanism: `muted: true` on a `devices/{uid}/tokens/{id}` doc → the Cloud
Function's `allTokensForHousehold()` skips that token. **No app change needed.**

- Malavika's single token is **muted right now** (`ca2raA4s…`, verified:
  log shows `token … is muted — skipped`, delivery `1/3`).
- Backup of the token doc: `/tmp/malavika_token_backup.json`
  (source of truth also in the Firestore backup below).
- **UN-MUTE when testing ends**: PATCH `muted: false` (or delete the field) on
  `devices/Pgq5fqUOhLgLyEAADzN1xv7QIO13/tokens/ca2raA4sRJmrV-ahiPo6I_:APA91b…`
  — the token string is in `/tmp/malavika_token_backup.json`.

### 14.7 Firestore backup taken 2026-12-20 21:00 IST

`/home/midhun/backups/shopping-list-backup-2026-12-20.json` — items (6), members (2),
tags (1), events (42), device tokens (3+1). Midhun: do not remove existing items.

### 14.8 Decisions closed 2026-12-20

| # | Decision | Answer |
|---|---|---|
| 1 | Quick-add pills | **in this release** (was parked) |
| 2 | Recipe vs item input | **explicit 3rd segment**, no auto-detect by Gemini |
| 3 | Recipe input modes | **both** — dish name → generate, or paste text → extract |
| 4 | Cuisine | **Indian only** |
| 5 | Recipe ingredient entry | **Gemini-parsed only**, no manual ingredient add |
| 6 | Recipe dedupe vs pending | **allowed** (different list) — bypass the name gate |
| 7 | Cascade | **one-way**: recipe → pending twin; never pending → recipe |
| 8 | Recipe notification | **one push per recipe**, ingredients silent |
| 9 | Recipe input box | **large, scrollable multi-line** (~180dp, 6 lines) |
| 10 | Play Store / ads | **dropped** (out of scope) |
| 11 | Recipe tag on rows | **`<Recipe Name>` pill**, kept when ordered |

### 14.9 Update-check finding (2026-12-20)

"Wife's phone didn't get the v1.3 update prompt" — **not a bug**.
`UpdateChecker` first exists in **v1.2** (`git ls-tree v1.1` → 0 matches; the class
was added in commit `9f02ca8`). Her install was v1.0 (versionCode 2, from the
12-19 signing session, no v1.0 tag/release), which has no update code at all —
manual download was the only path. Chain is intact from v1.2 onward.

Separate real gap fixed in this release: `maybeOfferUpdate()` only runs in
`onCreate()`; add the same check to `onResume()` (once per day) so a release
published while the app sits backgrounded still prompts.

### 14.10 Build order

1. `onResume` update check (self-contained, 10 min)
2. Quick-add pills (prefs ring + chips under the input)
3. Gemini layer — `firebase-ai` dep + AI Logic enabled in console + one prompt
   helper (normalise; dish/recipe → ingredients; fallback on failure)
4. Recipe model + 3rd segment + large input + write path (silent events + one
   `recipe_added`)
5. Recipe section + pill + one-way cascade + both-direction tests
6. Bump to 1.4 / versionCode 6, release via `./release.sh`
7. **Un-mute Malavika's token after verification.**
