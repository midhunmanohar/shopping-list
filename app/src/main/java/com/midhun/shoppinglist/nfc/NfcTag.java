package com.midhun.shoppinglist.nfc;

import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.nfc.tech.NdefFormatable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * NFC tag helpers (Phase 4).
 *
 * Design (PLAN.md §7): the tag carries ONLY a private-MIME NDEF marker whose
 * payload is the tag hardware UID hex. The label → item-name mapping lives in
 * Firestore (households/{hid}/tags keyed by uidHex), so re-labelling a tag in
 * the admin screen is instantly effective on both phones — the name is never
 * written onto the tag itself.
 *
 *   record: mimeType = application/vnd.midhun.tagv1, payload = uidHex (UTF-8)
 */
public class NfcTag {

    /** Private MIME type — Android hands this record only to our app. */
    public static final String MIME = "application/vnd.midhun.tagv1";

    /** Tag UID as uppercase hex, no separators (e.g. "04A1B2C3D4E5F6"). */
    public static String uidHex(Tag tag) {
        byte[] id = tag.getId();
        if (id == null) return "";
        StringBuilder sb = new StringBuilder(id.length * 2);
        for (byte b : id) sb.append(String.format(Locale.US, "%02X", b));
        return sb.toString();
    }

    /** NDEF record: private MIME + UID hex payload. */
    public static NdefRecord markerRecord(String uidHex) {
        return NdefRecord.createMime(MIME,
                uidHex.getBytes(StandardCharsets.UTF_8));
    }

    /** NDEF message carrying the single marker record. */
    public static NdefMessage markerMessage(String uidHex) {
        return new NdefMessage(new NdefRecord[]{markerRecord(uidHex)});
    }

    /**
     * Pull the UID hex out of a scanned NDEF message (our MIME record), or
     * null if the message is not ours.
     */
    public static String uidFromMessage(NdefMessage msg) {
        if (msg == null) return null;
        for (NdefRecord r : msg.getRecords()) {
            if (r.getTnf() == NdefRecord.TNF_MIME_MEDIA
                    && MIME.equals(new String(r.getType(), StandardCharsets.UTF_8))) {
                String hex = new String(r.getPayload(), StandardCharsets.UTF_8).trim();
                if (!hex.isEmpty()) return hex.toUpperCase(Locale.US);
            }
        }
        return null;
    }

    /**
     * Write the marker NDEF record to a tag (admin setup path).
     * Works on blank/formatted or already-NDEF tags. Returns null on success
     * or an error message.
     */
    public static String writeMarker(Tag tag, String uidHex) {
        NdefMessage msg = markerMessage(uidHex);

        Ndef ndefTech = Ndef.get(tag);
        if (ndefTech != null) {
            try {
                ndefTech.connect();
                if (!ndefTech.isWritable()) {
                    return "Tag is read-only";
                }
                ndefTech.writeNdefMessage(msg);
                ndefTech.close();
                return null;
            } catch (IOException | android.nfc.FormatException e) {
                return e.getMessage() == null ? "Write failed" : e.getMessage();
            } finally {
                try { ndefTech.close(); } catch (Exception ignored) { }
            }
        }

        // Blank tag that isn't NDEF-formatted yet (NTAG213 fresh out of the box).
        NdefFormatable fmt = NdefFormatable.get(tag);
        if (fmt != null) {
            try {
                fmt.connect();
                fmt.format(msg);
                fmt.close();
                return null;
            } catch (IOException | android.nfc.FormatException e) {
                return e.getMessage() == null ? "Format failed" : e.getMessage();
            } finally {
                try { fmt.close(); } catch (Exception ignored) { }
            }
        }
        return "Tag does not support NDEF";
    }
}
