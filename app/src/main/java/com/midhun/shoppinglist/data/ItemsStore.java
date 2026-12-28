package com.midhun.shoppinglist.data;

import com.google.android.gms.tasks.Tasks;
import com.google.firebase.Timestamp;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.QuerySnapshot;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Writes to households/{hid}/items + the events audit rows. */
public class ItemsStore {

    /**
     * 2026-12-19: sentinel returned by the add path when the item already
     * exists. Distinct from null (a real failure) so the caller can tell
     * "duplicate" from "couldn't save" without an extra query.
     */
    public static final String DUPLICATE = "__DUPLICATE__";


    /** Add a manual item; addedByName is denormalised so rows read without joins. */
    public static String add(String hid, String kind, String name, String note) {
        return addWithDue(hid, kind, name, note, null);
    }

    /** Add with an optional due timestamp (reminders; reminderTick reads this). */
    public static String addWithDue(String hid, String kind, String name, String note,
                                    Timestamp dueAt) {
        return addInternal(hid, kind, name, note, dueAt, "manual", null);
    }

    /** NFC scan-to-add: source="nfc" + the tag's uidHex (Phase 4). */
    public static String addFromTag(String hid, String name, String uidHex) {
        return addInternal(hid, "shopping", name, "", null, "nfc", uidHex);
    }

    /**
     * 2026-12-20 (v1.4): write a whole recipe in one go.
     *
     *   N items   : source="recipe", recipeId + recipeName set, status=pending
     *               each writes a SILENT item_added event (no push)
     *   1 event   : recipe_added {name=recipeName, count=N} — the single push
     *
     * Recipe rows BYPASS the pending-name duplicate gate (Midhun 2026-12-20:
     * a recipe ingredient may duplicate a standalone pending item — they are
     * different lists). Returns the number of rows written, or -1 on failure.
     */
    public static int addRecipe(String hid, String recipeName, List<String[]> ingredients) {
        return addRecipe(hid, recipeName, ingredients, null, null);
    }

    /**
     * 2026-12-20 (v1.5): same as addRecipe but also stores the cooking method
     * in `recipes/{recipeId}` — {recipeName, serves, ingredients[], steps[]}.
     * One doc per recipe, read back when the user opens the recipe view.
     */
    public static int addRecipe(String hid, String recipeName, List<String[]> ingredients,
                                List<String> steps, String serves) {
        if (recipeName == null || recipeName.trim().isEmpty() || ingredients == null
                || ingredients.isEmpty()) return -1;
        try {
            String rid = java.util.UUID.randomUUID().toString().substring(0, 8);
            int written = 0;
            String firstId = null;
            for (String[] ing : ingredients) {
                if (ing == null || ing.length == 0) continue;
                String name = ing[0] == null ? "" : ing[0].trim();
                String qty = ing.length > 1 && ing[1] != null ? ing[1].trim() : "";
                if (name.isEmpty()) continue;

                Map<String, Object> m = new HashMap<>();
                m.put("kind", "shopping");
                m.put("name", name);
                m.put("note", qty);            // qty rides in note so the row shows it
                m.put("status", "pending");
                m.put("addedBy", Repo.uid());
                m.put("addedByName", Repo.displayName());
                m.put("addedAt", Timestamp.now());
                m.put("source", "recipe");
                m.put("recipeId", rid);
                m.put("recipeName", recipeName.trim());
                m.put("sortOrder", Timestamp.now().toDate().getTime());

                DocumentReference ref = Repo.items(hid).document();
                Tasks.await(ref.set(m));
                if (firstId == null) firstId = ref.getId();
                // silent: the whole recipe is announced by ONE recipe_added
                // event below — per-ingredient pushes would spam the phones.
                logEventSilent(hid, "item_added", ref.getId(), name);
                written++;
            }
            if (written == 0) return -1;

            // 2026-12-20 (v1.5): store the method so "View recipe" can show
            // numbered cooking steps (option 2). Best-effort — a failed write
            // must not lose the ingredient rows.
            if (steps != null && !steps.isEmpty()) {
                try {
                    Map<String, Object> rm = new HashMap<>();
                    rm.put("recipeName", recipeName.trim());
                    rm.put("serves", serves == null ? "" : serves.trim());
                    rm.put("steps", steps);
                    rm.put("ingredients", ingredients.size());
                    rm.put("addedBy", Repo.uid());
                    rm.put("addedAt", Timestamp.now());
                    Tasks.await(Repo.recipes(hid).document(rid).set(rm));
                } catch (Exception e) {
                    android.util.Log.w("ItemsStore", "recipe method write failed: " + rid, e);
                }
            }

            Map<String, Object> e = new HashMap<>();
            e.put("type", "recipe_added");
            e.put("actorUid", Repo.uid());
            e.put("itemId", firstId);
            e.put("name", recipeName.trim());
            e.put("count", written);
            e.put("createdAt", Timestamp.now());
            Tasks.await(Repo.events(hid).document().set(e));
            return written;
        } catch (Exception e) {
            android.util.Log.e("ItemsStore", "addRecipe failed: hid=" + hid
                    + " recipe=" + recipeName, e);
            return -1;
        }
    }

