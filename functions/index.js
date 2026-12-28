/**
 * Shopping List — Phase 3 Cloud Functions.
 *
 *  notifyOnEvent : Firestore trigger on households/{hid}/events/{eventId} create
 *                  → FCM to EVERY token of EVERY household member (decision #5:
 *                    the actor is notified too — no filter).
 *  reminderTick  : onSchedule every minute
 *                  → due reminders (kind=reminder, status=pending,
 *                    dueAt <= now, notifiedAt == null) → FCM to all tokens,
 *                    then stamp notifiedAt.
 *
 * Both fan out through the same helper (allTokensForHousehold).
 */
import { initializeApp } from "firebase-admin/app";
import { getFirestore, FieldValue } from "firebase-admin/firestore";
import { getMessaging } from "firebase-admin/messaging";
import { onDocumentCreated } from "firebase-functions/v2/firestore";
import { onSchedule } from "firebase-functions/v2/scheduler";
import { logger } from "firebase-functions";

initializeApp();
const db = getFirestore();

const CHANNEL = "shopping_list";

/* ------------------------------------------------------------------ */
/* shared helpers                                                      */
/* ------------------------------------------------------------------ */

/**
 * Firestore triggers / schedules run with the Admin SDK — claims bypass
 * security rules, so we can read every device token and member doc.
 *
 * Returns an array of FCM token strings for the household. Tokens live at
 * devices/{uid}/tokens/{tokenId} where the doc id IS the token.
 *
 * 2026-12-28 (Midhun): "I see staging app notifications sent to production app
 * as well. That is wrong and shouldn't happen."
 *
 * CAUSE: both builds sign in with the SAME Google account, so both register
 * their FCM token under devices/{uid}/tokens — one shared collection. This
 * fan-out sent to every token of every member, so a test event created in the
 * STAGING household pushed to the PRODUCTION app too (and vice versa).
 *
 * FIX: each token now carries `pkg` (BuildConfig.APPLICATION_ID, written by
 * PushRegistrar). A household is served by exactly ONE app build — the staging
 * household (name "STAGING") by the .staging package, everything else by the
 * production package. Tokens are filtered on that. Tokens with no `pkg` (older
 * builds, before this change) are KEPT for production so a not-yet-updated
 * prod phone still gets its notifications; they are NOT sent staging events.
 */
const PROD_PKG = "com.midhun.shoppinglist";
const STAGING_PKG = "com.midhun.shoppinglist.staging";

/** Which app build owns this household? */
async function pkgForHousehold(hid) {
  try {
    const h = await db.collection("households").doc(hid).get();
    if (h.exists && String(h.get("name") || "").toUpperCase().startsWith("STAGING")) {
      return STAGING_PKG;
    }
  } catch (e) {
    logger.warn(`pkgForHousehold(${hid}) failed`, e);
  }
  return PROD_PKG;
}

/** Does this token belong to the app build that owns `hid`? */
function tokenBelongsToApp(tokenDoc, ownerPkg) {
  const pkg = tokenDoc.get("pkg");
  if (!pkg) return ownerPkg === PROD_PKG;   // legacy token: prod only
  return pkg === ownerPkg;
}

async function allTokensForHousehold(hid) {
  // Members: households/{hid}/members/{uid}
  const members = await db.collection(`households/${hid}/members`).get();
  const uids = members.docs.map((d) => d.id);
  if (uids.length === 0) return { tokens: [], uids };

  const ownerPkg = await pkgForHousehold(hid);
  const tokens = [];
  // Where each token came from, so we can prune dead ones after send.
  const origin = [];
  for (const uid of uids) {
    const snap = await db.collection(`devices/${uid}/tokens`).get();
    for (const t of snap.docs) {
      // 2026-12-20: muted=true on a token doc silences that device (test
      // runs without disturbing the partner's phone). Flip it back to
      // false/remove the field to resume. Set via the Firestore REST API —
      // no app build needed.
      if (t.get("muted") === true) {
        logger.info(`token ${uid}/${t.id} is muted — skipped`);
        continue;
      }
      // 2026-12-28: don't cross apps — the staging household must never push
      // to the production phone, and vice versa.
      if (!tokenBelongsToApp(t, ownerPkg)) {
        logger.info(
          `token ${uid}/${t.id} is pkg=${t.get("pkg") || "(legacy)"} — skipped for ${ownerPkg}`
        );
        continue;
      }
      const fcmToken = t.get("fcmToken") || t.id;
      if (fcmToken) {
        tokens.push(fcmToken);
        origin.push({ uid, tokenId: t.id });
      }
    }
  }
  return { tokens, uids, origin };
}

