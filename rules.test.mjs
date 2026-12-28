/**
 * Firestore rules tests — run against the emulator.
 *
 *   npx firebase emulators:exec --only firestore --project shopping-list-2dac9 \
 *     "node rules.test.mjs"
 *
 * Proves the matrix in PLAN.md §4b/4c:
 *   - admin may configure tags, member may NOT
 *   - member may add/order items; addedBy must be self
 *   - non-member cannot read items/tags
 *   - invite join: live code + matching inviteCodeUsed only
 *   - events append-only
 */
import {
  assertSucceeds,
  assertFails,
  initializeTestEnvironment,
} from "@firebase/rules-unit-testing";
import { doc, setDoc, updateDoc, getDoc, getDocs, deleteDoc, collection, addDoc, Timestamp } from "firebase/firestore";
import { readFileSync } from "node:fs";

const ADMIN = "uid-admin";
const WIFE = "uid-wife";
const STRANGER = "uid-stranger";
const HID = "hh1";

const testEnv = await initializeTestEnvironment({
  projectId: "shopping-list-2dac9",
  firestore: {
    rules: readFileSync("firestore.rules", "utf8"),
    host: "127.0.0.1",
    port: 8088,
  },
});

// helpers
const db = (uid) => testEnv.authenticatedContext(uid).firestore();
const now = () => Timestamp.now();
const future = () => Timestamp.fromMillis(Date.now() + 3600_000);
const past = () => Timestamp.fromMillis(Date.now() - 60_000);

let pass = 0, fail = 0;
async function ok(name, fn) {
  try { await fn(); pass++; console.log(`  ✅ ${name}`); }
  catch (e) { fail++; console.log(`  ❌ ${name}\n      ${e.message?.split("\n")[0]}`); }
}

// ---- seed via admin (rules bypass with clearFirestore + withSecurityRulesDisabled) ----
await testEnv.withSecurityRulesDisabled(async (ctx) => {
  const f = ctx.firestore();
  await setDoc(doc(f, "households", HID), {
    name: "HH1", inviteCode: "ABC123", inviteExpiresAt: future(),
    createdAt: now(), memberIds: [ADMIN],
  });
  await setDoc(doc(f, "households", HID, "members", ADMIN), {
    email: "m@x.com", displayName: "Midhun", role: "admin", joinedAt: now(),
  });
});

console.log("\n— household read —");
await ok("stranger can read household doc (invite lookup)", async () => {
  await assertSucceeds(getDoc(doc(db(STRANGER), "households", HID)));
});

// 2026-12-18: the app's re-login lookup (HouseholdStore.findMyHousehold) lists
// households then reads the caller's own member doc. Lock that path in.
await ok("signed-in user can list households (re-login lookup)", async () => {
  await assertSucceeds(getDocs(collection(db(WIFE), "households")));
});
await ok("member can read own member doc (re-login lookup)", async () => {
  // seed wife as member via admin, then read as wife
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const f = ctx.firestore();
    await setDoc(doc(f, "households", HID, "members", WIFE), {
      email: "w@x.com", displayName: "Malavika", role: "member", joinedAt: now(),
    });
  });
  await assertSucceeds(getDoc(doc(db(WIFE), "households", HID, "members", WIFE)));
  // clean up so the later invite-join test (setDoc create) still passes
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await deleteDoc(doc(ctx.firestore(), "households", HID, "members", WIFE));
  });
});
await ok("stranger cannot read someone else's member doc", async () => {
  await assertFails(getDoc(doc(db(STRANGER), "households", HID, "members", ADMIN)));
});

console.log("\n— non-member cannot read member/item data —");
await ok("stranger cannot read members", async () => {
  await assertFails(getDoc(doc(db(STRANGER), "households", HID, "members", ADMIN)));
});
await ok("stranger cannot read items", async () => {
  await assertFails(getDoc(doc(db(STRANGER), "households", HID, "items", "i1")));
});
await ok("stranger cannot add item", async () => {
  await assertFails(addDoc(collection(db(STRANGER), "households", HID, "items"), {
    kind: "shopping", name: "x", addedBy: STRANGER, addedAt: now(), status: "pending", source: "manual",
  }));
});
await ok("stranger cannot add tag", async () => {
  await assertFails(addDoc(collection(db(STRANGER), "households", HID, "tags"), {
    uidHex: "AA", label: "x", itemName: "y", active: true, createdBy: STRANGER, createdAt: now(),
  }));
});

