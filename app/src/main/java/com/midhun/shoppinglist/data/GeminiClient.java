package com.midhun.shoppinglist.data;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Gemini layer for the shopping list (2026-12-20, v1.4).
 *
 * Two jobs, one HTTP helper:
 *
 *   1. parseRecipe(text)  — dish name OR pasted recipe text → {recipeName,
 *      ingredients[]}. This is the ONLY way recipe ingredient rows are created
 *      (Midhun's rule: no manual ingredient entry).
 *   2. normalise(name)    — canonical item name + alias hints, so the
 *      duplicate gate catches "maggi"/"Maggie" and "curd"/"yogurt".
 *
 * Both use the same key the OpenWA memo bot used (~/hermes/workspace/openwa
 * /.gemini-key). The key is baked into the APK via BuildConfig — see
 * app/build.gradle.kts (geminiApiKey) and keystore-less gradle read. A leaked
 * key is a billing risk on the free tier, not a data leak: the app is
 * sideloaded to two phones.
 *
 * Everything here is best-effort: the caller falls back to local behaviour on
 * null/failure so adding an item never breaks on a network error.
 */
public class GeminiClient {

    private static final String MODEL = "gemini-3.5-flash";
    private static final String ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/" + MODEL +
                    ":generateContent?key=";

    /** Result of a recipe parse. */
    public static class Recipe {
        public String name;
        public String serves;
        public List<Ingredient> ingredients = new ArrayList<>();
        // 2026-12-20 (v1.5): numbered cooking instructions.
        public List<String> steps = new ArrayList<>();
    }

    public static class Ingredient {
        public String name;
        public String qty;
    }

    private static final String RECIPE_PROMPT =
            "You convert shopping input into an Indian recipe (ingredients + method).\n" +
            "Return ONLY JSON: {\"recipeName\": string, \"serves\": string,\n" +
            "\"ingredients\": [{\"name\": string, \"qty\": string}],\n" +
            "\"steps\": [string]}\n" +
            "Rules:\n" +
            "- If the input is a dish name, produce the standard Indian recipe.\n" +
            "- If the input is recipe text, extract its ingredients and steps as written.\n" +
            "- Assume Indian home cooking. Use Indian ingredient names (chana, paneer,\n" +
            "  hing, rava, maida) and household units (g, kg, tbsp, tsp, cups, pieces).\n" +
            "- Keep qty short; omit it (empty string) if unknown.\n" +
            "- steps: 4-10 SHORT numbered instructions in plain English, no numbers in the\n" +
            "  string itself, no prose around them. Household quantities only (no restaurant\n" +
            "  equipment, no deep-fry 1kg oil). If extracting from recipe text, keep the\n" +
            "  author's steps condensed to short sentences.\n" +
            "- serves: e.g. \"2-3\"; empty string if unknown.\n" +
            "- No prose, no markdown, JSON only.\n\n" +
            "INPUT:\n";

    private static final String NORMALISE_PROMPT =
            "You normalise grocery item names for a shopping list.\n" +
            "Return ONLY JSON: {\"name\": string, \"aliases\": [string]} where name is the\n" +
            "canonical spelling/capitalisation for an Indian household list and aliases are\n" +
            "common alternative spellings or names that mean the same item (max 5).\n" +
            "No prose, JSON only.\n\n" +
            "INPUT: ";

    /** Parse a dish name or pasted recipe text. Null on any failure. */
    public static Recipe parseRecipe(String text) {
        String json = call(RECIPE_PROMPT + text);
        if (json == null) return null;
        try {
            JSONObject o = new JSONObject(json);
            Recipe r = new Recipe();
            r.name = o.optString("recipeName", "").trim();
            JSONArray arr = o.optJSONArray("ingredients");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it == null) continue;
                    String n = it.optString("name", "").trim();
                    if (n.isEmpty()) continue;
                    Ingredient ing = new Ingredient();
                    ing.name = n;
                    ing.qty = it.optString("qty", "").trim();
                    r.ingredients.add(ing);
                }
            }
            if (r.name.isEmpty()) r.name = text.trim();
            // 2026-12-20 (v1.5): methods — the numbered cooking steps.
            r.serves = o.optString("serves", "").trim();
            JSONArray st = o.optJSONArray("steps");
            if (st != null) {
                for (int i = 0; i < st.length(); i++) {
                    String s = st.optString(i, "").trim();
                    if (!s.isEmpty()) r.steps.add(s);
                }
            }
            return r.ingredients.isEmpty() ? null : r;
        } catch (Exception e) {
            android.util.Log.w("GeminiClient", "parseRecipe bad JSON", e);
            return null;
        }
    }

    /**
     * Canonical name + alias list, or null on failure.
     * Caller should compare the canonical name AND the aliases against pending
     * items so "curd" finds an existing "yogurt".
     */
    public static String normaliseName(String name) {
        String json = call(NORMALISE_PROMPT + name);
        if (json == null) return null;
        try {
            return new JSONObject(json).optString("name", "").trim();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * One Gemini round-trip. Returns the text of the first candidate, or null.
     * Blocking — call from a background thread.
     */
    private static String call(String prompt) {
        String key = BuildConfig_geminiKey();
        if (key == null || key.trim().isEmpty()) {
            android.util.Log.w("GeminiClient", "no API key configured");
            return null;
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL(ENDPOINT + key.trim());
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(45000);
            conn.setRequestProperty("Content-Type", "application/json");

            StringBuilder req = new StringBuilder();
            req.append("{\"contents\":[{\"parts\":[{\"text\":");
            req.append(JSONObject.quote(prompt));
            req.append("}]}],\"generationConfig\":{\"responseMimeType\":\"application/json\"}}");

            conn.setDoOutput(true);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(req.toString().getBytes(StandardCharsets.UTF_8));
            }

            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            StringBuilder sb = new StringBuilder();
            if (in != null) {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
            }
            if (code >= 400) {
                android.util.Log.w("GeminiClient", "HTTP " + code + ": " + sb);
                return null;
            }
            JSONObject o = new JSONObject(sb.toString());
            JSONArray cands = o.optJSONArray("candidates");
            if (cands == null || cands.length() == 0) return null;
            JSONObject content = cands.getJSONObject(0).optJSONObject("content");
            if (content == null) return null;
            JSONArray parts = content.optJSONArray("parts");
            if (parts == null || parts.length() == 0) return null;
            String txt = parts.getJSONObject(0).optString("text", "");
            return txt.isEmpty() ? null : txt;
        } catch (Exception e) {
            android.util.Log.w("GeminiClient", "call failed", e);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Reads the key from BuildConfig generated by app/build.gradle.kts. */
    private static String BuildConfig_geminiKey() {
        return com.midhun.shoppinglist.BuildConfig.GEMINI_API_KEY;
    }
}