/** Send one notification to each token; prune UNREGISTERED tokens. */
async function fanOut(tokens, message) {
  if (!tokens.length) return { successCount: 0, failureCount: 0, responses: [] };
  const res = await getMessaging().sendEachForMulticast({
    tokens,
    ...message,
  });
  // BatchResponse: { responses[], successCount, failureCount }
  return res;
}

/** Delete tokens FCM says are dead (UNREGISTERED / INVALID_ARGUMENT). */
async function pruneDead(tokens, origin, res) {
  if (!res || !res.responses) return;
  for (let i = 0; i < res.responses.length; i++) {
    const r = res.responses[i];
    if (r.success) continue;
    const code = r.error?.code || "";
    if (code.includes("UNREGISTERED") || code === "messaging/invalid-argument") {
      const o = origin[i];
      if (o) {
        await db.collection(`devices/${o.uid}/tokens`).doc(o.tokenId).delete();
        logger.info(`pruned dead token ${o.uid}/${o.tokenId} (${code})`);
      }
    }
  }
}

/** Human titles/bodies for each event type the app logs. */
function notificationForEvent(event, actorName) {
  const type = event.type || "";
  const name = event.name || "Item";
  switch (type) {
    case "item_added":
      return {
        title: "Shopping List",
        body: `${actorName} added ${name}`,
        data: { type, itemId: event.itemId || "" },
      };
    case "item_ordered":
      return {
        title: "Shopping List",
        body: `${actorName} ordered ${name}`,
        data: { type, itemId: event.itemId || "" },
      };
    case "reminder_done":
      return {
        title: "Reminders",
        body: `${actorName} completed ${name}`,
        data: { type, itemId: event.itemId || "" },
      };
    case "item_deleted":
      return {
        title: "Shopping List",
        body: `${actorName} removed ${name}`,
        data: { type, itemId: event.itemId || "" },
      };
    // 2026-12-20: recipe adds send ONE notification for the whole dish.
    // The N ingredient item_added events are written with silent:true so
    // they never push (see below) — this is the single push the household
    // sees. Count is carried in event.count so the body can say how many.
    case "recipe_added": {
      const n = Number(event.count) || 0;
      return {
        title: "Shopping List",
        body: n > 0
          ? `${actorName} added recipe ${name} (${n} ingredient${n === 1 ? "" : "s"})`
          : `${actorName} added recipe ${name}`,
        data: { type, itemId: event.itemId || "", recipeName: name },
      };
    }
    // 2026-12-20: deleting a whole recipe sends ONE notification, not one per
    // ingredient. The per-row item_deleted events are written with silent:true.
    case "recipe_deleted": {
      const n = Number(event.count) || 0;
      return {
        title: "Shopping List",
        body: n > 0
          ? `${actorName} removed recipe ${name} (${n} ingredient${n === 1 ? "" : "s"})`
          : `${actorName} removed recipe ${name}`,
        data: { type, itemId: event.itemId || "", recipeName: name },
      };
    }
    default:
      return {
        title: "Shopping List",
        body: `${actorName} updated the list`,
        data: { type, itemId: event.itemId || "" },
      };
  }
}

// Event types we do NOT push (the audit log is the source of truth for
// everything, but only user-facing actions ping phones).
const SILENT_EVENTS = new Set(["tag_created", "tag_updated", "tag_deleted"]);

