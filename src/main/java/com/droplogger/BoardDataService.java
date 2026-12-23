package com.droplogger;

import com.google.gson.*;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Reads clan board data from the clan-platform REST API.
 * Endpoints: {base}/clans/{slug}/{leaderboard,drops,whitelist}, Bearer-authed.
 * Return shapes are kept identical to the legacy version so ClanPanel consumes them unchanged.
 */
@Slf4j
@Singleton
public class BoardDataService
{
    private final OkHttpClient httpClient;
    private final Gson gson;

    @Inject
    public BoardDataService(OkHttpClient httpClient, Gson gson)
    {
        this.httpClient = httpClient.newBuilder()
            .callTimeout(60, TimeUnit.SECONDS)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            // Every URL this plugin calls is the one hardcoded address. A redirect is a URL chosen
            // by the response rather than by us, so following one would take it somewhere that is
            // neither hardcoded nor entered by the user. Declined, here and on every other client.
            .followRedirects(false)
            .followSslRedirects(false)
            .build();
        this.gson = gson;
    }

    /** Live draft state for the Event tab: teams, pool, picks. Null when no draft exists. */
    public JsonObject fetchDraft(String base, String slug, String key) throws IOException
    {
        JsonObject root = get(base, slug, key, "draft", null);
        if (root == null || !root.has("draft") || root.get("draft").isJsonNull())
        {
            return null;
        }
        return root.getAsJsonObject("draft");
    }

    /** GET {base}/clans/{slug}/{path}?query with Bearer auth. Returns parsed object, or null on failure. */
    private JsonObject get(String base, String slug, String key, String path, Map<String, String> query) throws IOException
    {
        if (base == null || base.isEmpty() || slug == null || slug.isEmpty())
        {
            return null;
        }
        HttpUrl parsed = HttpUrl.parse(base);
        if (parsed == null)
        {
            return null;
        }
        HttpUrl.Builder b = parsed.newBuilder().addPathSegment("clans").addPathSegment(slug);
        for (String seg : path.split("/"))
        {
            if (!seg.isEmpty()) b.addPathSegment(seg);
        }
        if (query != null)
        {
            for (Map.Entry<String, String> e : query.entrySet()) b.addQueryParameter(e.getKey(), e.getValue());
        }
        Request request = new Request.Builder().url(b.build())
            .header("Authorization", "Bearer " + (key != null ? key : ""))
            .get().build();
        try (Response response = httpClient.newCall(request).execute())
        {
            if (!response.isSuccessful() || response.body() == null)
            {
                throw new IOException(path + " returned status " + response.code());
            }
            JsonElement el = Html.defang(new JsonParser().parse(response.body().string()));
            return el.isJsonObject() ? el.getAsJsonObject() : null;
        }
    }

    private static String str(JsonObject o, String k)
    {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : "";
    }

    /**
     * Drops leaderboard ranked by points; merges value + drop count per member.
     * period: "monthly" | "yearly" | "all". Keys per row: rank, rsn, points, value, drops.
     */
    public List<Map<String, Object>> fetchLeaderboard(String base, String slug, String key, String period) throws IOException
    {
        String p = "monthly".equals(period) ? "month" : "yearly".equals(period) ? "year" : "all";

        Map<String, double[]> byRsn = new LinkedHashMap<>(); // rsn -> [points, value, drops]
        Map<String, String> typeByRsn = new LinkedHashMap<>(); // rsn -> account type (for the game-mode filter)
        mergeBoard(base, slug, key, "points", p, byRsn, 0, typeByRsn);
        mergeBoard(base, slug, key, "value", p, byRsn, 1, typeByRsn);
        mergeBoard(base, slug, key, "count", p, byRsn, 2, typeByRsn);

        List<Map<String, Object>> players = new ArrayList<>();
        for (Map.Entry<String, double[]> e : byRsn.entrySet())
        {
            Map<String, Object> player = new LinkedHashMap<>();
            player.put("rsn", e.getKey());
            player.put("points", e.getValue()[0]);           // keep decimals; the panel formats to 1dp
            player.put("value", (long) e.getValue()[1]);
            player.put("drops", (int) e.getValue()[2]);
            player.put("accountType", typeByRsn.get(e.getKey())); // null until the API carries it
            players.add(player);
        }
        players.sort((a, b) -> Double.compare(((Number) b.get("points")).doubleValue(), ((Number) a.get("points")).doubleValue()));
        int rank = 1;
        for (Map<String, Object> player : players) player.put("rank", rank++);
        return players;
    }