console.log("\n— invite join —");
await ok("stranger CAN join with live invite + matching code", async () => {
  await assertSucceeds(setDoc(doc(db(WIFE), "households", HID, "members", WIFE), {
    email: "w@x.com", displayName: "Malavika", role: "member", joinedAt: now(),
    inviteCodeUsed: "ABC123",
  }));
});
await ok("join with WRONG code is rejected", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await deleteDoc(doc(ctx.firestore(), "households", HID, "members", WIFE));
  });
  await assertFails(setDoc(doc(db(WIFE), "households", HID, "members", WIFE), {
    email: "w@x.com", displayName: "Malavika", role: "member", joinedAt: now(),
    inviteCodeUsed: "WRONG1",
  }));
});
await ok("join when invite EXPIRED is rejected", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await updateDoc(doc(ctx.firestore(), "households", HID), { inviteExpiresAt: past() });
  });
  await assertFails(setDoc(doc(db(WIFE), "households", HID, "members", WIFE), {
    email: "w@x.com", displayName: "Malavika", role: "member", joinedAt: now(),
    inviteCodeUsed: "ABC123",
  }));
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await updateDoc(doc(ctx.firestore(), "households", HID), { inviteExpiresAt: future() });
  });
});

// re-add wife as member directly (bypass) for the remaining tests
await testEnv.withSecurityRulesDisabled(async (ctx) => {
  await setDoc(doc(ctx.firestore(), "households", HID, "members", WIFE), {
    email: "w@x.com", displayName: "Malavika", role: "member", joinedAt: now(),
  });
});

console.log("\n— member (wife) —");
await ok("wife CAN add item (addedBy=self)", async () => {
  await assertSucceeds(addDoc(collection(db(WIFE), "households", HID, "items"), {
    kind: "shopping", name: "Milk", addedBy: WIFE, addedAt: now(), status: "pending", source: "manual",
  }));
});
await ok("wife CANNOT add item claiming addedBy=admin", async () => {
  await assertFails(addDoc(collection(db(WIFE), "households", HID, "items"), {
    kind: "shopping", name: "Milk", addedBy: ADMIN, addedAt: now(), status: "pending", source: "manual",
  }));
});
await ok("wife CANNOT create a tag (admin only)", async () => {
  await assertFails(addDoc(collection(db(WIFE), "households", HID, "tags"), {
    uidHex: "BB", label: "x", itemName: "y", active: true, createdBy: WIFE, createdAt: now(),
  }));
});
await ok("wife CANNOT update a tag (admin only)", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await setDoc(doc(ctx.firestore(), "households", HID, "tags", "t1"), {
      uidHex: "BB", label: "x", itemName: "y", active: true, createdBy: ADMIN, createdAt: now(),
    });
  });
  await assertFails(updateDoc(doc(db(WIFE), "households", HID, "tags", "t1"), { label: "z" }));
});
await ok("wife CAN update item status (order)", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await setDoc(doc(ctx.firestore(), "households", HID, "items", "i2"), {
      kind: "shopping", name: "Rice", addedBy: ADMIN, addedAt: now(), status: "pending", source: "manual",
    });
  });
  await assertSucceeds(updateDoc(doc(db(WIFE), "households", HID, "items", "i2"), {
    status: "ordered", orderedBy: WIFE, orderedAt: now(),
  }));
});
await ok("wife CANNOT change addedBy on update", async () => {
  await assertFails(updateDoc(doc(db(WIFE), "households", HID, "items", "i2"), {
    addedBy: WIFE,
  }));
});

console.log("\n— admin —");
await ok("admin CAN create tag", async () => {
  await assertSucceeds(addDoc(collection(db(ADMIN), "households", HID, "tags"), {
    uidHex: "CC", label: "Pumpkin", itemName: "Pumpkin", active: true, createdBy: ADMIN, createdAt: now(),
  }));
});