/* ------------------------------------------------------------------ */
/* notifyOnEvent — events create → FCM fan-out to the whole household  */
/* ------------------------------------------------------------------ */

export const notifyOnEvent = onDocumentCreated(
  "households/{hid}/events/{eventId}",
  async (event) => {
    const { hid, eventId } = event.params;
    const data = event.data?.data();
    if (!data) return;

    const type = data.type || "";
    if (SILENT_EVENTS.has(type)) {
      logger.info(`event ${eventId} (${type}) is silent — no push`);
      return;
    }
    // 2026-12-20: per-event silence. Recipe ingredients are written with
    // silent:true (one recipe_added event carries the single push), and
    // test runs can set it too. The audit row is still written — only the
    // FCM fan-out is skipped.
    if (data.silent === true) {
      logger.info(`event ${eventId} (${type}) has silent:true — no push`);
      return;
    }

    // Resolve the actor's display name once (fallback "Someone").
    let actorName = "Someone";
    if (data.actorUid) {
      try {
        const m = await db
          .collection(`households/${hid}/members`)
          .doc(data.actorUid)
          .get();
        if (m.exists && m.get("displayName")) actorName = m.get("displayName");
      } catch (e) {
        // fall through with default
      }
    }

    const { tokens, origin } = await allTokensForHousehold(hid);
    if (!tokens.length) {
      logger.info(`event ${eventId} (${type}) — household ${hid} has no tokens`);
      return;
    }

    const msg = notificationForEvent(data, actorName);
    try {
      const res = await fanOut(tokens, {
        notification: { title: msg.title, body: msg.body },
        data: msg.data,
        android: {
          notification: {
            channelId: CHANNEL,
            sound: "default",
          },
        },
      });
      logger.info(
        `event ${eventId} (${type}) → ${res.successCount}/${tokens.length} delivered`
      );
      await pruneDead(tokens, origin, res);
    } catch (e) {
      logger.error(`fan-out failed for event ${eventId}`, e);
    }
  }
);

/* ------------------------------------------------------------------ */
/* reminderTick — every minute: due reminders → FCM, stamp notifiedAt  */
/* ------------------------------------------------------------------ */

export const reminderTick = onSchedule(
  {
    schedule: "every 1 minutes",
    timeZone: "Asia/Kolkata",
    retryCount: 0,
  },
  async () => {
    const now = new Date();

    // Firestore has no cross-collection query for subcollections; read each
    // household and filter its reminders. Household count is tiny (1).
    const households = await db.collection("households").get();
    let total = 0;

    for (const h of households.docs) {
      const hid = h.id;
      const itemsRef = db.collection(`households/${hid}/items`);

      const due = await itemsRef
        .where("kind", "==", "reminder")
        .where("status", "==", "pending")
        .where("dueAt", "<=", now)
        .get();

      const pending = [];
      for (const d of due.docs) {
        if (d.get("notifiedAt") != null) continue; // already told them
        pending.push(d);
      }
      if (!pending.length) continue;

      const { tokens, origin } = await allTokensForHousehold(hid);
      if (tokens.length) {
        for (const d of pending) {
          const name = d.get("name") || "Reminder";
          try {
            const res = await fanOut(tokens, {
              notification: {
                title: "Reminder",
                body: name,
              },
              data: { type: "reminder_due", itemId: d.id },
              android: {
                notification: { channelId: CHANNEL, sound: "default" },
              },
            });
            await pruneDead(tokens, origin, res);
            logger.info(
              `reminder ${d.id} (${name}) → ${res.successCount}/${tokens.length} delivered`
            );
          } catch (e) {
            logger.error(`reminder fan-out failed for ${d.id}`, e);
          }
        }
      }

      // Stamp notifiedAt regardless (else the same reminder re-fires forever).
      await Promise.all(
        pending.map((d) =>
          itemsRef.doc(d.id).update({ notifiedAt: FieldValue.serverTimestamp() })
        )
      );
      total += pending.length;
    }

    if (total > 0) logger.info(`reminderTick fired ${total} reminder(s)`);
  }
);