    /** Format clan points for display: up to 1 decimal, drop a trailing ".0" (68.2 -> "68.2", 68.0 -> "68"). */
    private static String fmtPts(double p)
    {
        return p == Math.rint(p) ? String.valueOf((long) p) : String.format("%.1f", p);
    }

    private void mergeBoard(String base, String slug, String key, String board, String period,
                            Map<String, double[]> byRsn, int idx, Map<String, String> typeByRsn) throws IOException
    {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("board", board);
        q.put("period", period);
        q.put("limit", "100");
        JsonObject root = get(base, slug, key, "/leaderboard", q);
        if (root == null || !root.has("entries")) return;
        for (JsonElement el : root.getAsJsonArray("entries"))
        {
            JsonObject e = el.getAsJsonObject();
            String rsn = str(e, "rsn");
            double v = e.has("value") ? e.get("value").getAsDouble() : 0.0;
            byRsn.computeIfAbsent(rsn, k -> new double[3])[idx] = v;
            if (e.has("accountType") && !e.get("accountType").isJsonNull())
            {
                typeByRsn.putIfAbsent(rsn, e.get("accountType").getAsString());
            }
        }
    }

    /** GET /drops?limit=N → recent drops. Keys: player, item, value, monster, points, timestamp. */
    public List<Map<String, Object>> fetchRecentDrops(String base, String slug, String key, int limit) throws IOException
    {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("limit", String.valueOf(limit));
        return mapDrops(get(base, slug, key, "/drops", q), true);
    }

    /** GET /drops?player=RSN → a player's drops. Keys: item, value, monster, kc, points, timestamp. */
    public List<Map<String, Object>> fetchPlayerDrops(String base, String slug, String key, String rsn) throws IOException
    {
        Map<String, String> q = new LinkedHashMap<>();
        q.put("player", rsn);
        q.put("limit", "100");
        return mapDrops(get(base, slug, key, "/drops", q), false);
    }

    private List<Map<String, Object>> mapDrops(JsonObject root, boolean includePlayer)
    {
        List<Map<String, Object>> drops = new ArrayList<>();
        if (root == null || !root.has("drops")) return drops;
        for (JsonElement el : root.getAsJsonArray("drops"))
        {
            JsonObject d = el.getAsJsonObject();
            Map<String, Object> drop = new LinkedHashMap<>();
            if (includePlayer) drop.put("player", str(d, "rsn"));
            drop.put("item", str(d, "itemName"));
            drop.put("itemId", d.has("itemId") && !d.get("itemId").isJsonNull() ? d.get("itemId").getAsInt() : 0);
            drop.put("value", d.has("value") ? d.get("value").getAsLong() : 0L);
            drop.put("monster", str(d, "monsterName"));
            drop.put("kc", d.has("killCount") && !d.get("killCount").isJsonNull() ? d.get("killCount").getAsInt() : 0);
            drop.put("points", d.has("points") ? d.get("points").getAsDouble() : 0.0);
            drop.put("timestamp", str(d, "createdAt"));
            drops.add(drop);
        }
        return drops;
    }

    /** GET /whitelist → items. Keys: item, source, points, dropRate, kph, category. */
    public List<Map<String, String>> fetchClanWhitelist(String base, String slug, String key) throws IOException
    {
        List<Map<String, String>> items = new ArrayList<>();
        JsonObject root = get(base, slug, key, "/whitelist", null);
        if (root == null || !root.has("whitelist")) return items;
        for (JsonElement el : root.getAsJsonArray("whitelist"))
        {
            JsonObject d = el.getAsJsonObject();
            Map<String, String> item = new LinkedHashMap<>();
            item.put("item", str(d, "itemName"));
            item.put("source", d.has("source") && !d.get("source").isJsonNull() ? d.get("source").getAsString() : "");
            item.put("points", d.has("points") && !d.get("points").isJsonNull() ? fmtPts(d.get("points").getAsDouble()) : "0");
            item.put("dropRate", "");
            item.put("kph", "");
            item.put("category", d.has("category") && !d.get("category").isJsonNull() ? d.get("category").getAsString() : "");
            items.add(item);
        }
        return items;
    }
}