console.log("\n— events append-only —");
await ok("member CAN create event with actorUid=self", async () => {
  await assertSucceeds(addDoc(collection(db(WIFE), "households", HID, "events"), {
    type: "item_added", actorUid: WIFE, payload: {}, createdAt: now(),
  }));
});
await ok("member CANNOT forge actorUid", async () => {
  await assertFails(addDoc(collection(db(WIFE), "households", HID, "events"), {
    type: "item_added", actorUid: ADMIN, payload: {}, createdAt: now(),
  }));
});
await ok("event cannot be updated", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await setDoc(doc(ctx.firestore(), "households", HID, "events", "e1"), {
      type: "item_added", actorUid: WIFE, payload: {}, createdAt: now(),
    });
  });
  await assertFails(updateDoc(doc(db(WIFE), "households", HID, "events", "e1"), { type: "item_ordered" }));
});

console.log("\n— device tokens —");
await ok("owner CAN write own fcm token", async () => {
  await assertSucceeds(setDoc(doc(db(WIFE), "devices", WIFE, "tokens", "tok1"), {
    fcmToken: "abc", platform: "android", lastSeen: now(),
  }));
});
await ok("stranger CANNOT write someone else's token", async () => {
  await assertFails(setDoc(doc(db(STRANGER), "devices", WIFE, "tokens", "tok2"), {
    fcmToken: "abc", platform: "android", lastSeen: now(),
  }));
});

// --- The exact sequence the Android app performs on "Create household" ---
console.log("\n— app: create household (GateActivity → HouseholdStore.createHousehold) —");
const NEW_UID = "uid-newadmin";
const NEW_HID = "hh-new";
await ok("create: household doc with memberIds=[self] is allowed", async () => {
  await assertSucceeds(setDoc(doc(db(NEW_UID), "households", NEW_HID), {
    id: NEW_HID, name: "HH1", inviteCode: "NEWCODE",
    inviteExpiresAt: future(), createdAt: now(), memberIds: [NEW_UID],
  }));
});
await ok("create: member doc (creator path) is allowed", async () => {
  await assertSucceeds(setDoc(doc(db(NEW_UID), "households", NEW_HID, "members", NEW_UID), {
    email: "n@x.com", displayName: "New Admin", role: "admin",
    joinedAt: now(), inviteCodeUsed: "NEWCODE",
  }));
});
await ok("create: admin can then add a tag", async () => {
  await assertSucceeds(addDoc(collection(db(NEW_UID), "households", NEW_HID, "tags"), {
    uidHex: "DD", label: "Soap", itemName: "Soap", active: true,
    createdBy: NEW_UID, createdAt: now(),
  }));
});
await ok("create: hostile user cannot create a household claiming someone else's memberIds", async () => {
  await assertFails(setDoc(doc(db("uid-evil"), "households", "hh-evil"), {
    id: "hh-evil", name: "X", inviteCode: "EVIL1",
    inviteExpiresAt: future(), createdAt: now(), memberIds: [NEW_UID],
  }));
});


console.log("\n— item delete (2026-12-18: any member may hard-delete) —");
await ok("member (wife) CAN hard-delete an item", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await setDoc(doc(ctx.firestore(), "households", HID, "items", "del1"), {
      kind: "shopping", name: "Old", addedBy: ADMIN, addedAt: now(),
      status: "ordered", source: "manual",
    });
  });
  await assertSucceeds(deleteDoc(doc(db(WIFE), "households", HID, "items", "del1")));
});
await ok("member CAN log item_deleted event after delete", async () => {
  await assertSucceeds(addDoc(collection(db(WIFE), "households", HID, "events"), {
    type: "item_deleted", actorUid: WIFE, itemId: "del1", name: "Old", createdAt: now(),
  }));
});
await ok("stranger CANNOT hard-delete an item", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await setDoc(doc(ctx.firestore(), "households", HID, "items", "del2"), {
      kind: "shopping", name: "Keep", addedBy: ADMIN, addedAt: now(),
      status: "ordered", source: "manual",
    });
  });
  await assertFails(deleteDoc(doc(db(STRANGER), "households", HID, "items", "del2")));
});

