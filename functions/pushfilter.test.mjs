/**
 * Unit tests for the push-routing filter (2026-12-28, Midhun).
 *
 * "I see staging app notifications sent to production app as well. That is
 * wrong and shouldn't happen."
 *
 * Run: node functions/pushfilter.test.mjs
 *
 * These mirror the two pure functions in functions/index.js (tokenBelongsToApp
 * + the pkgForHousehold rule). They are deliberately NOT emulator tests: the
 * bug was a routing rule, not a Firestore permission.
 */
let pass = 0, fail = 0;
function ok(name, fn) {
  try { fn(); console.log(`  ✅ ${name}`); pass++; }
  catch (e) { console.log(`  ❌ ${name}\n     ${e.message}`); fail++; }
}
const assert = (c, m) => { if (!c) throw new Error(m || "assert failed"); };

const PROD_PKG = "com.midhun.shoppinglist";
const STAGING_PKG = "com.midhun.shoppinglist.staging";

/** Mirror of the rule in functions/index.js. */
function tokenBelongsToApp(token, ownerPkg) {
  const pkg = token.pkg;
  if (!pkg) return ownerPkg === PROD_PKG;   // legacy token: prod only
  return pkg === ownerPkg;
}

/** Mirror of pkgForHousehold + the name convention. */
function pkgForHouseholdName(name) {
  return String(name || "").toUpperCase().startsWith("STAGING")
    ? STAGING_PKG : PROD_PKG;
}

console.log("\n— household name → which app");

await ok("STAGING household is owned by the staging package", () => {
  assert(pkgForHouseholdName("STAGING") === STAGING_PKG, "STAGING");
});
await ok("HH1 (production household) is owned by the prod package", () => {
  assert(pkgForHouseholdName("HH1") === PROD_PKG, "HH1");
});
await ok("an unstyled name defaults to production", () => {
  assert(pkgForHouseholdName("") === PROD_PKG, "empty");
  assert(pkgForHouseholdName(undefined) === PROD_PKG, "undefined");
});

console.log("\n— token → does it get this household's pushes");

await ok("a prod token DOES get a production household's push", () => {
  assert(tokenBelongsToApp({ pkg: PROD_PKG }, PROD_PKG) === true, "prod→prod");
});
await ok("a prod token does NOT get a STAGING household's push (the bug)", () => {
  assert(tokenBelongsToApp({ pkg: PROD_PKG }, STAGING_PKG) === false, "prod→staging");
});
await ok("a staging token does NOT get a production household's push", () => {
  assert(tokenBelongsToApp({ pkg: STAGING_PKG }, PROD_PKG) === false, "staging→prod");
});
await ok("a staging token DOES get a STAGING household's push", () => {
  assert(tokenBelongsToApp({ pkg: STAGING_PKG }, STAGING_PKG) === true, "staging→staging");
});

console.log("\n— legacy tokens (registered before this fix, no pkg field)");

await ok("a legacy token still gets PRODUCTION pushes (no regression)", () => {
  assert(tokenBelongsToApp({}, PROD_PKG) === true, "legacy should get prod");
  assert(tokenBelongsToApp({ pkg: undefined }, PROD_PKG) === true, "undefined pkg");
  assert(tokenBelongsToApp({ pkg: "" }, PROD_PKG) === true, "empty pkg");
});
await ok("a legacy token does NOT get STAGING pushes (the fix bites)", () => {
  assert(tokenBelongsToApp({}, STAGING_PKG) === false, "legacy must not get staging");
});

console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
