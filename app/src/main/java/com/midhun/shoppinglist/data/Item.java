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

    public boolean isPending() { return "pending".equals(status); }
    public boolean isDone()    { return "done".equals(status) || "ordered".equals(status); }

    public boolean isReminder() { return "reminder".equals(kind); }
}