console.log("\n— pricing kill switch (2026-12-24: config/app.pricingEnabled) —");
// Seed config/app the way the console/Admin SDK does.
await testEnv.withSecurityRulesDisabled(async (ctx) => {
  await setDoc(doc(ctx.firestore(), "config", "app"), {
    versionCode: 10, versionName: "1.8",
    apkUrl: "https://example.invalid/ShoppingList.apk",
    pricingEnabled: true,
  });
  // Global admin marker — seeded once from the console.
  await setDoc(doc(ctx.firestore(), "admins", ADMIN), { admin: true });
});
await ok("any signed-in user can READ config/app (update check)", async () => {
  await assertSucceeds(getDoc(doc(db(WIFE), "config", "app")));
});
await ok("global admin CAN flip pricingEnabled from the app", async () => {
  await assertSucceeds(updateDoc(doc(db(ADMIN), "config", "app"), {
    pricingEnabled: false,
  }));
});
await ok("ordinary member CANNOT flip pricingEnabled", async () => {
  await assertFails(updateDoc(doc(db(WIFE), "config", "app"), {
    pricingEnabled: false,
  }));
});
await ok("admin CANNOT rewrite apkUrl through the pricing toggle", async () => {
  await assertFails(updateDoc(doc(db(ADMIN), "config", "app"), {
    apkUrl: "https://evil.invalid/x.apk",
  }));
});
await ok("admin CANNOT flip pricingEnabled AND apkUrl together", async () => {
  await assertFails(updateDoc(doc(db(ADMIN), "config", "app"), {
    pricingEnabled: true, apkUrl: "https://evil.invalid/y.apk",
  }));
});
await ok("member CANNOT write admins/* (no self-promotion)", async () => {
  await assertFails(setDoc(doc(db(WIFE), "admins", WIFE), { admin: true }));
});
await ok("member CANNOT create admins/* for someone else", async () => {
  await assertFails(setDoc(doc(db(WIFE), "admins", ADMIN), { admin: true }));
});

console.log("\n— price refresh window claims (2026-12-28: twice a day, shared) —");
await ok("member CAN claim a window (create the claim doc)", async () => {
  await assertSucceeds(setDoc(doc(db(ADMIN), "households", HID,
          "priceSchedule", "2026-12-28T0"), {
    claimedBy: ADMIN, claimedAt: now(),
  }));
});
await ok("member CANNOT claim the SAME window twice (doc exists)", async () => {
  await assertFails(setDoc(doc(db(WIFE), "households", HID,
          "priceSchedule", "2026-12-28T0"), {
    claimedBy: WIFE, claimedAt: now(),
  }));
});
await ok("member CAN claim a DIFFERENT window (evening)", async () => {
  await assertSucceeds(setDoc(doc(db(WIFE), "households", HID,
          "priceSchedule", "2026-12-28T1"), {
    claimedBy: WIFE, claimedAt: now(),
  }));
});
await ok("member CANNOT update an existing claim (immutable)", async () => {
  await assertFails(updateDoc(doc(db(WIFE), "households", HID,
          "priceSchedule", "2026-12-28T0"), {
    claimedBy: WIFE,
  }));
});
await ok("member CANNOT delete a claim (window stays spent)", async () => {
  await assertFails(deleteDoc(doc(db(ADMIN), "households", HID,
          "priceSchedule", "2026-12-28T0")));
});
await ok("member CANNOT claim a window in someone else's name", async () => {
  await assertFails(setDoc(doc(db(WIFE), "households", HID,
          "priceSchedule", "2026-12-28T9"), {
    claimedBy: ADMIN, claimedAt: now(),
  }));
});
await ok("stranger CANNOT read a window claim", async () => {
  await assertFails(getDoc(doc(db(STRANGER), "households", HID,
          "priceSchedule", "2026-12-28T0")));
});

await testEnv.cleanup();
console.log(`\n${pass} passed, ${fail} failed`);
process.exit(fail ? 1 : 0);
