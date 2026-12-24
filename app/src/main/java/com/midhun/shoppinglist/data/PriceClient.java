package com.midhun.shoppinglist.data;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Live quick-commerce pricing for one item (2026-12-24).
 *
 * Data source: QuickCommerceAPI (api.quickcommerceapi.com) — one key covering
 * BlinkIt, Zepto and BigBasket. We call the GROUP search endpoint:
 *
 *   GET /v1/groupsearch?q=<item>&lat=<lat>&lon=<lon>
 *       &platforms=BlinkIt,Zepto,BigBasket
 *   header: X-API-Key: <key>
 *
 * Cost: 1 credit per platform that answers, so a 3-platform lookup = 3
 * credits. The 100 free signup credits therefore buy ~33 items.
 *
 * Location matters: prices are dark-store specific, so we send Bengaluru
 * (12.88, 77.66 — Midhun's home) rather than the phone's live fix. That is
 * deliberate: a price that flickers with GPS drift would be worse than a
 * stable one, and the household shops from home.
 *
 * Everything is best-effort. Any network/parse failure returns an empty map
 * and the UI simply shows no prices for that row.
 */
public class PriceClient {

    private static final String ENDPOINT =
            "https://api.quickcommerceapi.com/v1/groupsearch";

    /**
     * Home location used for pricing (2026-12-24, Midhun's coordinate).
     * Was the generic Bengaluru centre 12.88/77.66; he supplied his exact
     * lat/lon for pincode 560100 (Electronic City). Prices are dark-store
     * specific, so the exact point matters — measured on "pumpkin": E-City
     * centre (12.8452,77.6602) returns 500g ₹69 while his point returns ₹101.
     * The API requires lat/lon (a bare pincode is HTTP 422), so this is a
     * fixed point rather than a GPS read: stable prices, no permission ask.
     */
    private static final String LAT = "12.880418";
    private static final String LON = "77.658500";

    /** Platform names as the API spells them. Order = display order. */
    public static final String[] PLATFORMS = {"BigBasket", "BlinkIt", "Zepto"};

    private static final String PLATFORM_PARAM = "BigBasket,BlinkIt,Zepto";

    /** One platform's answer for the queried item. */
    public static class Quote {
        public String platform;   // "BigBasket" | "BlinkIt" | "Zepto"
        public String price;      // offer price, e.g. "27"
        public String mrp;        // struck-through MRP, may be null/empty
        public String product;    // matched product name, for debugging
        public String quantity;   // pack size, e.g. "500 ml" (shown in the chip?)
        public String deeplink;   // deep link — phase 2 (tap the price to open)
        public boolean available = true;
    }

    public static String apiKey() {
        return com.midhun.shoppinglist.BuildConfig.QCA_API_KEY;
    }

    /**
     * Look up one item across the three platforms.
     * Returns a map keyed by platform name; empty on any failure.
     */
    public static Map<String, Quote> lookup(String itemName) {
        Map<String, Quote> out = new LinkedHashMap<>();
        String key = apiKey();
        if (key == null || key.trim().isEmpty()) return out;
        if (itemName == null || itemName.trim().isEmpty()) return out;

        HttpURLConnection conn = null;
        try {
            String url = ENDPOINT
                    + "?q=" + URLEncoder.encode(itemName.trim(), "UTF-8")
                    + "&lat=" + LAT + "&lon=" + LON
                    + "&platforms=" + URLEncoder.encode(PLATFORM_PARAM, "UTF-8");
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("X-API-Key", key.trim());
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);

            int code = conn.getResponseCode();
            if (code != 200) return out;   // 401 bad key, 402 out of credits, etc.

            String body = readAll(conn.getInputStream());
            JSONObject root = new JSONObject(body);
            if (!"success".equals(root.optString("status"))) return out;

            JSONObject data = root.optJSONObject("data");
            if (data == null) return out;
            JSONObject results = data.optJSONObject("results");
            if (results == null) return out;

            // ---- selection rule (2026-12-24 v4, his instruction) ----------
            // The item NAME decides the rule:
            //
            //   NO quantity in the name ("milk")  -> CHEAPEST item anywhere:
            //       price the cheapest in-stock match per platform, whatever
            //       brand/size.
            //   Quantity in the name ("milk 500ml")
            //       -> EXACT quantity across all apps: only in-stock matches
            //          whose pack size equals that quantity; cheapest per
            //          platform among those.
            //
            // HISTORY (do not regress):
            //   v1 first-hit-per-platform -> compared mismatched pack sizes.
            //   v2 pack-size vote -> picked the wrong PRODUCT (coriander for
            //      "curry leaves") because size outranked the name.
            //   v3 brand+size match -> same product everywhere, but it never
            //      honoured a QUANTITY the user actually typed.
            //   v4 (this) honours the typed quantity; name relevance still
            //      runs first (relevantFor) so "curry leaves" stays curry
            //      leaves.
            Map<String, JSONArray> relevant = new LinkedHashMap<>();
            for (String p : PLATFORMS) {
                JSONArray arr = results.optJSONArray(p);
                if (arr == null) continue;
                relevant.put(p, relevantFor(itemName, arr));
            }

            String wantedQty = normQty(queryQtyOf(itemName));
            boolean qtyGiven = !wantedQty.isEmpty();

            for (String p : PLATFORMS) {
                JSONArray arr = results.optJSONArray(p);
                if (arr == null || arr.length() == 0) continue;
                JSONArray rel = relevant.get(p);
                if (rel == null) rel = arr;

                JSONObject pick;
                if (qtyGiven) {
                    // Exact size first; if no platform has that exact pack,
                    // fall through to the cheapest relevant item so the row
                    // still shows a price.
                    pick = cheapestWithQty(rel, wantedQty);
                    if (pick == null) pick = cheapestRelevant(rel);
                } else {
                    pick = cheapestRelevant(rel);
                }
                if (pick == null) pick = firstInStock(arr);   // last resort
                if (pick == null) continue;

                out.put(p, toQuote(p, pick));
            }
        } catch (Exception e) {
            // best-effort: no prices is a valid UI state
            return new LinkedHashMap<>();
        } finally {
            if (conn != null) conn.disconnect();
        }

        // ---- Zepto retry (2026-12-24, Midhun) --------------------------------
        // "At times I see Zepto prices are not coming up … if Zepto prices are
        // not fetched, then fetch zepto price only again?"
        //
        // Zepto fails intermittently in the group call (`failed_platforms:
        // ["Zepto"]`, or an empty array). One extra cheap call — 1 credit,
        // single platform — fixes it without re-fetching the other two (which
        // would cost 2 more). Only runs when Zepto is missing, so the normal
        // path still costs exactly 3 credits; worst case 4.
        if (!out.containsKey("Zepto") && out.size() > 0) {
            Quote zepto = lookupSingle("Zepto", itemName);
            if (zepto != null) out.put("Zepto", zepto);
        }
        return out;
    }

    /**
     * One platform only — the Zepto retry path. Same selection rule as
     * lookup() (quantity-aware), costs 1 credit.
     */
    private static Quote lookupSingle(String platform, String itemName) {
        String key = apiKey();
        if (key == null || key.trim().isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            String url = ENDPOINT
                    + "?q=" + URLEncoder.encode(itemName.trim(), "UTF-8")
                    + "&lat=" + LAT + "&lon=" + LON
                    + "&platforms=" + URLEncoder.encode(platform, "UTF-8");
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("X-API-Key", key.trim());
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(20000);

            if (conn.getResponseCode() != 200) return null;
            JSONObject root = new JSONObject(readAll(conn.getInputStream()));
            if (!"success".equals(root.optString("status"))) return null;

            JSONObject data = root.optJSONObject("data");
            if (data == null) return null;
            JSONObject results = data.optJSONObject("results");
            if (results == null) return null;
            JSONArray arr = results.optJSONArray(platform);
            if (arr == null || arr.length() == 0) return null;

            JSONArray rel = relevantFor(itemName, arr);
            String wantedQty = normQty(queryQtyOf(itemName));
            boolean qtyGiven = !wantedQty.isEmpty();

            JSONObject pick;
            if (qtyGiven) {
                pick = cheapestWithQty(rel, wantedQty);
                if (pick == null) pick = cheapestRelevant(rel);
            } else {
                pick = cheapestRelevant(rel);
            }
            if (pick == null) pick = firstInStock(arr);
            if (pick == null) return null;

            return toQuote(platform, pick);
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Build a Quote from a raw product JSONObject. */
    private static Quote toQuote(String platform, JSONObject pick) {
        Quote q = new Quote();
        q.platform = platform;
        q.price = numOrEmpty(pick, "offer_price");
        q.mrp = numOrEmpty(pick, "mrp");
        q.product = pick.optString("name", "");
        q.quantity = pick.optString("quantity", "");
        q.deeplink = bigBasketSlug(pick);
        q.available = true;
        return q;
    }

    /**
     * BigBasket's deeplink needs a SLUG after the product id to land on the
     * product page in the app (measured 2026-12-24):
     *
     *   https://www.bigbasket.com/pd/40050087
     *      -> opens the app but bounces straight back (DeepLinkDispatcher
     *         starts and closes, numActivities=0)
     *   https://www.bigbasket.com/pd/40050087/fresho-pumpkin-green-cut/
     *      -> opens BigBasket's PRODUCT PAGE for that exact SKU
     *
     * The API returns only the bare /pd/<id> form, so append a slug built from
     * the brand + product name ("fresho! Pumpkin Green - Cut" ->
     * "fresho-pumpkin-green-cut"). Verified that a slug WITHOUT the pack-size
     * suffix works as well as the site's fuller one, so this is enough.
     * Other platforms' links are returned unchanged.
     */
    private static String bigBasketSlug(JSONObject pick) {
        String link = pick.optString("deeplink", "");
        if (link == null || link.isEmpty()) return "";
        if (!link.contains("bigbasket.com")) return link;
        String id = pick.optString("id", "");
        if (id.isEmpty() || link.contains("/pd/" + id + "/")) return link;   // already has a slug
        String brand = pick.optString("brand", "");
        String name = pick.optString("name", "");
        String slug = slugify(brand + " " + name);
        if (slug.isEmpty()) return link;
        return "https://www.bigbasket.com/pd/" + id + "/" + slug + "/";
    }

    /** "fresho! Pumpkin Green - Cut" -> "fresho-pumpkin-green-cut". */
    private static String slugify(String s) {
        if (s == null) return "";
        String t = s.toLowerCase(java.util.Locale.US)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return t;
    }

    /**
     * Normalise a brand into a comparison key.
     *
     * Brand strings differ in case and padding across the three apps
     * ("Nandini", "nandini", "Amul ", "Amul"), and some listings put the brand
     * only in the product NAME ("Amul Taaza Homogenised Toned Milk"). So we
     * take the first word of the brand (or of the name when the brand is
     * empty), lowercased — enough to say "these are the same brand" without
     * trying to parse marketing copy.
     */
    static String normBrand(String s) {
        if (s == null) return "";
        String t = s.trim().toLowerCase(java.util.Locale.US);
        if (t.isEmpty()) return "";
        for (String w : t.split("[^a-z0-9]+")) {
            if (!w.isEmpty() && !w.equals("the")) return w;
        }
        return "";
    }

    /**
     * Candidates whose NAME actually relates to what was asked for.
     *
     * Token-overlap relevance on the normalised query: every query token must
     * appear in the product name (so "curry leaves" keeps "Curry Leaves
     * (Karibevina Soppu)" and rejects "Coriander Leaves" / "Bay Leaf"), with
     * a couple of cheap tolerances: plural-ish suffixes and common Indian
     * aliases. Single-token queries are matched as a substring.
     *
     * QUANTITY TOKENS ARE DROPPED FIRST (2026-12-24): a typed "paneer 200g"
     * must NOT require the literal string "200g" inside the product name —
     * it never is. Leaving it in made the filter match nothing, fall back to
     * the whole list, and let "Tofu 200 g" win as the cheapest 200g item.
     * The size is enforced separately, by cheapestWithQty().
     *
     * Returns the original array untouched when nothing matches, so the
     * caller's fallback hits the API's own ranking rather than an empty list.
     */
    static JSONArray relevantFor(String query, JSONArray arr) {
        java.util.List<String> qTok = tokens(query);
        if (qTok.isEmpty()) return arr;
        JSONArray hit = new JSONArray();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String name = (o.optString("name", "") + " " + o.optString("brand", ""))
                    .toLowerCase(java.util.Locale.US);
            boolean all = true;
            for (String t : qTok) {
                if (!name.contains(t) && !name.contains(t + "s")
                        && !name.contains(t.replace("leaves", "leaf"))) {
                    all = false;
                    break;
                }
            }
            if (all) hit.put(o);
        }
        return hit.length() == 0 ? arr : hit;
    }

    /**
     * Lowercase word tokens of a query, dropping filler words and the "&"/punct.
     *
     * QUANTITY tokens are dropped (2026-12-24): "paneer 200g" splits into
     * ["paneer", "200g"], and "200g" never appears in a product name, so
     * keeping it made the relevance filter match nothing at all. The size is
     * enforced separately by cheapestWithQty(). A token counts as a quantity
     * when it is a bare number, or a number followed by a unit ("500ml",
     * "200g", "5kg").
     */
    private static java.util.List<String> tokens(String s) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (s == null) return out;
        for (String t : s.toLowerCase(java.util.Locale.US).split("[^a-z0-9]+")) {
            if (t.isEmpty()) continue;
            if (t.equals("and") || t.equals("the") || t.equals("of")) continue;
            if (t.matches("[0-9]+(\\.[0-9]+)?")) continue;                 // "200"
            if (t.matches("[0-9]+(\\.[0-9]+)?(ml|l|ltr|litre|liter|kg|g|gm|gms)")) continue;
            out.add(t);
        }
        return out;
    }

    /**
     * Normalise a quantity string to a comparable key: "500 ml", "500ml",
     * "500 ML", "500.0 ml" → "500ml"; "1 ltr"/"1 L"/"1 litre" → "1000ml";
     * "1 kg"/"1000 g" → "1000g". Conservative: only rewrites what it is sure
     * about, and returns "" for anything it can't parse (score/discount
     * noise like "2 x 100 g" or "25 g high protein").
     */
    static String normQty(String q) {
        if (q == null) return "";
        String s = q.toLowerCase(java.util.Locale.US).trim().replace(",", "");
        if (s.isEmpty()) return "";
        // reject multi-pack / compound strings we can't compare reliably
        if (s.contains("x") || s.contains("*") || s.contains("+")) return "";

        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([0-9]+(?:\\.[0-9]+)?)\\s*(ml|l|ltr|litre|liter|kg|g|gm|gms)\\b")
                .matcher(s);
        if (!m.find()) return "";
        double n;
        try { n = Double.parseDouble(m.group(1)); } catch (Exception e) { return ""; }
        String unit = m.group(2);
        double ml = 0;
        switch (unit) {
            case "ml": ml = n; break;
            case "l": case "ltr": case "litre": case "liter": ml = n * 1000; break;
            case "kg": ml = n * 1000; break;      // kg treated as g below
            case "g": case "gm": case "gms": ml = n; break;
            default: return "";
        }
        // A mass and a volume can't be compared, so tag the family.
        boolean mass = unit.equals("kg") || unit.equals("g")
                || unit.equals("gm") || unit.equals("gms");
        return (ml == Math.rint(ml) ? String.valueOf((long) ml) : String.valueOf(ml))
                + (mass ? "g" : "ml");
    }

    /** Cheapest in-stock entry whose normalised quantity equals qtyKey. */
    private static JSONObject cheapestWithQty(JSONArray arr, String qtyKey) {
        JSONObject best = null;
        double bestPrice = Double.MAX_VALUE;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("available", true)) continue;
            if (!qtyKey.equals(normQty(o.optString("quantity", "")))) continue;
            double p = num(o, "offer_price");
            if (Double.isNaN(p)) continue;
            if (p < bestPrice) { bestPrice = p; best = o; }
        }
        return best;
    }

    /**
     * Cheapest in-stock entry in the (already name-relevant) array, whatever
     * its brand or pack size. This is the "no quantity given" rule: the user
     * typed just "milk", so any milk will do — show the cheapest.
     */
    private static JSONObject cheapestRelevant(JSONArray arr) {
        JSONObject best = null;
        double bestPrice = Double.MAX_VALUE;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null || !o.optBoolean("available", true)) continue;
            double p = num(o, "offer_price");
            if (Double.isNaN(p)) continue;
            if (p < bestPrice) { bestPrice = p; best = o; }
        }
        return best;
    }

    /**
     * Pull a quantity out of the item NAME, e.g. "milk 500ml" -> "500ml",
     * "atta 5 kg" -> "5 kg", "1L milk" -> "1L". Returns "" when the name
     * carries no quantity, which is what switches the lookup to the
     * "cheapest anywhere" rule.
     *
     * Handles the common typos/separators: "500 ml", "500ml", "1 ltr", "1L",
     * "2 kg", "250g", "1.5 l". Ignores bare numbers with no unit ("2 milk")
     * because those are ambiguous (count vs size).
     */
    static String queryQtyOf(String name) {
        if (name == null) return "";
        String s = name.toLowerCase(java.util.Locale.US);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([0-9]+(?:\\.[0-9]+)?)\\s*(ml|l|ltr|litre|liter|kg|g|gm|gms)\\b")
                .matcher(s);
        if (m.find()) return m.group(0);
        return "";
    }

    /** The API's own best-first in-stock entry. */
    private static JSONObject firstInStock(JSONArray arr) {
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (!o.optBoolean("available", true)) continue;
            return o;
        }
        return null;
    }

    /** Numeric price, accepting the API's mixed str/int/float types. */
    private static double num(JSONObject o, String field) {
        if (o.isNull(field)) return Double.NaN;
        Object raw = o.opt(field);
        if (raw instanceof Number) return ((Number) raw).doubleValue();
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) return Double.NaN;
            try { return Double.parseDouble(s); } catch (NumberFormatException e) { return Double.NaN; }
        }
        return Double.NaN;
    }

    /**
     * Price as a clean display string, or "" when absent.
     *
     * The API is INCONSISTENT about price types across platforms — measured
     * 2026-12-24 on the same query: BigBasket returns STRINGS ("27"),
     * BlinkIt returns INTS (30), Zepto returns FLOATS (27.0). JSONObject
     * .optDouble() returns NaN for a string, which silently dropped the
     * BigBasket chip — so read the field as Object and accept both types.
     */
    private static String numOrEmpty(JSONObject o, String field) {
        double d = num(o, field);
        if (Double.isNaN(d)) return "";
        if (d == Math.rint(d)) return String.valueOf((long) d);
        return String.format(java.util.Locale.US, "%.2f", d);
    }

    /**
     * Remaining API credits for the admin screen (2026-12-24, Midhun).
     *
     * GET /v1/credits is a free, non-billable endpoint (it is NOT a platform
     * lookup — it never costs a credit). Returns the summary block:
     *   {"summary": {"total_available": 2286, "total_used": 314, ...}}
     *
     * Blocking (HttpURLConnection) — call from a worker thread. Returns -1 on
     * any failure so the UI can say "unavailable" rather than show a wrong 0.
     */
    public static int creditsRemaining() {
        JSONObject sum = creditsSummary();
        return sum == null ? -1 : sum.optInt("total_available", -1);
    }

    /** Credits already spent (for the "x of y" subtitle). -1 on failure. */
    public static int creditsUsed() {
        JSONObject sum = creditsSummary();
        return sum == null ? -1 : sum.optInt("total_used", -1);
    }

    /** The summary object of GET /v1/credits, or null on any failure. */
    private static JSONObject creditsSummary() {
        String key = apiKey();
        if (key == null || key.trim().isEmpty()) return null;
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(
                    "https://api.quickcommerceapi.com/v1/credits").openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("X-API-Key", key.trim());
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            if (conn.getResponseCode() != 200) return null;
            return new JSONObject(readAll(conn.getInputStream())).optJSONObject("summary");
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }
}
