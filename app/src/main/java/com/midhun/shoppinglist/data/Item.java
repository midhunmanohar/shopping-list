package com.midhun.shoppinglist.data;

import com.google.firebase.Timestamp;

/** One row in households/{hid}/items — a shopping item or a reminder. */
public class Item {
    public String id;            // Firestore doc id (null until written)
    public String kind;          // "shopping" | "reminder"
    public String name;
    public String note;
    public String status;        // "pending" | "ordered" | "done"
    public String addedBy;       // uid
    public String addedByName;   // denormalised display name for the row
    public Timestamp addedAt;
    public String orderedBy;
    public Timestamp orderedAt;
    public String source;        // "manual" | "nfc" | "recipe"
    public String nfcTagId;
    // 2026-12-20 (v1.4): recipe rows — grouping key + the visible tag.
    public String recipeId;
    public String recipeName;
    public long sortOrder;
    public Timestamp dueAt;
    public Timestamp notifiedAt;

    // 2026-12-24 (v1.9.1): SHARED price snapshot, stored on the item doc so both
    // phones in the household share one 2-hour lookup. `prices` is a map of
    // platform -> {price, mrp, product, quantity, deeplink}; `pricesAt` is when
    // it was fetched (Firestore Timestamp, server-side comparable). Absent on
    // items that have never been priced (recipe rows, ordered rows).
    public java.util.Map<String, Object> prices;
    public Timestamp pricesAt;

    public boolean isPending() { return "pending".equals(status); }
    public boolean isDone()    { return "done".equals(status) || "ordered".equals(status); }

    public boolean isReminder() { return "reminder".equals(kind); }
}
