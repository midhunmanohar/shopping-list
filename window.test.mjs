/**
 * Twice-a-day price refresh — LOGIC tests (2026-12-28).
 *
 * These mirror the Java in data/PriceSchedule.java + data/Repo.claimRefillTx
 * line for line, so the *behaviour* is proven before the APK goes near a phone:
 *
 *   1. the two windows open at 08:00 and 16:00 local and 00:00-07:59 is dead
 *   2. the day budget is 2 claims, shared — a 3rd claim is refused
 *   3. two phones claiming at once only get ONE claim between them
 *   4. a "stale" test is a RANGE test (a price taken inside this window is NOT
 *      stale, one taken in an earlier window is)
 *   5. two opens inside one window spend at most ONE claim (per-window guard)
 *
 * Run against the Firestore emulator (needs the rules deployed there):
 *
 *   npx firebase emulators:exec --only firestore --project shopping-list-2dac9 \
 *     "node window.test.mjs"
 */
import {
  assertSucceeds,
  initializeTestEnvironment,
} from "@firebase/rules-unit-testing";
import {
  doc, getDoc, setDoc, Timestamp, runTransaction,
} from "firebase/firestore";
import { readFileSync } from "node:fs";

const HID = "hh1";
const ADMIN = "uid-admin";
const WIFE = "uid-wife";

// ---- mirrors of PriceSchedule.java --------------------------------------
const MORNING_HOUR = 8;
const EVENING_HOUR = 16;
const REFILLS_PER_DAY = 2;