    /** 2026-12-20 (v1.5): read a recipe's stored method, or null. */
    public static Map<String, Object> recipeMethod(String hid, String recipeId) {
        try {
            DocumentSnapshot d = Tasks.await(Repo.recipes(hid).document(recipeId).get());
            return d.exists() ? d.getData() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 2026-12-20 (v1.5): delete every row of a recipe (cancelled plans).
     * Hard-deletes the item docs + the method doc.
     *
     * 2026-12-20 (later): the per-row item_deleted events are now SILENT —
     * deleting a 14-ingredient recipe used to fire 14 pushes. One
     * `recipe_deleted` event carries the single notification instead.
     */
    public static int deleteRecipe(String hid, String recipeId) {
        if (recipeId == null || recipeId.isEmpty()) return 0;
        int n = 0;
        String rname = null;
        try {
            QuerySnapshot qs = Tasks.await(Repo.items(hid)
                    .whereEqualTo("recipeId", recipeId).get());
            for (DocumentSnapshot d : qs.getDocuments()) {
                String name = d.getString("name");
                if (rname == null) rname = d.getString("recipeName");
                Tasks.await(Repo.items(hid).document(d.getId()).delete());
                logEventSilent(hid, "item_deleted", d.getId(), name);
                n++;
            }
            try {
                Tasks.await(Repo.recipes(hid).document(recipeId).delete());
            } catch (Exception ignored) { }

            if (n > 0) {
                Map<String, Object> e = new HashMap<>();
                e.put("type", "recipe_deleted");
                e.put("actorUid", Repo.uid());
                e.put("itemId", recipeId);
                e.put("name", rname == null || rname.trim().isEmpty()
                        ? "recipe" : rname.trim());
                e.put("count", n);
                e.put("createdAt", Timestamp.now());
                Tasks.await(Repo.events(hid).document().set(e));
            }
        } catch (Exception e) {
            android.util.Log.e("ItemsStore", "deleteRecipe failed: " + recipeId, e);
        }
        return n;
    }

    /**
     * 2026-12-20: audit event that never pushes. Used by the recipe write
     * path — notifyOnEvent sees silent:true and skips the FCM fan-out.
     */
    public static void logEventSilent(String hid, String type, String itemId, String name) {
        try {
            Map<String, Object> e = new HashMap<>();
            e.put("type", type);
            e.put("actorUid", Repo.uid());
            e.put("itemId", itemId);
            if (name != null) e.put("name", name);
            e.put("silent", true);
            e.put("createdAt", Timestamp.now());
            Repo.events(hid).document().set(e);
        } catch (Exception ignored) { }
    }

    /**
     * Does a PENDING item with this name already exist for this kind?
     * 2026-12-19 (Midhun): "no duplicate avoiding setup, I was able to add
     * multiple duplicate which was not there in the debug version".
     *
     * Compare case-insensitively on the trimmed name, and only against
     * status=pending — an ordered/done row must not block re-adding the same
     * thing next week. Runs client-side because there is no server.
     */
    public static boolean isNamePending(String hid, String kind, String name) {
        if (name == null) return false;
        String needle = name.trim();
        if (needle.isEmpty()) return false;
        try {
            QuerySnapshot qs = Tasks.await(Repo.items(hid)
                    .whereEqualTo("kind", kind)
                    .whereEqualTo("status", "pending")
                    .get());
            for (DocumentSnapshot d : qs.getDocuments()) {
                if (d.getBoolean("deleted") != null && d.getBoolean("deleted")) continue;
                // 2026-12-20 (v1.4): recipe ingredient rows are their own list.
                // A recipe "Onion" must NOT block a standalone "Onion" add.
                String rid = d.getString("recipeId");
                if (rid != null && !rid.isEmpty()) continue;
                String n = d.getString("name");
                if (n != null && n.trim().equalsIgnoreCase(needle)) return true;
            }
            return false;
        } catch (Exception e) {
            // If the check itself fails we let the add through rather than
            // silently lose an item the user asked for.
            android.util.Log.e("ItemsStore", "isNamePending failed: hid=" + hid
                    + " kind=" + kind + " name=" + name, e);
            return false;
        }
    }

    /** Same check, but against the NFC tag id (decision #3 path, belt+braces). */
    public static boolean isTagPending(String hid, String uidHex) {
        if (uidHex == null) return false;
        try {
            QuerySnapshot qs = Tasks.await(Repo.items(hid)
                    .whereEqualTo("nfcTagId", uidHex)
                    .whereEqualTo("status", "pending")
                    .limit(1).get());
            return !qs.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 2026-12-20 (v1.4): Gemini-backed duplicate check.
     *
     * The exact-string gate (isNamePending) misses spelling/name variants —
     * "maggi" vs "Maggie", "curd" vs "yogurt". Ask Gemini for the canonical
     * name, then compare the canonical name AND the pending list's names
     * against it. Falls back to the exact-string gate on any failure, so a
     * dead network can never let a duplicate through OR block a real add.
     *
     * Only called when the list is non-empty and the exact gate missed —
     * that's the only case where a variant could exist. So a household with
     * an empty list pays zero Gemini latency on an add.
     */
    public static boolean isNamePendingSmart(String hid, String kind, String name) {
        if (isNamePending(hid, kind, name)) return true;
        try {
            QuerySnapshot qs = Tasks.await(Repo.items(hid)
                    .whereEqualTo("kind", kind)
                    .whereEqualTo("status", "pending")
                    .limit(1).get());
            if (qs.isEmpty()) return false;   // nothing pending → no variant to catch
        } catch (Exception e) {
            return false;
        }
        String canon = GeminiClient.normaliseName(name);
        if (canon == null || canon.isEmpty()) return false;   // fallback already done
        try {
            QuerySnapshot qs = Tasks.await(Repo.items(hid)
                    .whereEqualTo("kind", kind)
                    .whereEqualTo("status", "pending")
                    .get());
            for (DocumentSnapshot d : qs.getDocuments()) {
                if (d.getBoolean("deleted") != null && d.getBoolean("deleted")) continue;
                // Recipe rows are a separate list — never block a standalone add.
                String rid = d.getString("recipeId");
                if (rid != null && !rid.isEmpty()) continue;
                String n = d.getString("name");
                if (n == null) continue;
                if (n.trim().equalsIgnoreCase(canon.trim())) return true;
            }
            return false;
        } catch (Exception e) {
            return isNamePending(hid, kind, name);
        }
    }

    private static String addInternal(String hid, String kind, String name, String note,
                                      Timestamp dueAt, String source, String nfcTagId) {
        try {
            // 2026-12-19: one gate for every add path (manual sheet + NFC +
            // widget). Manual adds are de-duped by name, NFC adds by tag id —
            // an NFC tag whose item name was typed manually must still be
            // refused (that was the debug-version behaviour).
            String cleanName = name == null ? "" : name.trim();
            if (cleanName.isEmpty()) return null;
            if (nfcTagId != null) {
                if (isTagPending(hid, nfcTagId)) return DUPLICATE;
            }
            // 2026-12-20 (v1.4): manual adds also go through Gemini
            // normalisation (fallback = exact-string only, inside the helper).
            if ("manual".equals(source)) {
                if (isNamePendingSmart(hid, kind, cleanName)) return DUPLICATE;
            } else if (isNamePending(hid, kind, cleanName)) {
                return DUPLICATE;
            }
            name = cleanName;

            Map<String, Object> m = new HashMap<>();
            m.put("kind", kind);
            m.put("name", name);
            m.put("note", note == null ? "" : note);
            m.put("status", "pending");
            m.put("addedBy", Repo.uid());
            m.put("addedByName", Repo.displayName());
            m.put("addedAt", Timestamp.now());
            m.put("source", source);
            m.put("sortOrder", Timestamp.now().toDate().getTime());
            if (nfcTagId != null) m.put("nfcTagId", nfcTagId);
            if (dueAt != null) {
                m.put("dueAt", dueAt);
                m.put("notifiedAt", null);
            }

            DocumentReference ref = Repo.items(hid).document();
            Tasks.await(ref.set(m));
            // 2026-12-19: the audit event is fire-and-forget now. It's a second
            // round-trip that the UI doesn't need to wait for — the Cloud
            // Function triggers on the doc create whether or not we await it.
            logEventAsync(hid, "item_added", ref.getId(), name);
            return ref.getId();
        } catch (Exception e) {
            // 2026-12-19: surface the swallowed failure — an add that silently
            // returns null is indistinguishable from a duplicate rejection.
            android.util.Log.e("ItemsStore", "addInternal failed: hid=" + hid
                    + " kind=" + kind + " name=" + name + " source=" + source, e);
            return null;
        }
    }

    /** shopping -> ordered, reminder -> done. */
    public static boolean complete(String hid, String itemId, String kind) {
        try {
            Map<String, Object> m = new HashMap<>();
            m.put("status", "reminder".equals(kind) ? "done" : "ordered");
            m.put("orderedBy", Repo.uid());
            m.put("orderedAt", Timestamp.now());
            Tasks.await(Repo.items(hid).document(itemId).update(m));
            logEvent(hid, "reminder".equals(kind) ? "reminder_done" : "item_ordered",
                    itemId, null);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 2026-12-20 (v1.4): one-way cascade when a RECIPE ingredient is ordered.
     *
     * Marks the standalone pending item with the same (case-insensitive) name
     * as ordered too, so "Onion" doesn't linger after the recipe that needed
     * it got bought. Only standalone rows are touched — other recipe rows are
     * skipped (a dish's own ingredients are ordered one by one), and this is
     * never called from the standalone path, so the cascade is one-way.
     *
     * Returns the number of twins marked ordered.
     */
    public static int completePendingTwin(String hid, String name, String excludeItemId) {
        if (name == null) return 0;
        String needle = name.trim();
        if (needle.isEmpty()) return 0;
        int n = 0;
        try {
            QuerySnapshot qs = Tasks.await(Repo.items(hid)
                    .whereEqualTo("kind", "shopping")
                    .whereEqualTo("status", "pending")
                    .get());
            for (DocumentSnapshot d : qs.getDocuments()) {
                if (excludeItemId != null && excludeItemId.equals(d.getId())) continue;
                if (d.getBoolean("deleted") != null && d.getBoolean("deleted")) continue;
                // Skip other recipe rows — only standalone pending items cascade.
                String rid = d.getString("recipeId");
                if (rid != null && !rid.isEmpty()) continue;
                String dn = d.getString("name");
                if (dn == null || !dn.trim().equalsIgnoreCase(needle)) continue;
                Map<String, Object> m = new HashMap<>();
                m.put("status", "ordered");
                m.put("orderedBy", Repo.uid());
                m.put("orderedAt", Timestamp.now());
                Tasks.await(Repo.items(hid).document(d.getId()).update(m));
                // 2026-12-20: SILENT — the recipe ingredient's own item_ordered
                // already produced the one push for this tap. A loud event
                // here would double-notify for a single action.
                logEventSilent(hid, "item_ordered", d.getId(), dn);
                n++;
            }
        } catch (Exception e) {
            android.util.Log.e("ItemsStore", "completePendingTwin failed: " + name, e);
        }
        return n;
    }

    /** Soft-delete via a flag the UI filters out; admin may hard-delete. */
    public static boolean softDelete(String hid, String itemId) {
        try {
            Tasks.await(Repo.items(hid).document(itemId)
                    .update("deleted", true, "deletedAt", Timestamp.now()));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static boolean hardDelete(String hid, String itemId) {
        try {
            Tasks.await(Repo.items(hid).document(itemId).delete());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 2026-12-18 (Midhun): ordered/done items are cleared the next calendar day.
     * Deletes every item whose orderedAt is on a day before today (device
     * local timezone). Returns the names that were deleted.
     *
     * Every delete logs an item_deleted event so the Phase 3 Cloud Function can
     * notify all household members.
     */
    public static java.util.List<String> deleteOrderedBeforeToday(String hid) {
        java.util.List<String> removed = new java.util.ArrayList<>();
        try {
            QuerySnapshot qs = Tasks.await(
                    Repo.items(hid).whereEqualTo("status", "ordered").get());
            java.util.Calendar today = java.util.Calendar.getInstance();
            int todayY = today.get(java.util.Calendar.YEAR);
            int todayD = today.get(java.util.Calendar.DAY_OF_YEAR);

            for (DocumentSnapshot d : qs.getDocuments()) {
                Timestamp oa = d.getTimestamp("orderedAt");
                if (oa == null) {
                    // No orderedAt (shouldn't happen for status=ordered): use addedAt.
                    oa = d.getTimestamp("addedAt");
                }
                if (oa != null) {
                    java.util.Calendar c = java.util.Calendar.getInstance();
                    c.setTime(oa.toDate());
                    int y = c.get(java.util.Calendar.YEAR);
                    int day = c.get(java.util.Calendar.DAY_OF_YEAR);
                    // Different calendar day (older than today).
                    if (y < todayY || (y == todayY && day < todayD)) {
                        String name = d.getString("name");
                        Tasks.await(Repo.items(hid).document(d.getId()).delete());
                        // 2026-12-22 (Midhun): the date-change cleanup must not
                        // push. Silent event — audit row only, no FCM fan-out.
                        logEventSilent(hid, "item_deleted", d.getId(), name);
                        removed.add(name == null ? "" : name);
                    }
                }
            }
        } catch (Exception e) {
            // Best effort — never crash the list over cleanup.
        }
        return removed;
    }

    /** Same cleanup for reminders that were marked done on a previous day. */
    public static java.util.List<String> deleteDoneBeforeToday(String hid) {
        java.util.List<String> removed = new java.util.ArrayList<>();
        try {
            QuerySnapshot qs = Tasks.await(
                    Repo.items(hid).whereEqualTo("status", "done").get());
            java.util.Calendar today = java.util.Calendar.getInstance();
            int todayY = today.get(java.util.Calendar.YEAR);
            int todayD = today.get(java.util.Calendar.DAY_OF_YEAR);

            for (DocumentSnapshot d : qs.getDocuments()) {
                Timestamp oa = d.getTimestamp("orderedAt");
                if (oa == null) oa = d.getTimestamp("addedAt");
                if (oa != null) {
                    java.util.Calendar c = java.util.Calendar.getInstance();
                    c.setTime(oa.toDate());
                    int y = c.get(java.util.Calendar.YEAR);
                    int day = c.get(java.util.Calendar.DAY_OF_YEAR);
                    if (y < todayY || (y == todayY && day < todayD)) {
                        String name = d.getString("name");
                        Tasks.await(Repo.items(hid).document(d.getId()).delete());
                        // 2026-12-22 (Midhun): silent — same reason as the
                        // ordered-item cleanup above (no push on day rollover).
                        logEventSilent(hid, "item_deleted", d.getId(), name);
                        removed.add(name == null ? "" : name);
                    }
                }
            }
        } catch (Exception e) {
            // Best effort.
        }
        return removed;
    }

    /** One call for both kinds (shopping ordered + reminders done). */
    public static void cleanupPreviousDay(String hid) {
        deleteOrderedBeforeToday(hid);
        deleteDoneBeforeToday(hid);
    }

    /** events/{id} — the Cloud Function in Phase 3 withholds notify on these. */
    public static void logEvent(String hid, String type, String itemId, String name) {
        try {
            Map<String, Object> e = new HashMap<>();
            e.put("type", type);
            e.put("actorUid", Repo.uid());
            e.put("itemId", itemId);
            if (name != null) e.put("name", name);
            e.put("createdAt", Timestamp.now());
            Tasks.await(Repo.events(hid).document().set(e));
        } catch (Exception ignored) { }
    }

    /**
     * 2026-12-19: same as logEvent but without blocking the caller. Used by the
     * add path so the UI never waits for the audit row — the Cloud Function
     * triggers on the doc create regardless of when the client's await returns.
     * The caller must already be on a background thread (addInternal is).
     */
    public static void logEventAsync(String hid, String type, String itemId, String name) {
        try {
            Map<String, Object> e = new HashMap<>();
            e.put("type", type);
            e.put("actorUid", Repo.uid());
            e.put("itemId", itemId);
            if (name != null) e.put("name", name);
            e.put("createdAt", Timestamp.now());
            Repo.events(hid).document().set(e);   // no Tasks.await — fire and forget
        } catch (Exception ignored) { }
    }

    /**
     * 2026-12-28 (Midhun): the rows the twice-a-day sweep should (re)price.
     *
     * A row is included when it is a pending shopping row that is NOT a recipe
     * ingredient, its name is non-empty, and EITHER it has no price snapshot at
     * all OR its snapshot was not taken in the CURRENT refresh window.
     *
     * "Not taken in this window" = the snapshot's timestamp is NOT inside
     * [windowStartMs, windowEndMs). The boundaries come from
     * PriceSchedule.slotAt(now) — windows are 08:00→16:00 and 16:00→24:00.
     *
     * WHY A RANGE AND NOT "older than the window opened": the first version of
     * this used `pricesAt < opensAtMs` — but the sweep runs INSIDE the window,
     * so a snapshot it had just written was still >= opensAtMs... except when
     * it was written earlier in the SAME window (e.g. 09:00, sweep at 11:00),
     * where 09:00 >= 08:00 made the row look fresh and the 11:00 sweep would
     * skip it. Conversely a row priced at 07:50 is < 08:00 and correctly gets
     * picked up. The RANGE test is unambiguous: only prices stamped inside this
     * window count as done, everything else (older, or clock-skewed future) is
     * stale.
     *
     * Recipe rows are excluded for the same reason they never got prices before:
     * one recipe adds N ingredients and each costs 3 credits.
     *
     * Blocking — call off the UI thread.
     */
    public static java.util.List<Item> staleForPricing(String hid, long windowStartMs, long windowEndMs) {
        java.util.List<Item> out = new java.util.ArrayList<>();
        if (hid == null) return out;
        try {
            QuerySnapshot qs = Tasks.await(Repo.items(hid)
                    .whereEqualTo("kind", "shopping")
                    .whereEqualTo("status", "pending")
                    .get());
            for (DocumentSnapshot d : qs.getDocuments()) {
                Item it = map(d);
                if (it.name == null || it.name.trim().isEmpty()) continue;
                if ("recipe".equals(it.source)) continue;
                if (it.recipeId != null && !it.recipeId.trim().isEmpty()) continue;
                if (it.prices == null || it.prices.isEmpty() || it.pricesAt == null) {
                    out.add(it);                       // never priced
                    continue;
                }
                long at = it.pricesAt.toDate().getTime();
                if (at < windowStartMs || at >= windowEndMs) out.add(it);
            }
        } catch (Exception e) {
            android.util.Log.w("ItemsStore", "staleForPricing failed", e);
        }
        return out;
    }

    /** Read one item (used by the NFC resolve path in Phase 4). */
    public static Item read(String hid, String itemId) {
        try {
            DocumentSnapshot d = Tasks.await(Repo.items(hid).document(itemId).get());
            return d.exists() ? map(d) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Convert a Firestore doc to Item. */
    public static Item map(DocumentSnapshot d) {
        Item it = new Item();
        it.id = d.getId();
        it.kind = d.getString("kind");
        it.name = d.getString("name");
        it.note = d.getString("note");
        it.status = d.getString("status");
        it.addedBy = d.getString("addedBy");
        it.addedByName = d.getString("addedByName");
        it.addedAt = d.getTimestamp("addedAt");
        it.orderedBy = d.getString("orderedBy");
        it.orderedAt = d.getTimestamp("orderedAt");
        it.source = d.getString("source");
        it.nfcTagId = d.getString("nfcTagId");
        it.recipeId = d.getString("recipeId");
        it.recipeName = d.getString("recipeName");
        it.dueAt = d.getTimestamp("dueAt");
        it.notifiedAt = d.getTimestamp("notifiedAt");
        Long so = d.getLong("sortOrder");
        it.sortOrder = so == null ? 0 : so;
        // 2026-12-24 (v1.9.1): shared price snapshot on the item doc.
        Object pr = d.get("prices");
        if (pr instanceof java.util.Map) {
            //noinspection unchecked
            it.prices = (java.util.Map<String, Object>) pr;
        }
        it.pricesAt = d.getTimestamp("pricesAt");
        return it;
    }

    /**
     * Write the SHARED price snapshot onto the item doc (2026-12-24, v1.9.1).
     *
     * Why: the per-device cache meant each phone paid for its own lookup of
     * the same item. Storing the snapshot on the item means the first phone to
     * fetch pays (3 credits) and the other reads it for free — and because
     * both phones already listen to the item docs, the second phone gets the
     * prices pushed without doing anything.
     *
     * Shape: prices = { "BigBasket": {price,mrp,product,quantity,deeplink}, ... }
     *        pricesAt = now (server timestamp would be better, but the app
     *                   compares client-side and both phones' clocks are close;
     *                   Timestamp.now() keeps it simple and offline-safe).
     * Returns true on success. Best-effort: a failed write just means the
     * other phone fetches for itself.
     */
    public static boolean putPrices(String hid, String itemId,
                                    java.util.Map<String, com.midhun.shoppinglist.data.PriceClient.Quote> quotes) {
        if (hid == null || itemId == null || quotes == null || quotes.isEmpty()) return false;
        try {
            java.util.Map<String, Object> out = new HashMap<>();
            for (com.midhun.shoppinglist.data.PriceClient.Quote q : quotes.values()) {
                if (q == null || q.platform == null || q.platform.isEmpty()) continue;
                java.util.Map<String, Object> o = new HashMap<>();
                o.put("price", q.price == null ? "" : q.price);
                o.put("mrp", q.mrp == null ? "" : q.mrp);
                o.put("product", q.product == null ? "" : q.product);
                o.put("quantity", q.quantity == null ? "" : q.quantity);
                o.put("deeplink", q.deeplink == null ? "" : q.deeplink);
                out.put(q.platform, o);
            }
            if (out.isEmpty()) return false;
            java.util.Map<String, Object> m = new HashMap<>();
            m.put("prices", out);
            m.put("pricesAt", Timestamp.now());
            Tasks.await(Repo.items(hid).document(itemId).update(m));
            return true;
        } catch (Exception e) {
            android.util.Log.w("ItemsStore", "putPrices failed for " + itemId, e);
            return false;
        }
    }

    /**
     * Read the shared price snapshot off an Item and turn it back into Quotes.
     *
     * 2026-12-28 (Midhun, twice-a-day): this used to return null when the
     * snapshot was older than 2h, which meant a 4pm price vanished from the
     * screen by 6pm and the overnight gap (16:00 → 08:00) showed NOTHING for
     * eight hours. With the fetch on a fixed twice-daily schedule the
     * snapshot has to STAY VISIBLE until the next sweep replaces it — a price
     * from this morning is still the best answer at 2am. Freshness is now the
     * sweep's job (ItemsStore.staleForPricing), not this getter's.
     *
     * Returns null only when the item has never been priced.
     */
    public static java.util.Map<String, com.midhun.shoppinglist.data.PriceClient.Quote> pricesFrom(Item it) {
        if (it == null || it.prices == null || it.prices.isEmpty() || it.pricesAt == null) return null;
        try {
            java.util.Map<String, com.midhun.shoppinglist.data.PriceClient.Quote> out =
                    new java.util.LinkedHashMap<>();
            for (java.util.Map.Entry<String, Object> e : it.prices.entrySet()) {
                if (!(e.getValue() instanceof java.util.Map)) continue;
                //noinspection unchecked
                java.util.Map<String, Object> p = (java.util.Map<String, Object>) e.getValue();
                com.midhun.shoppinglist.data.PriceClient.Quote q =
                        new com.midhun.shoppinglist.data.PriceClient.Quote();
                q.platform = e.getKey();
                q.price = str(p.get("price"));
                q.mrp = str(p.get("mrp"));
                q.product = str(p.get("product"));
                q.quantity = str(p.get("quantity"));
                q.deeplink = str(p.get("deeplink"));
                q.available = true;
                if (!q.price.isEmpty()) out.put(q.platform, q);
            }
            return out.isEmpty() ? null : out;
        } catch (Exception e) {
            return null;
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /**
     * Try to CLAIM this refresh window for the sweep (2026-12-28, Midhun).
     *
     * "twice a day ... no matter who opens the app" — the API key lives in
     * both phones, so the only way two devices can share one schedule is a
     * marker they both look at. That marker is ONE DOCUMENT PER WINDOW:
     *
     *     households/{hid}/priceSchedule/window/{day}T{window}
     *
     * Claiming = creating that doc. Firestore guarantees a document can only
     * be created once, so there is NO race to lose: the first phone in the
     * window gets true and sweeps; the second gets false (ALREADY_EXISTS) and
     * simply renders whatever the first phone published. No counter, no
     * read-modify-write, nothing that two phones can both win.
     *
     * Returns true if YOU own this window's sweep, false if it was already
     * claimed (by the other phone, or by this app earlier in the same window).
     */
    public static boolean claimWindow(String hid, String windowId) {
        if (hid == null || windowId == null) return false;
        try {
            Boolean ok = Tasks.await(Repo.claimWindowTx(hid, windowId));
            return ok != null && ok;
        } catch (Exception e) {
            android.util.Log.w("ItemsStore", "claimWindow failed", e);
            return false;
        }
    }
    /** Has this window already been claimed (by either phone)? */
    public static boolean windowClaimed(String hid, String windowId) {
        if (hid == null || windowId == null) return true;
        try {
            DocumentSnapshot d = Tasks.await(Repo.priceSchedule(hid)
                    .document(windowId).get());
            return d != null && d.exists();
        } catch (Exception e) {
            return false;           // unknown: let the claim attempt decide
        }
    }
}