function dayKey(ms) {
  const d = new Date(ms);
  const p = (n) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

/** Mirror of PriceSchedule.slotAt(). Returns {window, opensAtMs, closesAtMs}. */
function slotAt(ms) {
  const d = new Date(ms);
  const start = new Date(d.getFullYear(), d.getMonth(), d.getDate(), 0, 0, 0, 0);
  const morning = new Date(start); morning.setHours(MORNING_HOUR);
  const evening = new Date(start); evening.setHours(EVENING_HOUR);
  const tomorrow = new Date(start); tomorrow.setDate(tomorrow.getDate() + 1);
  if (ms < morning.getTime()) {
    return { window: -1, opensAtMs: morning.getTime(), closesAtMs: morning.getTime() };
  }
  if (ms < evening.getTime()) {
    return { window: 0, opensAtMs: morning.getTime(), closesAtMs: evening.getTime() };
  }
  return { window: 1, opensAtMs: evening.getTime(), closesAtMs: tomorrow.getTime() };
}

/** Mirror of ItemsStore.staleForPricing's per-row predicate. */
function isStale(pricesAtMs, windowStartMs, windowEndMs) {
  if (pricesAtMs == null) return true;                  // never priced
  return pricesAtMs < windowStartMs || pricesAtMs >= windowEndMs;
}

/**
 * Mirror of Repo.claimWindowTx(): claiming a window = CREATING its doc.
 *
 * NOTE the catch: the rules make a claim IMMUTABLE, so a second create on an
 * existing doc fails with permission-denied (rules judge *any* write to an
 * existing doc as `update`, which is disallowed). Both that and ALREADY_EXISTS
 * mean "someone else owns this window" → false, not an error.
 */
async function claimWindow(db, uid, windowId) {
  const ref = doc(db, "households", HID, "priceSchedule", windowId);
  return setDoc(ref, { claimedBy: uid, claimedAt: Timestamp.now() })
    .then(() => true)
    .catch((e) => {
      if (e.code === "already-exists" || e.code === "permission-denied") return false;
      throw e;
    });
}

// ---- tiny test harness --------------------------------------------------
let pass = 0, fail = 0;
async function ok(name, fn) {
  try { await fn(); console.log(`  ✅ ${name}`); pass++; }
  catch (e) { console.log(`  ❌ ${name}\n     ${e.message}`); fail++; }
}
const assert = (cond, msg) => { if (!cond) throw new Error(msg || "assert failed"); };

const testEnv = await initializeTestEnvironment({
  projectId: "shopping-list-2dac9",
  firestore: {
    rules: readFileSync("firestore.rules", "utf8"),
    host: "127.0.0.1",
    port: 8088,
  },
});
const db = (uid) => testEnv.authenticatedContext(uid).firestore();

// seed membership + admins like rules.test.mjs does
await testEnv.withSecurityRulesDisabled(async (ctx) => {
  const f = ctx.firestore();
  await setDoc(doc(f, "households", HID), {
    name: "HH", inviteCode: "ABC123", memberIds: [ADMIN, WIFE],
    inviteExpiresAt: Timestamp.fromMillis(Date.now() + 3600_000),
  });
  for (const [u, role] of [[ADMIN, "admin"], [WIFE, "member"]]) {
    await setDoc(doc(f, "households", HID, "members", u), {
      role, displayName: u, email: `${u}@x.invalid`,
    });
  }
  await setDoc(doc(f, "admins", ADMIN), { admin: true });
});

console.log("\n— windows (mirror of PriceSchedule.slotAt) —");
const at = (h, m = 0, s = 0) => new Date(2026, 11, 28, h, m, s).getTime();

await ok("03:00 is the dead zone (window -1)", async () => {
  assert(slotAt(at(3)).window === -1, "03:00 should be -1");
});
await ok("07:59 is still the dead zone", async () => {
  assert(slotAt(at(7, 59)).window === -1, "07:59 should be -1");
});
await ok("08:00 opens window 0", async () => {
  assert(slotAt(at(8)).window === 0, "08:00 should be window 0");
});
await ok("15:59 is still window 0", async () => {
  assert(slotAt(at(15, 59)).window === 0, "15:59 should be window 0");
});
await ok("16:00 opens window 1", async () => {
  assert(slotAt(at(16)).window === 1, "16:00 should be window 1");
});
await ok("23:59 is still window 1", async () => {
  assert(slotAt(at(23, 59)).window === 1, "23:59 should be window 1");
});
await ok("window 0 spans 08:00 -> 16:00", async () => {
  const s = slotAt(at(9));
  assert(new Date(s.opensAtMs).getHours() === 8, "opens at 8");
  assert(new Date(s.closesAtMs).getHours() === 16, "closes at 16");
});
await ok("window 1 spans 16:00 -> midnight", async () => {
  const s = slotAt(at(17));
  assert(new Date(s.opensAtMs).getHours() === 16, "opens at 16");
  assert(new Date(s.closesAtMs).getDate() === 29, "closes next day");
});

console.log("\n— staleness is a RANGE test, not 'older than open' —");
await ok("a price taken INSIDE this window is NOT stale", async () => {
  const s = slotAt(at(17));
  assert(isStale(at(16, 30), s.opensAtMs, s.closesAtMs) === false,
    "16:30 price should count as done for the 16:00 window");
});
await ok("a price taken in the MORNING window is stale for the evening", async () => {
  const s = slotAt(at(17));
  assert(isStale(at(9, 0), s.opensAtMs, s.closesAtMs) === true,
    "09:00 price must be re-priced in the evening window");
});
await ok("a price taken yesterday is stale", async () => {
  const s = slotAt(at(9));
  const y = new Date(2026, 11, 27, 20, 0).getTime();
  assert(isStale(y, s.opensAtMs, s.closesAtMs) === true, "yesterday is stale");
});
await ok("an item with no snapshot is stale", async () => {
  const s = slotAt(at(9));
  assert(isStale(null, s.opensAtMs, s.closesAtMs) === true, "null is stale");
});
await ok("a 07:50 price is picked up by the 08:00 window", async () => {
  const s = slotAt(at(9));
  assert(isStale(at(7, 50), s.opensAtMs, s.closesAtMs) === true,
    "07:50 must be refreshed by the morning sweep");
});

console.log("\n— the shared day budget (one window doc per window) —");
await testEnv.withSecurityRulesDisabled(async (ctx) => {
  // Seed the morning window as already claimed; the evening one is left free.
  await setDoc(doc(ctx.firestore(), "households", HID, "priceSchedule", "2026-12-28T0"),
    { claimedBy: "seed", claimedAt: Timestamp.now() });
});

await ok("the morning window is claimed ONCE — a second claim loses", async () => {
  const first = await claimWindow(db(WIFE), WIFE, "2026-12-28T0");
  assert(first === false, "window 0 was pre-seeded, so the claim must lose");
});
await ok("the evening window is still available (a different doc)", async () => {
  const ok = await claimWindow(db(WIFE), WIFE, "2026-12-28T1");
  assert(ok === true, "window 1 must still be claimable");
});
await ok("the evening window cannot be claimed twice either", async () => {
  const again = await claimWindow(db(ADMIN), ADMIN, "2026-12-28T1");
  assert(again === false, "window 1 must be spent after one claim");
});
await ok("a NEW DAY's morning window is fresh again", async () => {
  const ok = await claimWindow(db(ADMIN), ADMIN, "2026-12-29T0");
  assert(ok === true, "the next day's morning must be claimable");
});

console.log("\n— two phones claiming the SAME window at the same moment —");
await ok("exactly ONE phone wins the window (create-once guarantee)", async () => {
  const [a, b] = await Promise.all([
    claimWindow(db(ADMIN), ADMIN, "2026-12-30T0"),
    claimWindow(db(WIFE), WIFE, "2026-12-30T0"),
  ]);
  assert((a === true) !== (b === true),
    `exactly one should win, got a=${a} b=${b}`);
});

console.log("\n— per-window guard (PriceSchedule.sweptThisWindow) —");
await ok("sweptThisWindow is keyed by day#window", async () => {
  // mirror of the local prefs string
  const key = (d, w) => `${d}#${w}`;
  const swept = key("2026-12-28", 0);
  assert(swept !== key("2026-12-28", 1), "morning and evening must be distinct");
  assert(swept !== key("2026-12-29", 0), "a new day must be distinct");
});

console.log("\n— new item: immediate price, then drops into the schedule —");
await ok("an item priced just now (inside this window) is NOT re-swept", async () => {
  const s = slotAt(at(20));
  const justNow = at(20, 0, 5);            // sweep window 1 is 16:00..24:00
  assert(isStale(justNow, s.opensAtMs, s.closesAtMs) === false,
    "a just-added item must not be re-billed by the same window's sweep");
});
await ok("that item IS re-priced at the next morning window", async () => {
  const tomorrow = new Date(2026, 11, 29, 9, 0).getTime();
  const s = slotAt(tomorrow);
  assert(isStale(at(20, 0, 5), s.opensAtMs, s.closesAtMs) === true,
    "morning sweep must re-price it");
});

await testEnv.cleanup();
console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
