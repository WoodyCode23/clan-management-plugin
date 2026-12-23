package com.droplogger;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Slf4j
@Singleton
public class PlatformApiService
{
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    private final OkHttpClient httpClient;
    /**
     * Separate client for requests carrying a screenshot. A native-resolution PNG can be 16MB, which
     * travels base64 inside JSON at roughly 21MB, and callTimeout caps the WHOLE call: at 30s that
     * body fails on any connection slower than about 6 Mbps up, losing the drop entirely rather than
     * just the picture. Uploads therefore get no call timeout and a long write timeout, so a genuinely
     * stalled connection still dies while a merely slow one is allowed to finish.
     */
    private final OkHttpClient uploadClient;
    private final Gson gson;

    // The logged-in account's immutable RuneLite account hash, set by the plugin on login.
    // Stamped into player-data payloads so the backend keys identity on the account (not the
    // RSN), making history rename-proof. Null until an account is logged in.
    private volatile String accountHash;

    @Inject
    public PlatformApiService(OkHttpClient httpClient, Gson gson)
    {
        this.httpClient = httpClient.newBuilder()
            .callTimeout(30, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            // Every URL this plugin calls is the one hardcoded address. A redirect is a URL chosen
            // by the response rather than by us, so following one would take it somewhere that is
            // neither hardcoded nor entered by the user. Declined, here and on every other client.
            .followRedirects(false)
            .followSslRedirects(false)
            .build();
        // Shares the parent's connection pool and dispatcher; only the timeouts differ.
        this.uploadClient = httpClient.newBuilder()
            .callTimeout(0, TimeUnit.SECONDS)   // 0 = no cap on the overall call
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(300, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build();
        this.gson = gson;
    }

    /** Set (or clear, with null) the current account hash. Called by the plugin on login/logout. */
    public void setAccountHash(String accountHash)
    {
        this.accountHash = accountHash;
    }

    public String getAccountHash()
    {
        return accountHash;
    }

    /** Stamp the current account hash onto a player-data payload when known. */
    private void addAccountHash(JsonObject payload)
    {
        if (accountHash != null && !accountHash.isEmpty())
        {
            payload.addProperty("accountHash", accountHash);
        }
    }

    /**
     * Submit a drop to the platform API.
     */
    public void submitDrop(String baseUrl, String apiKey, String clanSlug, DropEntry drop, String screenshotB64,
                           boolean discordShare, String phrase)
    {
        submitDrop(baseUrl, apiKey, clanSlug, drop, screenshotB64, discordShare, phrase, false, 0, 0);
    }

    public void submitDrop(String baseUrl, String apiKey, String clanSlug, DropEntry drop, String screenshotB64,
                           boolean discordShare, String phrase, boolean fromClog)
    {
        submitDrop(baseUrl, apiKey, clanSlug, drop, screenshotB64, discordShare, phrase, fromClog, 0, 0);
    }

    // fromClog = this "drop" is a collection-log unlock; the server posts it to the feed regardless
    // of its notable-value gate (every clog unlock is worth posting).
    //
    // clogObtained/clogTotal are the game's authoritative varp counts read at the MOMENT of the
    // unlock. They matter because the stored counts on the server are only refreshed when the player
    // opens their collection log, so without these the post would show a stale total that does not
    // include the unlock being announced. Pass 0 when not applicable.
    public void submitDrop(String baseUrl, String apiKey, String clanSlug, DropEntry drop, String screenshotB64,
                           boolean discordShare, String phrase, boolean fromClog,
                           int clogObtained, int clogTotal)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", drop.getPlayerName());
        addAccountHash(payload);
        payload.addProperty("itemName", drop.getItemName());
        if (drop.getItemId() > 0)
        {
            payload.addProperty("itemId", drop.getItemId());
        }
        payload.addProperty("value", drop.getValue());
        payload.addProperty("monsterName", drop.getMonsterName());
        if (drop.getKillCount() > 0)
        {
            payload.addProperty("killCount", drop.getKillCount());
        }
        if (screenshotB64 != null)
        {
            payload.addProperty("screenshot", screenshotB64);
        }
        // Per-player opt-in: only when discordShare is true does the server post this drop to the
        // clan's Discord. phrase is the player's own caption (Dink-style), shown above the embed.
        payload.addProperty("discordShare", discordShare);
        if (discordShare && phrase != null && !phrase.trim().isEmpty())
        {
            payload.addProperty("phrase", phrase.trim());
        }
        if (fromClog) payload.addProperty("fromClog", true);
        if (clogObtained > 0) payload.addProperty("clogObtained", clogObtained);
        if (clogTotal > 0) payload.addProperty("clogTotal", clogTotal);

        postAsync(baseUrl + "/clans/" + clanSlug + "/drops", apiKey, payload, "Platform drop");
    }

    /**
     * Report a death to the platform (Discord-only, opt-in). Called solely when the player enabled
     * "Send screenshots to Discord", so this is always a consented post. The server forwards the
     * screenshot + caption to the clan's deaths webhook; nothing is stored.
     */
    public void submitDeath(String baseUrl, String apiKey, String clanSlug,
                            String rsn, String cause, String screenshotB64, String phrase)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        if (cause != null && !cause.trim().isEmpty())
        {
            payload.addProperty("cause", cause.trim());
        }
        if (screenshotB64 != null)
        {
            payload.addProperty("screenshot", screenshotB64);
        }
        if (phrase != null && !phrase.trim().isEmpty())
        {
            payload.addProperty("phrase", phrase.trim());
        }

        postAsync(baseUrl + "/clans/" + clanSlug + "/deaths", apiKey, payload, "Platform death");
    }

    /**
     * Submit a personal best to the platform API (defaults to "live" source).
     */
    public void submitPb(String baseUrl, String apiKey, String clanSlug,
                         String rsn, String bossKey, int teamSize, int timeMs)
    {
        submitPb(baseUrl, apiKey, clanSlug, rsn, bossKey, teamSize, timeMs, "live", null);
    }

    /**
     * Submit a personal best to the platform API with a specific source.
     * teamMembers = comma-joined roster for team content (null for solo).
     */
    public void submitPb(String baseUrl, String apiKey, String clanSlug,
                         String rsn, String bossKey, int teamSize, int timeMs, String source, String teamMembers)
    {
        submitPb(baseUrl, apiKey, clanSlug, rsn, bossKey, teamSize, timeMs, source, teamMembers, true);
    }

    /**
     * announce=false marks a NATURAL baseline (a completion that was not "(new personal best)")
     * so the server records the time quietly - no activity feed entry, no Discord posts.
     */
    public void submitPb(String baseUrl, String apiKey, String clanSlug,
                         String rsn, String bossKey, int teamSize, int timeMs, String source, String teamMembers,
                         boolean announce)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        payload.addProperty("bossKey", bossKey);
        payload.addProperty("teamSize", teamSize);
        payload.addProperty("timeMs", timeMs);
        payload.addProperty("source", source);
        payload.addProperty("announce", announce);
        if (teamMembers != null && !teamMembers.isEmpty())
        {
            payload.addProperty("teamMembers", teamMembers);
        }

        postAsync(baseUrl + "/clans/" + clanSlug + "/pbs", apiKey, payload, "Platform PB");
    }

    /**
     * Submit a PB synchronously and return its clan placement (1 = new clan record),
     * or 0 on failure / non-live. Call off the client thread (it blocks on the network).
     */
    public int submitPbSync(String baseUrl, String apiKey, String clanSlug,
                            String rsn, String bossKey, int teamSize, int timeMs, String source,
                            String teamMembers, String screenshotB64, boolean announce,
                            boolean discordShare, String phrase)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        payload.addProperty("bossKey", bossKey);
        payload.addProperty("teamSize", teamSize);
        payload.addProperty("timeMs", timeMs);
        payload.addProperty("source", source);
        payload.addProperty("announce", announce);
        if (teamMembers != null && !teamMembers.isEmpty())
        {
            payload.addProperty("teamMembers", teamMembers);
        }
        if (screenshotB64 != null)
        {
            payload.addProperty("screenshot", screenshotB64);
        }
        // Per-player opt-in for the Discord PB evidence post + the local player's caption.
        payload.addProperty("discordShare", discordShare);
        if (discordShare && phrase != null && !phrase.trim().isEmpty())
        {
            payload.addProperty("phrase", phrase.trim());
        }

        Request request = new Request.Builder()
            .url(baseUrl + "/clans/" + clanSlug + "/pbs")
            .header("Authorization", "Bearer " + apiKey)
            .post(RequestBody.create(JSON, gson.toJson(payload)))
            .build();
        try (Response response = httpClient.newCall(request).execute())
        {
            checkAuth(response.code());
            if (!response.isSuccessful() || response.body() == null) return 0;
            JsonObject root = Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
            return root != null && root.has("clanRank") && !root.get("clanRank").isJsonNull()
                ? root.get("clanRank").getAsInt() : 0;
        }
        catch (Exception e)
        {
            log.warn("submitPbSync failed", e);
            return 0;
        }
    }

    /**
     * Fastest clan-verified (live) time in ms for a category + team size, or 0 if none recorded.
     * Used to decide whether a non-personal-best completion is still a new clan PB worth submitting.
     */
    /** Fetch the server-managed rank tree (GET /clans/:slug/ranks) as raw JSON.
     *  Returns null on any failure so the caller falls back to the plugin's bundled default tree. */
    public String fetchRanks(String baseUrl, String apiKey, String clanSlug)
    {
        return fetchRanks(baseUrl, apiKey, clanSlug, null);
    }

    /** Fetch a specific rank-tree variant ("default" or "gim"); null/blank = default. */
    public String fetchRanks(String baseUrl, String apiKey, String clanSlug, String variant)
    {
        try
        {
            HttpUrl base = HttpUrl.parse(baseUrl + "/clans/" + clanSlug + "/ranks");
            if (base == null) return null;
            HttpUrl.Builder ub = base.newBuilder();
            if (variant != null && !variant.isEmpty()) ub.addQueryParameter("variant", variant);
            HttpUrl url = ub.build();
            Request request = new Request.Builder().url(url)
                .header("Authorization", "Bearer " + apiKey).get().build();
            try (Response response = httpClient.newCall(request).execute())
            {
                if (!response.isSuccessful() || response.body() == null) return null;
                return response.body().string();
            }
        }
        catch (Exception ex)
        {
            log.warn("fetchRanks failed", ex);
            return null;
        }
    }

    public int fetchClanBestTimeMs(String baseUrl, String apiKey, String clanSlug, String categoryKey, int teamSize)
    {
        try
        {
            HttpUrl url = HttpUrl.parse(baseUrl + "/clans/" + clanSlug + "/personal-bests/top").newBuilder()
                .addQueryParameter("category", categoryKey)
                .addQueryParameter("teamSize", String.valueOf(teamSize))
                .addQueryParameter("limit", "1")
                .build();
            Request request = new Request.Builder().url(url)
                .header("Authorization", "Bearer " + apiKey).get().build();
            try (Response response = httpClient.newCall(request).execute())
            {
                if (!response.isSuccessful() || response.body() == null) return 0;
                JsonObject root = Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
                if (root == null || !root.has("entries")) return 0;
                JsonArray entries = root.getAsJsonArray("entries");
                if (entries.size() == 0) return 0;
                JsonObject e = entries.get(0).getAsJsonObject();
                return e.has("timeMs") && !e.get("timeMs").isJsonNull() ? e.get("timeMs").getAsInt() : 0;
            }
        }
        catch (Exception ex)
        {
            log.warn("fetchClanBestTimeMs failed", ex);
            return 0;
        }
    }

    /** One Combat Achievement task read from the in-game CA interface. */
    public static class CaTask
    {
        public final String name;
        public final boolean completed;
        public CaTask(String name, boolean completed) { this.name = name; this.completed = completed; }
    }

    /**
     * Bulk-sync the player's Combat Achievement completion state. The server matches each task by
     * name to its catalog (tier/monster/type) and upserts the player's completion per task.
     */
    public void syncCombatAchievements(String baseUrl, String apiKey, String clanSlug,
                                       String rsn, java.util.List<CaTask> tasks)
    {
        syncCombatAchievements(baseUrl, apiKey, clanSlug, rsn, tasks, null);
    }

    public void syncCombatAchievements(String baseUrl, String apiKey, String clanSlug,
                                       String rsn, java.util.List<CaTask> tasks, String screenshotB64)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        JsonArray arr = new JsonArray();
        for (CaTask t : tasks)
        {
            JsonObject o = new JsonObject();
            o.addProperty("name", t.name);
            o.addProperty("completed", t.completed);
            arr.add(o);
        }
        payload.add("tasks", arr);
        // Live single-task completions carry a screenshot for the Discord post; the interface-scan
        // backfill passes null (no live moment). Server attaches it to the CA announcement.
        if (screenshotB64 != null) payload.addProperty("screenshot", screenshotB64);
        postAsync(baseUrl + "/clans/" + clanSlug + "/combat-achievements/bulk", apiKey, payload, "Platform CA sync");
    }

    /** Sync the player's purchased Slayer Rewards unlocks (names read from the shop scan). Replaces the set. */
    public void syncSlayerUnlocks(String baseUrl, String apiKey, String clanSlug, String rsn, java.util.List<String> unlocks)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        JsonArray arr = new JsonArray();
        for (String u : unlocks) arr.add(u);
        payload.add("unlocks", arr);
        postAsync(baseUrl + "/clans/" + clanSlug + "/slayer-unlocks/bulk", apiKey, payload, "Platform slayer-unlocks sync");
    }

    /**
     * Sync this player's Achievement Diary + Quest standing (counts read from the in-game varbits /
     * Quest states). The server stores one summary row per player and shows it on the Achievements
     * page + profile; a newly-earned Quest/Diary Cape posts a milestone to the feed.
     */
    /** One diary region's tier completion, for the profile drill-down. */
    public static class DiaryRegion
    {
        public final String name;
        public final boolean easy, medium, hard, elite;
        public DiaryRegion(String name, boolean easy, boolean medium, boolean hard, boolean elite)
        {
            this.name = name; this.easy = easy; this.medium = medium; this.hard = hard; this.elite = elite;
        }
    }

    public boolean syncAchievementSummary(String baseUrl, String apiKey, String clanSlug, String rsn,
                                       int questPoints, int questsComplete, int questsTotal,
                                       int diaryEasy, int diaryMedium, int diaryHard, int diaryElite,
                                       java.util.List<DiaryRegion> diaries, java.util.List<String> questsMissing,
                                       String accountType)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        // Exact in-game account type (varbit 1777) — the only source that knows GIM flavours.
        if (accountType != null) payload.addProperty("accountType", accountType);
        payload.addProperty("questPoints", questPoints);
        payload.addProperty("questsComplete", questsComplete);
        payload.addProperty("questsTotal", questsTotal);
        payload.addProperty("diaryEasy", diaryEasy);
        payload.addProperty("diaryMedium", diaryMedium);
        payload.addProperty("diaryHard", diaryHard);
        payload.addProperty("diaryElite", diaryElite);
        if (diaries != null && !diaries.isEmpty())
        {
            JsonArray arr = new JsonArray();
            for (DiaryRegion r : diaries)
            {
                JsonObject o = new JsonObject();
                o.addProperty("name", r.name);
                o.addProperty("easy", r.easy);
                o.addProperty("medium", r.medium);
                o.addProperty("hard", r.hard);
                o.addProperty("elite", r.elite);
                arr.add(o);
            }
            payload.add("diaries", arr);
        }
        if (questsMissing != null)
        {
            JsonArray arr = new JsonArray();
            for (String q : questsMissing) arr.add(q);
            payload.add("questsMissing", arr);
        }
        // Synchronous so the caller can gate its chat message on the server actually accepting the
        // sync: a non-roster alt (or any rejection) returns false and is NOT announced as "updated".
        Request request = new Request.Builder()
            .url(baseUrl + "/clans/" + clanSlug + "/achievement-summary")
            .header("Authorization", "Bearer " + apiKey)
            .post(RequestBody.create(JSON, gson.toJson(payload)))
            .build();
        try (Response response = httpClient.newCall(request).execute())
        {
            checkAuth(response.code());
            return response.isSuccessful();
        }
        catch (Exception e)
        {
            log.debug("Achievement summary sync failed", e);
            return false;
        }
    }

    /**
     * Report the texts of the in-game GIM Group side panel. The server keeps only strings that
     * match clan-roster names and auto-creates/extends the reporter's team from them; everything
     * else (labels, world numbers) is discarded server-side.
     */
    public JsonObject reportGimGroup(String baseUrl, String apiKey, String clanSlug, String rsn,
                                     String accountType, java.util.List<String> texts)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        if (accountType != null) payload.addProperty("accountType", accountType);
        JsonArray arr = new JsonArray();
        for (String t : texts) arr.add(t);
        payload.add("texts", arr);
        try
        {
            Request request = new Request.Builder()
                .url(baseUrl + "/clans/" + clanSlug + "/gim-group")
                .header("Authorization", "Bearer " + apiKey)
                .post(RequestBody.create(JSON, gson.toJson(payload)))
                .build();
            try (Response response = httpClient.newCall(request).execute())
            {
                checkAuth(response.code());
                if (!response.isSuccessful() || response.body() == null) return null;
                return Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
            }
        }
        catch (Exception e)
        {
            log.debug("GIM group report failed", e);
            return null;
        }
    }

    /**
     * Claim a clan rank. The plugin evaluates requirements LOCALLY and sends only the result
     * (eligible + what's missing) — never any bank/item data. The server pings staff.
     */
    public void requestRank(String baseUrl, String apiKey, String clanSlug, String rsn,
                            String rankName, boolean eligible, java.util.List<String> missing)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        payload.addProperty("rankName", rankName);
        payload.addProperty("eligible", eligible);
        JsonArray arr = new JsonArray();
        for (String m : missing) arr.add(m);
        payload.add("missing", arr);
        postAsync(baseUrl + "/clans/" + clanSlug + "/rank-request", apiKey, payload, "Rank request");
    }

    /** One catalog task with the viewed player's completion state. */
    public static class CaTaskInfo
    {
        public final String name;
        public final String tier;
        public final String monster;
        public final String type;
        public final int points;
        public final boolean completed;
        public CaTaskInfo(String name, String tier, String monster, String type, int points, boolean completed)
        {
            this.name = name; this.tier = tier; this.monster = monster;
            this.type = type; this.points = points; this.completed = completed;
        }
    }

    /** Per-tier rollup for the viewed player. */
    public static class CaTier
    {
        public final String tier;
        public final int completed;
        public final int total;
        public CaTier(String tier, int completed, int total)
        {
            this.tier = tier; this.completed = completed; this.total = total;
        }
    }

    /** A player's full Combat Achievements view: every task + per-tier and overall rollups. */
    public static class PlayerCa
    {
        public final int completed;
        public final int total;
        public final int pointsEarned;
        public final int pointsTotal;
        public final List<CaTier> tiers;
        public final List<CaTaskInfo> tasks;
        public PlayerCa(int completed, int total, int pointsEarned, int pointsTotal,
                        List<CaTier> tiers, List<CaTaskInfo> tasks)
        {
            this.completed = completed; this.total = total;
            this.pointsEarned = pointsEarned; this.pointsTotal = pointsTotal;
            this.tiers = tiers; this.tasks = tasks;
        }
    }

    /** Fetch a player's Combat Achievements (catalog + their completion), or null on error. */
    public PlayerCa fetchPlayerCa(String baseUrl, String apiKey, String clanSlug, String rsn)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/combat-achievements/" + encodePath(rsn), apiKey);
        if (root == null) return null;

        List<CaTaskInfo> tasks = new ArrayList<>();
        if (root.has("tasks"))
        {
            for (JsonElement el : root.getAsJsonArray("tasks"))
            {
                JsonObject o = el.getAsJsonObject();
                tasks.add(new CaTaskInfo(
                    o.has("name") ? o.get("name").getAsString() : "",
                    o.has("tier") ? o.get("tier").getAsString() : "",
                    o.has("monster") && !o.get("monster").isJsonNull() ? o.get("monster").getAsString() : "",
                    o.has("type") && !o.get("type").isJsonNull() ? o.get("type").getAsString() : "",
                    o.has("points") && !o.get("points").isJsonNull() ? o.get("points").getAsInt() : 0,
                    o.has("completed") && o.get("completed").getAsBoolean()));
            }
        }

        List<CaTier> tiers = new ArrayList<>();
        if (root.has("tiers"))
        {
            for (JsonElement el : root.getAsJsonArray("tiers"))
            {
                JsonObject o = el.getAsJsonObject();
                tiers.add(new CaTier(
                    o.has("tier") ? o.get("tier").getAsString() : "",
                    o.has("completed") && !o.get("completed").isJsonNull() ? o.get("completed").getAsInt() : 0,
                    o.has("total") && !o.get("total").isJsonNull() ? o.get("total").getAsInt() : 0));
            }
        }

        int completed = root.has("completed") && !root.get("completed").isJsonNull() ? root.get("completed").getAsInt() : 0;
        int total = root.has("total") && !root.get("total").isJsonNull() ? root.get("total").getAsInt() : 0;
        int pointsEarned = root.has("pointsEarned") && !root.get("pointsEarned").isJsonNull() ? root.get("pointsEarned").getAsInt() : 0;
        int pointsTotal = root.has("pointsTotal") && !root.get("pointsTotal").isJsonNull() ? root.get("pointsTotal").getAsInt() : 0;
        return new PlayerCa(completed, total, pointsEarned, pointsTotal, tiers, tasks);
    }

    /**
     * Submit a single collection log entry to the platform API.
     */
    public void submitCollectionLogEntry(String baseUrl, String apiKey, String clanSlug,
                                          String rsn, String itemName)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        payload.addProperty("itemName", itemName);

        postAsync(baseUrl + "/clans/" + clanSlug + "/collection-log", apiKey, payload, "Platform clog");
    }

    /**
     * Bulk sync collection log entries to the platform API.
     */
    public void bulkSyncCollectionLog(String baseUrl, String apiKey, String clanSlug,
                                       String rsn, java.util.List<ClogItem> itemList,
                                       int uniqueObtained, int uniqueTotal,
                                       Callback callback)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        // Authoritative game counts (varp 2943/2944) — the X/Y headline the backend stores/serves.
        if (uniqueObtained > 0) payload.addProperty("uniqueObtained", uniqueObtained);
        if (uniqueTotal > 0) payload.addProperty("uniqueTotal", uniqueTotal);

        JsonArray items = new JsonArray();
        for (ClogItem ci : itemList)
        {
            JsonObject item = new JsonObject();
            item.addProperty("itemName", ci.name);
            if (ci.itemId > 0)
            {
                item.addProperty("itemId", ci.itemId);
            }
            if (ci.tab != null)
            {
                item.addProperty("tab", ci.tab);
            }
            if (ci.category != null)
            {
                item.addProperty("category", ci.category);
            }
            if (ci.quantity > 0)
            {
                item.addProperty("quantity", ci.quantity);
            }
            items.add(item);
        }
        payload.add("items", items);

        String url = baseUrl + "/clans/" + clanSlug + "/collection-log/bulk";
        RequestBody body = RequestBody.create(JSON, gson.toJson(payload));
        Request request = new Request.Builder()
            .url(url)
            .header("Authorization", "Bearer " + apiKey)
            .post(body)
            .build();

        httpClient.newCall(request).enqueue(callback);
    }

    /**
     * Sync pre-resolved collection log catalog (all possible items) to the platform API.
     * Item names must be resolved on the client thread before calling this.
     */
    public void syncCatalogResolved(String baseUrl, String apiKey, String clanSlug,
                                     JsonArray catalogItems)
    {
        JsonObject payload = new JsonObject();
        payload.add("items", catalogItems);

        postAsync(baseUrl + "/clans/" + clanSlug + "/collection-log/catalog", apiKey, payload, "Catalog sync");
    }

    /**
     * Submit an achievement to the platform API.
     */
    public void submitAchievement(String baseUrl, String apiKey, String clanSlug,
                                   String rsn, String type, String detail)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        addAccountHash(payload);
        payload.addProperty("type", type);
        payload.addProperty("detail", detail);

        postAsync(baseUrl + "/clans/" + clanSlug + "/achievements", apiKey, payload, "Platform achievement");
    }

    /**
     * Fetch the clan XP leaderboard from the backend (replaces the old direct Wise Old Man
     * call). For an "all" period the value is the player's current total XP; for day/week/
     * month/year it's the XP gained in that window. skill="overall" (or null) ranks by total
     * XP, otherwise by that single skill. Returns WomEntry objects so the panel render is reused
     * (value stored in both experience and gained; the caller picks which to show by period).
     */
    public List<LeaderboardEntry> fetchXpLeaderboard(String baseUrl, String apiKey, String clanSlug,
                                                         String skill, String period, boolean records)
    {
        HttpUrl.Builder ub = HttpUrl.parse(baseUrl + "/clans/" + clanSlug + "/leaderboard").newBuilder()
            .addQueryParameter("board", "xp")
            .addQueryParameter("period", period)
            .addQueryParameter("limit", "20");
        if (records) ub.addQueryParameter("view", "records"); // best-ever window instead of current
        if (skill != null && !skill.isEmpty() && !skill.equals("overall"))
        {
            ub.addQueryParameter("skill", skill);
        }

        Request request = new Request.Builder().url(ub.build())
            .header("Authorization", "Bearer " + apiKey).get().build();
        List<LeaderboardEntry> entries = new ArrayList<>();
        try (Response response = httpClient.newCall(request).execute())
        {
            if (!response.isSuccessful() || response.body() == null) return entries;
            JsonObject root = Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
            if (root == null || !root.has("entries")) return entries;
            for (JsonElement el : root.getAsJsonArray("entries"))
            {
                JsonObject o = el.getAsJsonObject();
                int rank = o.has("rank") ? o.get("rank").getAsInt() : entries.size() + 1;
                String rsn = o.has("rsn") ? o.get("rsn").getAsString() : "";
                long value = o.has("value") && !o.get("value").isJsonNull() ? o.get("value").getAsLong() : 0;
                LeaderboardEntry le = new LeaderboardEntry(rank, rsn, "member", value, 0, value);
                if (o.has("accountType") && !o.get("accountType").isJsonNull()) le.accountType = o.get("accountType").getAsString();
                entries.add(le);
            }
        }
        catch (Exception ex)
        {
            log.warn("fetchXpLeaderboard failed", ex);
        }
        return entries;
    }

    /** Boss-KC clan leaderboard (current standings or gained-over-period), served by our API
     *  from WiseOldMan bulk group data. */
    public List<LeaderboardEntry> fetchKcLeaderboard(String baseUrl, String apiKey, String clanSlug,
                                                     String boss, String period, boolean records)
    {
        HttpUrl.Builder ub = HttpUrl.parse(baseUrl + "/clans/" + clanSlug + "/leaderboard").newBuilder()
            .addQueryParameter("board", "kc")
            .addQueryParameter("period", period)
            .addQueryParameter("limit", "20");
        if (records) ub.addQueryParameter("view", "records"); // best-ever window instead of current
        if (boss != null && !boss.isEmpty()) ub.addQueryParameter("boss", boss);

        Request request = new Request.Builder().url(ub.build())
            .header("Authorization", "Bearer " + apiKey).get().build();
        List<LeaderboardEntry> entries = new ArrayList<>();
        try (Response response = httpClient.newCall(request).execute())
        {
            checkAuth(response.code());
            if (!response.isSuccessful() || response.body() == null) return entries;
            JsonObject root = Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
            if (root == null || !root.has("entries")) return entries;
            for (JsonElement el : root.getAsJsonArray("entries"))
            {
                JsonObject o = el.getAsJsonObject();
                int rank = o.has("rank") ? o.get("rank").getAsInt() : entries.size() + 1;
                String rsn = o.has("rsn") ? o.get("rsn").getAsString() : "";
                long value = o.has("value") && !o.get("value").isJsonNull() ? o.get("value").getAsLong() : 0;
                LeaderboardEntry le = new LeaderboardEntry(rank, rsn, "member", value, 0, value);
                if (o.has("accountType") && !o.get("accountType").isJsonNull()) le.accountType = o.get("accountType").getAsString();
                entries.add(le);
            }
        }
        catch (Exception ex)
        {
            log.warn("fetchKcLeaderboard failed", ex);
        }
        return entries;
    }

    /** A clan activity feed item from the backend (joins, leaves, drops, PBs, clog unlocks). */
    public static class ActivityItem
    {
        public final String type;     // "join" | "leave" | "drop" | "pb" | "clog"
        public final String rsn;
        public final String title;    // item / boss label / "Joined the clan"
        public final String detail;   // "from Zulrah", formatted time, category, rank — may be ""
        public final long value;      // pb: timeMs; drop: gp value; else 0
        public final int itemId;      // drop/clog icon id, -1 if none
        public final String createdAt;

        public ActivityItem(String type, String rsn, String title, String detail, long value, int itemId, String createdAt)
        {
            this.type = type;
            this.rsn = rsn;
            this.title = title;
            this.detail = detail;
            this.value = value;
            this.itemId = itemId;
            this.createdAt = createdAt;
        }
    }

    /**
     * Fetch the clan activity feed from the backend. typeFilter is an optional comma-separated
     * subset (e.g. "drop,pb" or "join,leave"); null/empty returns everything.
     */
    public List<ActivityItem> fetchActivity(String baseUrl, String apiKey, String clanSlug, int limit, String typeFilter)
    {
        HttpUrl.Builder b = HttpUrl.parse(baseUrl + "/clans/" + clanSlug + "/activity").newBuilder()
            .addQueryParameter("limit", String.valueOf(limit));
        if (typeFilter != null && !typeFilter.isEmpty()) b.addQueryParameter("type", typeFilter);
        Request request = new Request.Builder().url(b.build())
            .header("Authorization", "Bearer " + apiKey).get().build();
        List<ActivityItem> out = new ArrayList<>();
        try (Response response = httpClient.newCall(request).execute())
        {
            if (!response.isSuccessful() || response.body() == null) return out;
            JsonObject root = Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
            if (root == null || !root.has("activity")) return out;
            for (JsonElement el : root.getAsJsonArray("activity"))
            {
                JsonObject o = el.getAsJsonObject();
                out.add(new ActivityItem(
                    o.has("type") ? o.get("type").getAsString() : "",
                    o.has("rsn") ? o.get("rsn").getAsString() : "",
                    o.has("title") && !o.get("title").isJsonNull() ? o.get("title").getAsString() : "",
                    o.has("detail") && !o.get("detail").isJsonNull() ? o.get("detail").getAsString() : "",
                    o.has("value") && !o.get("value").isJsonNull() ? o.get("value").getAsLong() : 0,
                    o.has("itemId") && !o.get("itemId").isJsonNull() ? o.get("itemId").getAsInt() : -1,
                    o.has("createdAt") ? o.get("createdAt").getAsString() : ""));
            }
        }
        catch (Exception ex) { log.warn("fetchActivity failed", ex); }
        return out;
    }

    /** Fetch the current active event's leaderboard from the backend (replaces the WOM call). */
    public List<LeaderboardEntry> fetchActiveEventLeaderboard(String baseUrl, String apiKey, String clanSlug)
    {
        Request request = new Request.Builder()
            .url(baseUrl + "/clans/" + clanSlug + "/events/active")
            .header("Authorization", "Bearer " + apiKey).get().build();
        List<LeaderboardEntry> out = new ArrayList<>();
        try (Response response = httpClient.newCall(request).execute())
        {
            if (!response.isSuccessful() || response.body() == null) return out;
            JsonObject root = Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
            if (root == null || !root.has("leaderboard")) return out;
            int rank = 1;
            for (JsonElement el : root.getAsJsonArray("leaderboard"))
            {
                JsonObject o = el.getAsJsonObject();
                String rsn = o.has("rsn") ? o.get("rsn").getAsString() : "";
                long score = o.has("score") && !o.get("score").isJsonNull() ? o.get("score").getAsLong() : 0;
                out.add(new LeaderboardEntry(rank++, rsn, "member", score, 0, score));
            }
        }
        catch (Exception ex) { log.warn("fetchActiveEventLeaderboard failed", ex); }
        return out;
    }

    /**
     * Sync the full clan roster to the platform API. Admin only.
     */
    public void syncRoster(String baseUrl, String apiKey, String clanSlug,
                           java.util.List<String[]> members, String clanName)
    {
        JsonObject payload = new JsonObject();
        if (clanName != null && !clanName.isEmpty())
        {
            payload.addProperty("clanName", clanName);
        }
        JsonArray membersArr = new JsonArray();
        for (String[] member : members)
        {
            JsonObject m = new JsonObject();
            m.addProperty("rsn", member[0]);
            if (member.length > 1 && member[1] != null)
            {
                m.addProperty("rank", member[1]);
            }
            if (member.length > 2 && member[2] != null)
            {
                m.addProperty("joinDate", member[2]);
            }
            membersArr.add(m);
        }
        payload.add("members", membersArr);

        postAsync(baseUrl + "/clans/" + clanSlug + "/roster", apiKey, payload, "Roster sync");
    }

    /**
     * Trigger an immediate stat snapshot for a player.
     */
    public void triggerSnapshot(String baseUrl, String apiKey, String clanSlug, String rsn)
    {
        JsonObject payload = new JsonObject();
        postAsync(baseUrl + "/clans/" + clanSlug + "/players/" + encodePath(rsn) + "/snapshot-trigger",
                  apiKey, payload, "Snapshot trigger");
    }

    /**
     * Fetch all personal bests from the platform API and group by bossKey.
     * Returns a map of bossKey → list of HiscoreEntry, or null on error.
     */
    public Map<String, List<HiscoreEntry>> fetchAllPbs(String baseUrl, String apiKey, String clanSlug, String mode)
    {
        // mode = "clan" (live/clan-verified only) or "all" (each player's best across sources)
        String url = baseUrl + "/clans/" + clanSlug + "/pbs?mode=" + mode;
        JsonObject response = getSync(url, apiKey);
        if (response == null || !response.has("leaderboard")) return null;

        Map<String, List<HiscoreEntry>> result = new java.util.LinkedHashMap<>();
        Map<String, Long> newestByBoss = new HashMap<>(); // bossKey -> newest createdAt (for Recent ordering)
        com.google.gson.JsonArray leaderboard = response.getAsJsonArray("leaderboard");

        // Team content submits one row per member (same time + roster). Collapse those into a
        // single team line so a duo best shows "BlG Woody, BlG Moby" once, not one row each.
        java.util.Set<String> seenTeam = new java.util.HashSet<>();

        for (com.google.gson.JsonElement elem : leaderboard)
        {
            JsonObject pb = elem.getAsJsonObject();
            String bossKey = pb.has("bossKey") ? pb.get("bossKey").getAsString() : "";
            int teamSize = pb.has("teamSize") ? pb.get("teamSize").getAsInt() : 1;
            String rsn = pb.has("rsn") ? pb.get("rsn").getAsString() : "";
            int timeMs = pb.has("timeMs") ? pb.get("timeMs").getAsInt() : 0;
            String teamMembers = pb.has("teamMembers") && !pb.get("teamMembers").isJsonNull()
                ? pb.get("teamMembers").getAsString() : null;

            // For team content, show the full roster (the leaderboard render already lays out
            // multi-name entries when the name contains a comma). Fall back to the single rsn.
            String display = (teamSize > 1 && teamMembers != null && !teamMembers.isEmpty())
                ? teamMembers : rsn;

            if (teamSize > 1)
            {
                String dedupeKey = bossKey + "|" + teamSize + "|" + timeMs + "|" + display;
                if (!seenTeam.add(dedupeKey))
                {
                    continue; // already added this team's time from another member's row
                }
            }

            double timeSeconds = timeMs / 1000.0;
            int totalSec = (int) timeSeconds;
            int min = totalSec / 60;
            double sec = timeSeconds - (min * 60);
            String formattedTime = String.format("%d:%05.2f", min, sec);

            // When the time was set — display date + drives newest-first ordering of the
            // "Recent" overview so fresh times (new bosses) surface at the top.
            long createdMs = 0;
            String dateStr = "";
            if (pb.has("createdAt") && !pb.get("createdAt").isJsonNull())
            {
                try
                {
                    // Accept ISO ("…T…Z") and Postgres ("YYYY-MM-DD HH:MM:SS.ffffff+00") formats.
                    String raw = pb.get("createdAt").getAsString().trim()
                        .replace(' ', 'T').replaceAll("\\+00(:00)?$", "Z");
                    java.time.Instant inst = java.time.OffsetDateTime.parse(
                        raw.endsWith("Z") || raw.contains("+") ? raw : raw + "Z",
                        java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
                    createdMs = inst.toEpochMilli();
                    dateStr = new java.text.SimpleDateFormat("MM/dd").format(new java.util.Date(createdMs));
                }
                catch (Exception ignored) { /* unexpected format — no date shown */ }
            }
            newestByBoss.merge(bossKey, createdMs, Math::max);

            // Use bossKey directly as the category key (matches BossCategory.getKey())
            result.computeIfAbsent(bossKey, k -> new java.util.ArrayList<>())
                .add(new HiscoreEntry(0, timeSeconds, formattedTime, display, dateStr, bossKey, teamSize));
        }

        // Sort each category by time and assign 1-based ranks. HiscoreEntry.rank is final, so
        // rebuild each entry with its position (previously every entry kept rank 0 → showed "#0").
        for (java.util.Map.Entry<String, List<HiscoreEntry>> e : result.entrySet())
        {
            List<HiscoreEntry> entries = e.getValue();
            entries.sort(java.util.Comparator.comparingDouble(HiscoreEntry::getTimeSeconds));
            List<HiscoreEntry> ranked = new java.util.ArrayList<>(entries.size());
            for (int i = 0; i < entries.size(); i++)
            {
                HiscoreEntry h = entries.get(i);
                ranked.add(new HiscoreEntry(i + 1, h.getTimeSeconds(), h.getFormattedTime(),
                    h.getRsns(), h.getDate(), h.getCategoryKey(), h.getPartySize()));
            }
            e.setValue(ranked);
        }

        // Order categories by their newest time (desc) so the "Recent" overview shows what the
        // clan just set — a brand-new boss's first times land at the top instead of alphabetically.
        Map<String, List<HiscoreEntry>> ordered = new java.util.LinkedHashMap<>();
        result.entrySet().stream()
            .sorted((a, b) -> Long.compare(
                newestByBoss.getOrDefault(b.getKey(), 0L), newestByBoss.getOrDefault(a.getKey(), 0L)))
            .forEach(e -> ordered.put(e.getKey(), e.getValue()));
        return ordered;
    }

    /**
     * Synchronous GET — returns parsed JSON or null on error.
     */
    // Fired whenever the server rejects our key (401/403) so the plugin can WARN the member —
    // otherwise a bad/mispasted key silently drops every submission while the UI looks fine.
    private volatile Runnable onAuthFailure;
    public void setOnAuthFailure(Runnable cb) { this.onAuthFailure = cb; }

    private void checkAuth(int statusCode)
    {
        // Only 401 (unauthenticated) means the API key is bad. A 403 is a VALID key that is simply
        // forbidden from this action — e.g. submitting a team-mate who is not on the clan roster, or
        // playing a non-clan alt — which must NOT surface as "your key was rejected".
        if (statusCode == 401 && onAuthFailure != null)
        {
            onAuthFailure.run();
        }
    }

    public JsonObject getSync(String url, String apiKey)
    {
        Request request = new Request.Builder()
            .url(url)
            .header("Authorization", "Bearer " + apiKey)
            .get()
            .build();

        try (Response response = httpClient.newCall(request).execute())
        {
            checkAuth(response.code());
            if (!response.isSuccessful() || response.body() == null) return null;
            return Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
        }
        catch (Exception e)
        {
            log.debug("GET {} failed: {}", url, e.getMessage());
            return null;
        }
    }

    /** A clan announcement from the backend. */
    public static class Announcement
    {
        public final String id;
        public final String message;
        public final String author;
        public final boolean pinned;

        public Announcement(String id, String message, String author, boolean pinned)
        {
            this.id = id;
            this.message = message;
            this.author = author;
            this.pinned = pinned;
        }
    }

    /** Fetch the clan's announcements (public list, pinned first). */
    public List<Announcement> fetchAnnouncements(String baseUrl, String apiKey, String clanSlug)
    {
        List<Announcement> out = new ArrayList<>();
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/announcements", apiKey);
        if (root == null || !root.has("announcements")) return out;
        for (JsonElement el : root.getAsJsonArray("announcements"))
        {
            JsonObject o = el.getAsJsonObject();
            out.add(new Announcement(
                o.has("id") ? o.get("id").getAsString() : "",
                o.has("message") && !o.get("message").isJsonNull() ? o.get("message").getAsString() : "",
                o.has("author") && !o.get("author").isJsonNull() ? o.get("author").getAsString() : null,
                o.has("pinned") && o.get("pinned").getAsBoolean()));
        }
        return out;
    }

    /** A clan roster member (for the in-panel member browser). */
    public static class RosterMember
    {
        public final String rsn;
        public final String rank;       // in-game CC title (Senator, Xerician…)
        public final String ladderRank; // Discord-derived ladder rank id (heart_3, maxed…) — null if unlinked
        public final String accountType; // regular | ironman | hardcore | ultimate | gim | hcgim | unranked_gim
        public final boolean isNew;     // inside the clan's new-member window -> show the leaf. Decided
                                        // by the server so the panel, website and feed agree on the day.
        public RosterMember(String rsn, String rank, String ladderRank, String accountType, boolean isNew)
        { this.rsn = rsn; this.rank = rank; this.ladderRank = ladderRank; this.accountType = accountType; this.isNew = isNew; }
    }

    /** Fetch the clan roster (names + ranks) for the Members tab. */
    public List<RosterMember> fetchRoster(String baseUrl, String apiKey, String clanSlug)
    {
        List<RosterMember> out = new ArrayList<>();
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/roster", apiKey);
        if (root == null || !root.has("roster")) return out;
        for (JsonElement el : root.getAsJsonArray("roster"))
        {
            JsonObject o = el.getAsJsonObject();
            out.add(new RosterMember(
                o.has("rsn") ? o.get("rsn").getAsString() : "",
                o.has("rank") && !o.get("rank").isJsonNull() ? o.get("rank").getAsString() : null,
                o.has("ladderRank") && !o.get("ladderRank").isJsonNull() ? o.get("ladderRank").getAsString() : null,
                o.has("accountType") && !o.get("accountType").isJsonNull() ? o.get("accountType").getAsString() : null,
                // Absent on older servers: no field simply means no leaf, never a parse failure.
                o.has("isNew") && !o.get("isNew").isJsonNull() && o.get("isNew").getAsBoolean()));
        }
        return out;
    }

    // ── Teams (GIM / shared profiles) ──
    public static class TeamMemberBrief
    {
        public final String rsn;
        public final String accountType;
        public TeamMemberBrief(String rsn, String accountType) { this.rsn = rsn; this.accountType = accountType; }
    }

    public static class TeamSummary
    {
        public final String name, slug, kind;
        public final List<TeamMemberBrief> members;
        public TeamSummary(String name, String slug, String kind, List<TeamMemberBrief> members)
        { this.name = name; this.slug = slug; this.kind = kind; this.members = members; }
    }

    public static class TeamProfileMember
    {
        public final String rsn, accountType;
        public final long exp;
        public final Double ehb;
        public final int clogObtained, clogTotal;
        public TeamProfileMember(String rsn, String accountType, long exp, Double ehb, int clogObtained, int clogTotal)
        { this.rsn = rsn; this.accountType = accountType; this.exp = exp; this.ehb = ehb; this.clogObtained = clogObtained; this.clogTotal = clogTotal; }
    }

    public static class TeamPb
    {
        public final String bossKey, holder;
        public final int teamSize, timeMs;
        public TeamPb(String bossKey, int teamSize, int timeMs, String holder)
        { this.bossKey = bossKey; this.teamSize = teamSize; this.timeMs = timeMs; this.holder = holder; }
    }

    public static class TeamDrop
    {
        public final String rsn, itemName, monsterName;
        public final int itemId;
        public final long value;
        public TeamDrop(String rsn, String itemName, int itemId, long value, String monsterName)
        { this.rsn = rsn; this.itemName = itemName; this.itemId = itemId; this.value = value; this.monsterName = monsterName; }
    }

    public static class TeamProfile
    {
        public final String name, slug, kind;
        public final long totalExp;
        public final double totalEhb;
        public final int clogUnion;
        public final List<TeamProfileMember> members;
        public final List<TeamDrop> recentDrops;
        public final List<TeamPb> pbs;
        public TeamProfile(String name, String slug, String kind, long totalExp, double totalEhb, int clogUnion,
                           List<TeamProfileMember> members, List<TeamDrop> recentDrops, List<TeamPb> pbs)
        { this.name = name; this.slug = slug; this.kind = kind; this.totalExp = totalExp; this.totalEhb = totalEhb;
          this.clogUnion = clogUnion; this.members = members; this.recentDrops = recentDrops; this.pbs = pbs; }
    }

    /** All teams (name + kind + member briefs) for the Members list. Never throws. */
    public List<TeamSummary> fetchTeams(String baseUrl, String apiKey, String clanSlug)
    {
        List<TeamSummary> out = new ArrayList<>();
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/teams", apiKey);
        if (root == null || !root.has("teams")) return out;
        for (JsonElement el : root.getAsJsonArray("teams"))
        {
            JsonObject o = el.getAsJsonObject();
            List<TeamMemberBrief> members = new ArrayList<>();
            if (o.has("members") && o.get("members").isJsonArray())
            {
                for (JsonElement me : o.getAsJsonArray("members"))
                {
                    JsonObject m = me.getAsJsonObject();
                    members.add(new TeamMemberBrief(
                        m.has("rsn") ? m.get("rsn").getAsString() : "",
                        m.has("accountType") && !m.get("accountType").isJsonNull() ? m.get("accountType").getAsString() : null));
                }
            }
            out.add(new TeamSummary(
                o.has("name") ? o.get("name").getAsString() : "",
                o.has("slug") ? o.get("slug").getAsString() : "",
                o.has("kind") ? o.get("kind").getAsString() : "gim",
                members));
        }
        return out;
    }

    /** One team's aggregated shared profile. Null on failure / unknown team. */
    public TeamProfile fetchTeamProfile(String baseUrl, String apiKey, String clanSlug, String teamSlug)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/teams/" + encodePath(teamSlug), apiKey);
        if (root == null || !root.has("team") || root.get("team").isJsonNull()) return null;
        JsonObject t = root.getAsJsonObject("team");

        List<TeamProfileMember> members = new ArrayList<>();
        if (root.has("members") && root.get("members").isJsonArray())
        {
            for (JsonElement el : root.getAsJsonArray("members"))
            {
                JsonObject m = el.getAsJsonObject();
                members.add(new TeamProfileMember(
                    m.has("rsn") ? m.get("rsn").getAsString() : "",
                    m.has("accountType") && !m.get("accountType").isJsonNull() ? m.get("accountType").getAsString() : null,
                    m.has("exp") && !m.get("exp").isJsonNull() ? m.get("exp").getAsLong() : 0,
                    m.has("ehb") && !m.get("ehb").isJsonNull() ? m.get("ehb").getAsDouble() : null,
                    m.has("clogObtained") && !m.get("clogObtained").isJsonNull() ? m.get("clogObtained").getAsInt() : 0,
                    m.has("clogTotal") && !m.get("clogTotal").isJsonNull() ? m.get("clogTotal").getAsInt() : 0));
            }
        }
        List<TeamDrop> drops = new ArrayList<>();
        if (root.has("recentDrops") && root.get("recentDrops").isJsonArray())
        {
            for (JsonElement el : root.getAsJsonArray("recentDrops"))
            {
                JsonObject d = el.getAsJsonObject();
                drops.add(new TeamDrop(
                    d.has("rsn") ? d.get("rsn").getAsString() : "",
                    d.has("itemName") ? d.get("itemName").getAsString() : "",
                    d.has("itemId") && !d.get("itemId").isJsonNull() ? d.get("itemId").getAsInt() : 0,
                    d.has("value") && !d.get("value").isJsonNull() ? d.get("value").getAsLong() : 0,
                    d.has("monsterName") && !d.get("monsterName").isJsonNull() ? d.get("monsterName").getAsString() : ""));
            }
        }
        List<TeamPb> pbs = new ArrayList<>();
        if (root.has("pbs") && root.get("pbs").isJsonArray())
        {
            for (JsonElement el : root.getAsJsonArray("pbs"))
            {
                JsonObject p = el.getAsJsonObject();
                pbs.add(new TeamPb(
                    p.has("bossKey") ? p.get("bossKey").getAsString() : "",
                    p.has("teamSize") && !p.get("teamSize").isJsonNull() ? p.get("teamSize").getAsInt() : 1,
                    p.has("timeMs") && !p.get("timeMs").isJsonNull() ? p.get("timeMs").getAsInt() : 0,
                    p.has("rsn") ? p.get("rsn").getAsString() : ""));
            }
        }
        JsonObject totals = root.has("totals") && root.get("totals").isJsonObject() ? root.getAsJsonObject("totals") : null;
        long totalExp = totals != null && totals.has("totalExp") && !totals.get("totalExp").isJsonNull() ? totals.get("totalExp").getAsLong() : 0;
        double totalEhb = totals != null && totals.has("totalEhb") && !totals.get("totalEhb").isJsonNull() ? totals.get("totalEhb").getAsDouble() : 0;
        int clogUnion = totals != null && totals.has("clogUnion") && !totals.get("clogUnion").isJsonNull() ? totals.get("clogUnion").getAsInt() : 0;

        return new TeamProfile(
            t.has("name") ? t.get("name").getAsString() : "",
            t.has("slug") ? t.get("slug").getAsString() : teamSlug,
            t.has("kind") ? t.get("kind").getAsString() : "gim",
            totalExp, totalEhb, clogUnion, members, drops, pbs);
    }

    public static class RankMode
    {
        public final String mode;                    // "default" | "clog_only" | "admin_set"
        public final String assignedRank;            // set only for admin_set
        public final java.util.List<String> heldRanks; // ranks held via Discord (current + everything below)
        public RankMode(String mode, String assignedRank, java.util.List<String> heldRanks)
        { this.mode = mode; this.assignedRank = assignedRank; this.heldRanks = heldRanks; }
    }

    /** How a member's ranks should be evaluated + which ranks they already hold via their Discord rank. */
    public RankMode fetchRankMode(String baseUrl, String apiKey, String clanSlug, String rsn)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/rank-mode/" + encodePath(rsn), apiKey);
        if (root == null) return new RankMode("default", null, new ArrayList<>());
        String mode = root.has("mode") && !root.get("mode").isJsonNull() ? root.get("mode").getAsString() : "default";
        String assigned = root.has("assignedRank") && !root.get("assignedRank").isJsonNull()
            ? root.get("assignedRank").getAsString() : null;
        java.util.List<String> held = new ArrayList<>();
        if (root.has("heldRanks") && root.get("heldRanks").isJsonArray())
        {
            for (JsonElement el : root.getAsJsonArray("heldRanks")) held.add(el.getAsString());
        }
        return new RankMode(mode, assigned, held);
    }

    /** Boss kill counts (WiseOldMan, via our server) keyed by WOM metric name → KC. Public hiscore data. */
    public Map<String, Integer> fetchPlayerKc(String baseUrl, String apiKey, String clanSlug, String rsn)
    {
        Map<String, Integer> out = new HashMap<>();
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/player-kc/" + encodePath(rsn), apiKey);
        if (root == null || !root.has("bosses")) return out;
        JsonObject b = root.getAsJsonObject("bosses");
        for (Map.Entry<String, JsonElement> e : b.entrySet())
        {
            try { out.put(e.getKey().toLowerCase(), e.getValue().getAsInt()); }
            catch (Exception ignored) { /* skip non-numeric */ }
        }
        return out;
    }

    /** One collection-log slot + whether the viewed player owns it (and how many they've logged). */
    public static class ClogCatalogItem
    {
        public final int itemId;
        public final String name;
        public final String tab;
        public final String category;
        public final boolean owned;
        public final int quantity; // obtained count from the collection log (0 if not owned)
        public ClogCatalogItem(int itemId, String name, String tab, String category, boolean owned, int quantity)
        {
            this.itemId = itemId; this.name = name; this.tab = tab; this.category = category;
            this.owned = owned; this.quantity = quantity;
        }
    }

    /** A player's full collection log: headline X/Y + every slot with owned status. */
    public static class PlayerClog
    {
        public final int obtained;
        public final int total;
        public final List<ClogCatalogItem> items;
        public PlayerClog(int obtained, int total, List<ClogCatalogItem> items)
        {
            this.obtained = obtained; this.total = total; this.items = items;
        }
    }

    /** Fetch any clan member's collection log (catalog + owned status) for the Members tab. */
    public PlayerClog fetchPlayerClog(String baseUrl, String apiKey, String clanSlug, String rsn)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/collection-log/" + encodePath(rsn), apiKey);
        if (root == null) return null;

        // itemId -> obtained quantity (owned = present in the map)
        Map<Integer, Integer> owned = new HashMap<>();
        if (root.has("entries"))
        {
            for (JsonElement el : root.getAsJsonArray("entries"))
            {
                JsonObject o = el.getAsJsonObject();
                if (o.has("itemId") && !o.get("itemId").isJsonNull())
                {
                    int qty = o.has("quantity") && !o.get("quantity").isJsonNull() ? o.get("quantity").getAsInt() : 1;
                    owned.put(o.get("itemId").getAsInt(), Math.max(qty, 1));
                }
            }
        }

        List<ClogCatalogItem> items = new ArrayList<>();
        if (root.has("catalog"))
        {
            for (JsonElement el : root.getAsJsonArray("catalog"))
            {
                JsonObject o = el.getAsJsonObject();
                int itemId = o.has("itemId") ? o.get("itemId").getAsInt() : -1;
                Integer qty = owned.get(itemId);
                items.add(new ClogCatalogItem(
                    itemId,
                    o.has("itemName") && !o.get("itemName").isJsonNull() ? o.get("itemName").getAsString() : "",
                    o.has("tab") && !o.get("tab").isJsonNull() ? o.get("tab").getAsString() : "Other",
                    o.has("category") && !o.get("category").isJsonNull() ? o.get("category").getAsString() : "Other",
                    qty != null,
                    qty != null ? qty : 0));
            }
        }

        int obtained = root.has("obtained") && !root.get("obtained").isJsonNull() ? root.get("obtained").getAsInt() : owned.size();
        int total = root.has("totalSlots") && !root.get("totalSlots").isJsonNull() ? root.get("totalSlots").getAsInt() : items.size();
        return new PlayerClog(obtained, total, items);
    }

    /** One clog-race event's metadata. */
    public static class ClogRaceEvent
    {
        public final String id;
        public final String name;
        public final String status;
        public final String startTime;
        public final String endTime;
        public final String winnerTeamId;
        public final String winCondition; // most_slots | most_drops | first_to_complete (null defaults to most_slots)
        public final String hostUsername;  // resolved host display name, null when no host set
        public ClogRaceEvent(String id, String name, String status, String startTime, String endTime, String winnerTeamId,
                             String winCondition, String hostUsername)
        {
            this.id = id; this.name = name; this.status = status;
            this.startTime = startTime; this.endTime = endTime; this.winnerTeamId = winnerTeamId;
            this.winCondition = winCondition; this.hostUsername = hostUsername;
        }
    }

    /** One board slot (target collection-log item) in the current clog race. */
    public static class ClogRaceBoardItem
    {
        public final String id;
        public final String itemName;
        public final int itemId;
        public final String source;
        public final String tab;
        public final boolean isHardMode;
        public final int sortOrder;
        public ClogRaceBoardItem(String id, String itemName, int itemId, String source, String tab, boolean isHardMode, int sortOrder)
        {
            this.id = id; this.itemName = itemName; this.itemId = itemId;
            this.source = source; this.tab = tab; this.isHardMode = isHardMode; this.sortOrder = sortOrder;
        }
    }

    /** One competing team in the clog race. */
    public static class ClogRaceTeam
    {
        public final String teamId;
        public final String name;
        public final String color;          // #RRGGBB (or a legacy name); null on older servers
        public final List<String> members;  // captains + picks for THIS event; empty on older servers
        public ClogRaceTeam(String teamId, String name, String color, List<String> members)
        { this.teamId = teamId; this.name = name; this.color = color; this.members = members; }
    }

    /** One board-item fill: a team obtaining a target item. */
    public static class ClogRaceFill
    {
        public final String teamId;
        public final String boardItemId;
        public final String filledByRsn;
        public final String method;
        public final String filledAt;
        public ClogRaceFill(String teamId, String boardItemId, String filledByRsn, String method, String filledAt)
        {
            this.teamId = teamId; this.boardItemId = boardItemId;
            this.filledByRsn = filledByRsn; this.method = method; this.filledAt = filledAt;
        }
    }

    /** One team's standing (fill count) in the clog race. */
    public static class ClogRaceStanding
    {
        public final String teamId;
        public final String name;
        public final int count;
        public final int drops; // total drops (sum of dropCount); the metric for the most_drops win condition
        public final String reachedAt;
        public ClogRaceStanding(String teamId, String name, int count, int drops, String reachedAt)
        {
            this.teamId = teamId; this.name = name; this.count = count; this.drops = drops; this.reachedAt = reachedAt;
        }
    }

    /** One member's fills-contributed count for a team (the board slots they were first to fill). */
    public static class ClogRaceContribution
    {
        public final String teamId;
        public final String rsn;
        public final int fills;
        public ClogRaceContribution(String teamId, String rsn, int fills)
        {
            this.teamId = teamId; this.rsn = rsn; this.fills = fills;
        }
    }

    /** The full current clog-race snapshot (event + board + teams + fills + standings + contributions) for the Events tab. */
    public static class ClogRace
    {
        public final ClogRaceEvent event;
        public final List<ClogRaceBoardItem> board;
        public final List<ClogRaceTeam> teams;
        public final List<ClogRaceFill> fills;
        public final List<ClogRaceStanding> standings;
        public final List<ClogRaceContribution> contributions;
        public ClogRace(ClogRaceEvent event, List<ClogRaceBoardItem> board, List<ClogRaceTeam> teams,
                         List<ClogRaceFill> fills, List<ClogRaceStanding> standings, List<ClogRaceContribution> contributions)
        {
            this.event = event; this.board = board; this.teams = teams;
            this.fills = fills; this.standings = standings; this.contributions = contributions;
        }
    }

    /**
     * Fetch the clan's current clog race (event + board + teams + fills + standings) for the
     * read-only Raid Race tab. Returns null when there is no current event (404) or on any
     * request/parse failure.
     */
    public ClogRace fetchClogRace(String baseUrl, String apiKey, String clanSlug)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/clog-events/current", apiKey);
        if (root == null) return null;

        try
        {
            ClogRaceEvent event = null;
            if (root.has("event") && root.get("event").isJsonObject())
            {
                JsonObject e = root.getAsJsonObject("event");
                String hostUsername = null;
                if (e.has("host") && e.get("host").isJsonObject())
                {
                    JsonObject h = e.getAsJsonObject("host");
                    if (h.has("username") && !h.get("username").isJsonNull()) hostUsername = h.get("username").getAsString();
                }
                event = new ClogRaceEvent(
                    e.has("id") && !e.get("id").isJsonNull() ? e.get("id").getAsString() : null,
                    e.has("name") && !e.get("name").isJsonNull() ? e.get("name").getAsString() : "",
                    e.has("status") && !e.get("status").isJsonNull() ? e.get("status").getAsString() : null,
                    e.has("startTime") && !e.get("startTime").isJsonNull() ? e.get("startTime").getAsString() : null,
                    e.has("endTime") && !e.get("endTime").isJsonNull() ? e.get("endTime").getAsString() : null,
                    e.has("winnerTeamId") && !e.get("winnerTeamId").isJsonNull() ? e.get("winnerTeamId").getAsString() : null,
                    e.has("winCondition") && !e.get("winCondition").isJsonNull() ? e.get("winCondition").getAsString() : null,
                    hostUsername);
            }

            List<ClogRaceBoardItem> board = new ArrayList<>();
            if (root.has("board") && root.get("board").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("board"))
                {
                    JsonObject o = el.getAsJsonObject();
                    board.add(new ClogRaceBoardItem(
                        o.has("id") && !o.get("id").isJsonNull() ? o.get("id").getAsString() : null,
                        o.has("itemName") && !o.get("itemName").isJsonNull() ? o.get("itemName").getAsString() : "",
                        o.has("itemId") && !o.get("itemId").isJsonNull() ? o.get("itemId").getAsInt() : 0,
                        o.has("source") && !o.get("source").isJsonNull() ? o.get("source").getAsString() : null,
                        o.has("tab") && !o.get("tab").isJsonNull() ? o.get("tab").getAsString() : null,
                        o.has("isHardMode") && !o.get("isHardMode").isJsonNull() && o.get("isHardMode").getAsBoolean(),
                        o.has("sortOrder") && !o.get("sortOrder").isJsonNull() ? o.get("sortOrder").getAsInt() : 0));
                }
            }

            List<ClogRaceTeam> teams = new ArrayList<>();
            if (root.has("teams") && root.get("teams").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("teams"))
                {
                    JsonObject o = el.getAsJsonObject();
                    List<String> members = new ArrayList<>();
                    if (o.has("members") && o.get("members").isJsonArray())
                        for (JsonElement m : o.getAsJsonArray("members")) members.add(m.getAsString());
                    teams.add(new ClogRaceTeam(
                        o.has("teamId") && !o.get("teamId").isJsonNull() ? o.get("teamId").getAsString() : null,
                        o.has("name") && !o.get("name").isJsonNull() ? o.get("name").getAsString() : "",
                        o.has("color") && !o.get("color").isJsonNull() ? o.get("color").getAsString() : null,
                        members));
                }
            }

            List<ClogRaceFill> fills = new ArrayList<>();
            if (root.has("fills") && root.get("fills").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("fills"))
                {
                    JsonObject o = el.getAsJsonObject();
                    fills.add(new ClogRaceFill(
                        o.has("teamId") && !o.get("teamId").isJsonNull() ? o.get("teamId").getAsString() : null,
                        o.has("boardItemId") && !o.get("boardItemId").isJsonNull() ? o.get("boardItemId").getAsString() : null,
                        o.has("filledByRsn") && !o.get("filledByRsn").isJsonNull() ? o.get("filledByRsn").getAsString() : null,
                        o.has("method") && !o.get("method").isJsonNull() ? o.get("method").getAsString() : null,
                        o.has("filledAt") && !o.get("filledAt").isJsonNull() ? o.get("filledAt").getAsString() : null));
                }
            }

            List<ClogRaceStanding> standings = new ArrayList<>();
            if (root.has("standings") && root.get("standings").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("standings"))
                {
                    JsonObject o = el.getAsJsonObject();
                    standings.add(new ClogRaceStanding(
                        o.has("teamId") && !o.get("teamId").isJsonNull() ? o.get("teamId").getAsString() : null,
                        o.has("name") && !o.get("name").isJsonNull() ? o.get("name").getAsString() : "",
                        o.has("count") && !o.get("count").isJsonNull() ? o.get("count").getAsInt() : 0,
                        o.has("drops") && !o.get("drops").isJsonNull() ? o.get("drops").getAsInt() : 0,
                        o.has("reachedAt") && !o.get("reachedAt").isJsonNull() ? o.get("reachedAt").getAsString() : null));
                }
            }

            List<ClogRaceContribution> contributions = new ArrayList<>();
            if (root.has("contributions") && root.get("contributions").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("contributions"))
                {
                    JsonObject o = el.getAsJsonObject();
                    contributions.add(new ClogRaceContribution(
                        o.has("teamId") && !o.get("teamId").isJsonNull() ? o.get("teamId").getAsString() : null,
                        o.has("rsn") && !o.get("rsn").isJsonNull() ? o.get("rsn").getAsString() : "",
                        o.has("fills") && !o.get("fills").isJsonNull() ? o.get("fills").getAsInt() : 0));
                }
            }

            return new ClogRace(event, board, teams, fills, standings, contributions);
        }
        catch (Exception ex)
        {
            log.debug("parse clog-race failed: {}", ex.getMessage());
            return null;
        }
    }

    // ══════════════════════════════════════════
    // Bingo (team boards, /clans/:slug/bingo/current and /players/:rsn)
    // ══════════════════════════════════════════

    /** Bingo event header. No win-rule field: the API's public settings whitelist is exactly
     *  { rows, cols, teamSize, hasDraft } (GET .../current, .../:id) - winRule is never returned
     *  to the client. The rule is fixed anyway (most points at end time; completing every tile ends
     *  the event early), so there is nothing to read or show here. */
    public static class BingoEvent
    {
        public final String id;
        public final String name;
        public final String status;
        public final String startTime;
        public final String endTime;
        public final String winnerTeamId;
        /** Whether to show the board yet: false until the draft is complete or the bingo has started
         *  (server event.boardReady). True when an older server does not send it, so nothing changes there. */
        public final boolean boardReady;
        public BingoEvent(String id, String name, String status, String startTime, String endTime,
                           String winnerTeamId)
        {
            this(id, name, status, startTime, endTime, winnerTeamId, true);
        }
        public BingoEvent(String id, String name, String status, String startTime, String endTime,
                           String winnerTeamId, boolean boardReady)
        {
            this.id = id; this.name = name; this.status = status;
            this.startTime = startTime; this.endTime = endTime;
            this.winnerTeamId = winnerTeamId;
            this.boardReady = boardReady;
        }
    }

    /** One item that counts toward a tile (contract's items[]; onlyFrom/note are server-enforced and
     *  not needed for display, so they are deliberately not carried into the client model). */
    public static class BingoItem
    {
        public final String itemName;
        public final int itemId;
        public final double points;
        public BingoItem(String itemName, int itemId, double points)
        { this.itemName = itemName; this.itemId = itemId; this.points = points; }
    }

    /**
     * One board tile definition (static: no progress).
     *
     * kind is the server's enum, exactly one of "drop", "kc" or "xp" (absent/unknown is treated as
     * "drop"):
     *  - "drop" scores from logged item drops and carries items[].
     *  - "kc"/"xp" score from Wise Old Man gains instead. They carry womMetric (the WOM metric slug,
     *    e.g. "vorkath" or "woodcutting") and pointsPer, have NO items at all, and never match a
     *    drop. Their points still arrive the ordinary way, in progress[teamId][code].points, so the
     *    board's gold fill works on them unchanged; only the icon has to come from somewhere else
     *    (see BingoTeamView#resolveTile, which resolves womMetric to a boss/skill sprite).
     */
    public static class BingoBoardTile
    {
        public final String code;
        public final String name;
        public final String kind;
        public final int row;
        public final int col;
        public final double threshold;
        public final double max;
        public final String icon; // boss name, item name, item id (as text), or empty -> first item
        public final List<BingoItem> items;
        public final String description; // may be null
        public final String womMetric;   // kc/xp tiles only; null on a drop tile
        public final double pointsPer;   // kc/xp tiles only; 0 when absent
        public BingoBoardTile(String code, String name, String kind, int row, int col, double threshold,
                              double max, String icon, List<BingoItem> items,
                              String description, String womMetric, double pointsPer)
        {
            this.code = code; this.name = name; this.kind = kind; this.row = row; this.col = col;
            this.threshold = threshold; this.max = max; this.icon = icon; this.items = items;
            this.description = description; this.womMetric = womMetric; this.pointsPer = pointsPer;
        }
        /** Drop-tile convenience: no description, no WOM metric. */
        public BingoBoardTile(String code, String name, String kind, int row, int col, double threshold,
                              double max, String icon, List<BingoItem> items)
        {
            this(code, name, kind, row, col, threshold, max, icon, items, null, null, 0);
        }

        /** True for a Wise Old Man scored tile (kind "kc" or "xp"), which has no items and no item icon. */
        public boolean isWomTile()
        {
            return "kc".equalsIgnoreCase(kind) || "xp".equalsIgnoreCase(kind);
        }
    }

    public static class BingoBoard
    {
        public final int rows;
        public final int cols;
        public final List<BingoBoardTile> tiles;
        public BingoBoard(int rows, int cols, List<BingoBoardTile> tiles)
        { this.rows = rows; this.cols = cols; this.tiles = tiles; }
    }

    /** One team entry from the real API's teams[] (the rich per-team payload: roster/recentDrops/
     *  rank/gap live HERE, not on standings[] - see BingoStanding). */
    public static class BingoTeam
    {
        public final String teamId;
        public final String name;
        public final String color; // #RRGGBB
        public final List<String> members;
        public final double points;
        public final int tilesComplete;
        public final int rank;
        public final BingoGap gapToAbove;    // null when rank 1 (or unknown)
        public final BingoGap leadOverBelow; // null when last place (or unknown)
        public final List<BingoRosterEntry> roster;
        public final List<BingoDrop> recentDrops;
        public BingoTeam(String teamId, String name, String color, List<String> members, double points,
                          int tilesComplete, int rank, BingoGap gapToAbove, BingoGap leadOverBelow,
                          List<BingoRosterEntry> roster, List<BingoDrop> recentDrops)
        {
            this.teamId = teamId; this.name = name; this.color = color; this.members = members;
            this.points = points; this.tilesComplete = tilesComplete; this.rank = rank;
            this.gapToAbove = gapToAbove; this.leadOverBelow = leadOverBelow;
            this.roster = roster; this.recentDrops = recentDrops;
        }
        /** Convenience constructor for callers that only have the roster (e.g. team-switcher setup
         *  before standings are known); the rest default to zero/empty. */
        public BingoTeam(String teamId, String name, String color, List<String> members)
        {
            this(teamId, name, color, members, 0, 0, 0, null, null, new ArrayList<>(), new ArrayList<>());
        }
    }

    /** One counted drop, wherever it is shown: a tile's contributing drops, a team's recent drops, or
     *  a player's drill-in. Which keys the server actually sends varies by surface (a tile's drops
     *  carry no tileCode, since the enclosing key already is one; the player drill-in carries no rsn,
     *  since the whole response is about one player), so the parsers fill the implied value in rather
     *  than leaving a field null for the UI to render as "Unknown".
     *  Deliberately carries NO proof/URL field: the server DOES include one for a caller with clan
     *  identity (which the plugin's shared key is), but the plugin never parses, stores, shows or
     *  opens any server-supplied URL (Plugin Hub SSRF/link-opening concern). The website keeps proof
     *  links; this is plugin-only. */
    public static class BingoDrop
    {
        public final String rsn;
        public final String item;
        /** Item id for the drop's icon, or 0 when the server could not resolve one (a sheet-typed
         *  row often names an item the catalog does not know). Callers fall back to no icon. */
        public final int itemId;
        public final String tileCode;
        public final double points;
        public final String droppedAt;
        public BingoDrop(String rsn, String item, int itemId, String tileCode, double points, String droppedAt)
        {
            this.rsn = rsn; this.item = item; this.itemId = itemId; this.tileCode = tileCode;
            this.points = points; this.droppedAt = droppedAt;
        }
    }

    public static class BingoTileProgress
    {
        public final double points;
        public final boolean complete;
        public final List<BingoDrop> drops;
        public BingoTileProgress(double points, boolean complete, List<BingoDrop> drops)
        { this.points = points; this.complete = complete; this.drops = drops; }
    }

    public static class BingoGap
    {
        public final double points;
        public final double tiles;
        public BingoGap(double points, double tiles) { this.points = points; this.tiles = tiles; }
    }

    public static class BingoRosterEntry
    {
        public final String rsn;
        public final double points;
        public final int dropCount;
        public BingoRosterEntry(String rsn, double points, int dropCount)
        { this.rsn = rsn; this.points = points; this.dropCount = dropCount; }
    }

    /** One team's plain leaderboard row from the real API's standings[] - teamId/name/color/points/
     *  tilesComplete/rank only. Gap/roster/recentDrops are NOT on standings[]; they live on the
     *  matching entry in teams[] (see BingoTeam) - use BingoTeamView.teamForTeamId for those. */
    public static class BingoStanding
    {
        public final String teamId;
        public final String name;
        public final String color;
        public final double points;
        public final int tilesComplete;
        public final int rank;
        public BingoStanding(String teamId, String name, String color, double points, int tilesComplete, int rank)
        {
            this.teamId = teamId; this.name = name; this.color = color;
            this.points = points; this.tilesComplete = tilesComplete; this.rank = rank;
        }
    }

    /**
     * One bounty slot. The server hides an unreleased bounty from anyone who is not the host: the
     * TITLE is replaced with "Bounty &lt;number&gt;", description comes back null and items comes back
     * empty, while number, points, releaseAt and the released flag are always real. A locked bounty
     * therefore still has everything needed to render "Bounty 3, worth 50 points, not released yet".
     *
     * released is an explicit boolean on the payload (it is NOT derived from description: a host
     * legitimately releases a bounty with no description at all, which the old derivation read as
     * still locked). The server still sends no "claimed" boolean, only claimedTeamId (null =
     * unclaimed), so that one stays client-derived.
     *
     * Parsed but not currently rendered anywhere: the plugin's bingo card shows standings, the board,
     * the roster and recent drops. Bounty points are already included in a team's points total.
     */
    public static class BingoBounty
    {
        public final String id;
        public final int number;
        public final String title;
        public final String description;
        public final double points;
        public final String releaseAt;
        public final boolean released;
        public final boolean claimed;
        public final String claimedTeamId;
        public final String claimedAt;
        public BingoBounty(String id, int number, String title, String description, double points, String releaseAt,
                            boolean released, boolean claimed, String claimedTeamId, String claimedAt)
        {
            this.id = id; this.number = number; this.title = title; this.description = description;
            this.points = points; this.releaseAt = releaseAt;
            this.released = released; this.claimed = claimed;
            this.claimedTeamId = claimedTeamId; this.claimedAt = claimedAt;
        }
    }

    /** The full current-bingo snapshot for the Events tab. event == null means no card should show
     *  at all (matches the contract's { "event": null } shape for "nothing running"). */
    public static class BingoCard
    {
        public final BingoEvent event;
        public final BingoBoard board;
        public final List<BingoTeam> teams;
        public final List<BingoStanding> standings;
        public final Map<String, Map<String, BingoTileProgress>> progress; // teamId -> tileCode -> progress
        public final List<BingoBounty> bounties;
        public BingoCard(BingoEvent event, BingoBoard board, List<BingoTeam> teams, List<BingoStanding> standings,
                          Map<String, Map<String, BingoTileProgress>> progress, List<BingoBounty> bounties)
        {
            this.event = event; this.board = board; this.teams = teams;
            this.standings = standings; this.progress = progress; this.bounties = bounties;
        }
    }

    public static class BingoPlayerTile
    {
        public final String code;
        public final double points;
        public BingoPlayerTile(String code, double points) { this.code = code; this.points = points; }
    }

    /** The player drill-in shape from GET .../bingo/:id/players/:rsn. */
    public static class BingoPlayer
    {
        public final String rsn;
        public final String teamId;
        public final double points;
        public final List<BingoPlayerTile> tiles;
        public final List<BingoDrop> drops;
        public BingoPlayer(String rsn, String teamId, double points, List<BingoPlayerTile> tiles, List<BingoDrop> drops)
        {
            this.rsn = rsn; this.teamId = teamId; this.points = points; this.tiles = tiles; this.drops = drops;
        }
    }

    private static double jsonNum(JsonObject o, String key)
    {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsDouble() : 0;
    }

    private static List<BingoItem> parseBingoItems(JsonObject o)
    {
        List<BingoItem> items = new ArrayList<>();
        if (o.has("items") && o.get("items").isJsonArray())
        {
            for (JsonElement el : o.getAsJsonArray("items"))
            {
                if (!el.isJsonObject()) continue;
                JsonObject i = el.getAsJsonObject();
                items.add(new BingoItem(jsonStr(i, "itemName"),
                    i.has("itemId") && !i.get("itemId").isJsonNull() ? i.get("itemId").getAsInt() : 0,
                    jsonNum(i, "points")));
            }
        }
        return items;
    }

    private static List<BingoDrop> parseBingoDrops(JsonObject o, String key)
    {
        return parseBingoDrops(o, key, null);
    }

    /**
     * Drop rows from any bingo surface. fallbackRsn supplies the player name on a surface where the
     * server omits it because the whole response is already about one player (the .../players/:rsn
     * drill-in sends only tileCode/item/points/droppedAt), so those rows render with the real name
     * instead of "Unknown".
     *
     * "proofUrl" is deliberately never read: the plugin does not consume server-supplied URLs.
     * The server now also refuses to send it to the plugin at all (the shared clan key and the
     * personal key are excluded from that field, so only a website session ever receives one), so
     * the rule holds even if this parser is changed carelessly later. Keep both halves.
     */
    private static List<BingoDrop> parseBingoDrops(JsonObject o, String key, String fallbackRsn)
    {
        List<BingoDrop> drops = new ArrayList<>();
        if (o.has(key) && o.get(key).isJsonArray())
        {
            for (JsonElement el : o.getAsJsonArray(key))
            {
                if (!el.isJsonObject()) continue;
                JsonObject d = el.getAsJsonObject();
                String rsn = jsonStr(d, "rsn");
                if (rsn == null || rsn.isEmpty()) rsn = fallbackRsn;
                drops.add(new BingoDrop(rsn, jsonStr(d, "item"), (int) jsonNum(d, "itemId"),
                    jsonStr(d, "tileCode"), jsonNum(d, "points"), jsonStr(d, "droppedAt")));
            }
        }
        return drops;
    }

    private static BingoGap parseBingoGap(JsonObject o, String key)
    {
        if (!o.has(key) || !o.get(key).isJsonObject()) return null;
        JsonObject g = o.getAsJsonObject(key);
        return new BingoGap(jsonNum(g, "points"), jsonNum(g, "tiles"));
    }

    /**
     * Pure parse of the /bingo/current (or /bingo/:id) response shape into {@link BingoCard}. Every
     * field is optional and every list defaults to empty, so a partial or evolving server payload
     * never throws; a missing/null "event" simply yields event == null (no card shown). No network
     * or game-state access, so this is directly JUnit-testable with a hand-built JsonObject.
     */
    public static BingoCard parseBingoCard(JsonObject root)
    {
        if (root == null) return null;
        try
        {
            BingoEvent event = null;
            if (root.has("event") && root.get("event").isJsonObject())
            {
                JsonObject e = root.getAsJsonObject("event");
                // No winRule here: the public settings whitelist (event.settings on this same
                // payload) is exactly { rows, cols, teamSize, hasDraft } - winRule never leaves the
                // server. See BingoEvent's doc comment.
                boolean boardReady = !e.has("boardReady") || e.get("boardReady").isJsonNull() || e.get("boardReady").getAsBoolean();
                event = new BingoEvent(jsonStr(e, "id"), jsonStr(e, "name"), jsonStr(e, "status"),
                    jsonStr(e, "startTime"), jsonStr(e, "endTime"),
                    jsonStr(e, "winnerTeamId"), boardReady);
            }

            BingoBoard board = new BingoBoard(0, 0, new ArrayList<>());
            if (root.has("board") && root.get("board").isJsonObject())
            {
                JsonObject b = root.getAsJsonObject("board");
                int rows = b.has("rows") && !b.get("rows").isJsonNull() ? b.get("rows").getAsInt() : 0;
                int cols = b.has("cols") && !b.get("cols").isJsonNull() ? b.get("cols").getAsInt() : 0;
                List<BingoBoardTile> tiles = new ArrayList<>();
                if (b.has("tiles") && b.get("tiles").isJsonArray())
                {
                    for (JsonElement el : b.getAsJsonArray("tiles"))
                    {
                        if (!el.isJsonObject()) continue;
                        JsonObject t = el.getAsJsonObject();
                        // kind/womMetric/pointsPer matter for a kc/xp tile, which has no items and no
                        // item icon: BingoTeamView resolves its icon from womMetric instead.
                        tiles.add(new BingoBoardTile(jsonStr(t, "code"), jsonStr(t, "name"), jsonStr(t, "kind"),
                            t.has("row") && !t.get("row").isJsonNull() ? t.get("row").getAsInt() : 0,
                            t.has("col") && !t.get("col").isJsonNull() ? t.get("col").getAsInt() : 0,
                            jsonNum(t, "threshold"), jsonNum(t, "max"), jsonStr(t, "icon"), parseBingoItems(t),
                            jsonStr(t, "description"), jsonStr(t, "womMetric"), jsonNum(t, "pointsPer")));
                    }
                }
                board = new BingoBoard(rows, cols, tiles);
            }

            // teams[] carries the rich per-team payload (members + points/tilesComplete/rank/gap/
            // roster/recentDrops all on the SAME entry) - this is where the real API puts the
            // team-view fields, not standings[] (see BingoStanding).
            List<BingoTeam> teams = new ArrayList<>();
            if (root.has("teams") && root.get("teams").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("teams"))
                {
                    if (!el.isJsonObject()) continue;
                    JsonObject o = el.getAsJsonObject();
                    List<String> members = new ArrayList<>();
                    if (o.has("members") && o.get("members").isJsonArray())
                        for (JsonElement m : o.getAsJsonArray("members"))
                            if (!m.isJsonNull()) members.add(m.getAsString());
                    List<BingoRosterEntry> roster = new ArrayList<>();
                    if (o.has("roster") && o.get("roster").isJsonArray())
                    {
                        for (JsonElement r : o.getAsJsonArray("roster"))
                        {
                            if (!r.isJsonObject()) continue;
                            JsonObject ro = r.getAsJsonObject();
                            roster.add(new BingoRosterEntry(jsonStr(ro, "rsn"), jsonNum(ro, "points"),
                                ro.has("dropCount") && !ro.get("dropCount").isJsonNull() ? ro.get("dropCount").getAsInt() : 0));
                        }
                    }
                    teams.add(new BingoTeam(jsonStr(o, "teamId"), jsonStr(o, "name"), jsonStr(o, "color"), members,
                        jsonNum(o, "points"),
                        o.has("tilesComplete") && !o.get("tilesComplete").isJsonNull() ? o.get("tilesComplete").getAsInt() : 0,
                        o.has("rank") && !o.get("rank").isJsonNull() ? o.get("rank").getAsInt() : 0,
                        parseBingoGap(o, "gapToAbove"), parseBingoGap(o, "leadOverBelow"),
                        roster, parseBingoDrops(o, "recentDrops")));
                }
            }

            // standings[] is the plain leaderboard: teamId/name/color/points/tilesComplete/rank only.
            // No gapToAbove/leadOverBelow/roster/recentDrops here - those live on teams[] above.
            List<BingoStanding> standings = new ArrayList<>();
            if (root.has("standings") && root.get("standings").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("standings"))
                {
                    if (!el.isJsonObject()) continue;
                    JsonObject o = el.getAsJsonObject();
                    standings.add(new BingoStanding(jsonStr(o, "teamId"), jsonStr(o, "name"), jsonStr(o, "color"),
                        jsonNum(o, "points"),
                        o.has("tilesComplete") && !o.get("tilesComplete").isJsonNull() ? o.get("tilesComplete").getAsInt() : 0,
                        o.has("rank") && !o.get("rank").isJsonNull() ? o.get("rank").getAsInt() : 0));
                }
            }

            Map<String, Map<String, BingoTileProgress>> progress = new HashMap<>();
            if (root.has("progress") && root.get("progress").isJsonObject())
            {
                JsonObject p = root.getAsJsonObject("progress");
                for (Map.Entry<String, JsonElement> teamEntry : p.entrySet())
                {
                    if (!teamEntry.getValue().isJsonObject()) continue;
                    Map<String, BingoTileProgress> byTile = new HashMap<>();
                    for (Map.Entry<String, JsonElement> tileEntry : teamEntry.getValue().getAsJsonObject().entrySet())
                    {
                        if (!tileEntry.getValue().isJsonObject()) continue;
                        JsonObject o = tileEntry.getValue().getAsJsonObject();
                        boolean complete = o.has("complete") && !o.get("complete").isJsonNull() && o.get("complete").getAsBoolean();
                        byTile.put(tileEntry.getKey(), new BingoTileProgress(jsonNum(o, "points"), complete, parseBingoDrops(o, "drops")));
                    }
                    progress.put(teamEntry.getKey(), byTile);
                }
            }

            List<BingoBounty> bounties = new ArrayList<>();
            if (root.has("bounties") && root.get("bounties").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("bounties"))
                {
                    if (!el.isJsonObject()) continue;
                    JsonObject o = el.getAsJsonObject();
                    // "released" is an explicit server boolean. Only fall back to the old
                    // description-presence guess when the key is missing entirely (an older server),
                    // since a released bounty may legitimately have no description.
                    boolean released = o.has("released") && !o.get("released").isJsonNull()
                        ? o.get("released").getAsBoolean()
                        : o.has("description") && !o.get("description").isJsonNull();
                    // "claimed" is still client-derived: only claimedTeamId is sent (null = unclaimed).
                    String claimedTeamId = jsonStr(o, "claimedTeamId");
                    boolean claimed = claimedTeamId != null && !claimedTeamId.isEmpty();
                    bounties.add(new BingoBounty(jsonStr(o, "id"),
                        o.has("number") && !o.get("number").isJsonNull() ? o.get("number").getAsInt() : 0,
                        jsonStr(o, "title"), jsonStr(o, "description"), jsonNum(o, "points"),
                        jsonStr(o, "releaseAt"), released, claimed, claimedTeamId, jsonStr(o, "claimedAt")));
                }
            }

            return new BingoCard(event, board, teams, standings, progress, bounties);
        }
        catch (Exception ex)
        {
            log.debug("parse bingo card failed: {}", ex.getMessage());
            return null;
        }
    }

    /** Fetch the clan's current bingo event (or the most recently ended one within the server's
     *  window). Returns null when there is no event data at all (404) or on any request/parse failure;
     *  a successful { "event": null } response instead returns a BingoCard whose event is null. */
    public BingoCard fetchBingo(String baseUrl, String apiKey, String clanSlug)
    {
        return parseBingoCard(getSync(baseUrl + "/clans/" + clanSlug + "/bingo/current", apiKey));
    }

    /**
     * Pure parse of the player drill-in shape (GET .../bingo/:id/players/:rsn). Every field optional;
     * never throws.
     */
    public static BingoPlayer parseBingoPlayer(JsonObject root)
    {
        if (root == null) return null;
        try
        {
            List<BingoPlayerTile> tiles = new ArrayList<>();
            if (root.has("tiles") && root.get("tiles").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("tiles"))
                {
                    if (!el.isJsonObject()) continue;
                    JsonObject o = el.getAsJsonObject();
                    tiles.add(new BingoPlayerTile(jsonStr(o, "code"), jsonNum(o, "points")));
                }
            }
            // This response's drops carry no "rsn" of their own (the whole payload is about one
            // player), so the requested rsn is filled in as each row's player.
            String rsn = jsonStr(root, "rsn");
            return new BingoPlayer(rsn, jsonStr(root, "teamId"), jsonNum(root, "points"),
                tiles, parseBingoDrops(root, "drops", rsn));
        }
        catch (Exception ex)
        {
            log.debug("parse bingo player failed: {}", ex.getMessage());
            return null;
        }
    }

    /** Fetch one player's bingo contributions (drops, points per tile) for the roster drill-in.
     *  Returns null on 404 (no such event/player) or any request/parse failure. */
    public BingoPlayer fetchBingoPlayer(String baseUrl, String apiKey, String clanSlug, String eventId, String rsn)
    {
        String url = baseUrl + "/clans/" + clanSlug + "/bingo/" + encodePath(eventId) + "/players/" + encodePath(rsn);
        return parseBingoPlayer(getSync(url, apiKey));
    }

    // ── Bingo bank check (GET/POST /clans/:slug/bingo/:id/bank-check). See BankCheck. ──

    /** The check's window, the item list and this account's own result. Off the client thread;
     *  null on any failure (including a server that does not have the feature yet). */
    public BankCheck fetchBankCheck(String baseUrl, String apiKey, String clanSlug, String eventId, String rsn)
    {
        String url = baseUrl + "/clans/" + clanSlug + "/bingo/" + encodePath(eventId) + "/bank-check?rsn=" + encodePath(rsn);
        return BankCheck.parse(eventId, getSync(url, apiKey), null);
    }

    /** What came of a report: the new state, or the server's reason it was not recorded. */
    public static class BankCheckReport
    {
        public final BankCheck check;
        public final String error;
        BankCheckReport(BankCheck check, String error) { this.check = check; this.error = error; }
    }

    /** Report the listed items found (an empty list is a clean bank). Off the client thread. */
    public BankCheckReport submitBankCheck(String baseUrl, String apiKey, String clanSlug, BankCheck current,
                                           String rsn, java.util.Collection<BankCheck.Found> found)
    {
        Request request = new Request.Builder()
            .url(baseUrl + "/clans/" + clanSlug + "/bingo/" + encodePath(current.eventId) + "/bank-check")
            .header("Authorization", "Bearer " + apiKey)
            .post(RequestBody.create(JSON, gson.toJson(BankCheck.reportBody(rsn, found))))
            .build();
        try (Response response = httpClient.newCall(request).execute())
        {
            checkAuth(response.code());
            JsonObject o = response.body() != null ? Html.defang(gson.fromJson(response.body().string(), JsonObject.class)) : null;
            if (!response.isSuccessful())
            {
                String error = o != null ? jsonStr(o, "error") : null;
                return new BankCheckReport(null, error != null ? error : "The server did not accept the check.");
            }
            BankCheck parsed = BankCheck.parse(current.eventId, o, current);
            return parsed != null ? new BankCheckReport(parsed, null) : new BankCheckReport(null, "Could not read the server's answer.");
        }
        catch (Exception e)
        {
            log.debug("Bank check report failed", e);
            return new BankCheckReport(null, "Could not reach the server.");
        }
    }

    /** One row in the unified Events Center schedule (any event type). */
    public static class ScheduleEntry
    {
        public final String id;
        public final String type;
        public final String typeLabel;
        public final String name;
        public final String status;      // upcoming | live | ended
        public final String startTime;
        public final String endTime;
        public final String hostUsername; // null when no host
        public ScheduleEntry(String id, String type, String typeLabel, String name, String status,
                             String startTime, String endTime, String hostUsername)
        {
            this.id = id; this.type = type; this.typeLabel = typeLabel; this.name = name;
            this.status = status; this.startTime = startTime; this.endTime = endTime; this.hostUsername = hostUsername;
        }
    }

    /** The unified schedule across all event types, bucketed live / upcoming / past. */
    public static class Schedule
    {
        public final List<ScheduleEntry> live;
        public final List<ScheduleEntry> upcoming;
        public final List<ScheduleEntry> past;
        public Schedule(List<ScheduleEntry> live, List<ScheduleEntry> upcoming, List<ScheduleEntry> past)
        {
            this.live = live; this.upcoming = upcoming; this.past = past;
        }
    }

    private static String jsonStr(JsonObject o, String key)
    {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : null;
    }

    private static List<ScheduleEntry> parseScheduleBucket(JsonObject root, String key)
    {
        List<ScheduleEntry> out = new ArrayList<>();
        if (root.has(key) && root.get(key).isJsonArray())
        {
            for (JsonElement el : root.getAsJsonArray(key))
            {
                JsonObject o = el.getAsJsonObject();
                String hostUsername = null;
                if (o.has("host") && o.get("host").isJsonObject())
                {
                    JsonObject h = o.getAsJsonObject("host");
                    hostUsername = jsonStr(h, "username");
                }
                out.add(new ScheduleEntry(
                    jsonStr(o, "id"), jsonStr(o, "type"), jsonStr(o, "typeLabel"), jsonStr(o, "name"),
                    jsonStr(o, "status"), jsonStr(o, "startTime"), jsonStr(o, "endTime"), hostUsername));
            }
        }
        return out;
    }

    /** Fetch the clan's unified event schedule for the Events tab. Returns null on 404 / failure. */
    public Schedule fetchSchedule(String baseUrl, String apiKey, String clanSlug)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/schedule", apiKey);
        if (root == null) return null;
        try
        {
            return new Schedule(
                parseScheduleBucket(root, "live"),
                parseScheduleBucket(root, "upcoming"),
                parseScheduleBucket(root, "past"));
        }
        catch (Exception ex)
        {
            log.debug("parse schedule failed: {}", ex.getMessage());
            return null;
        }
    }

    public static class MassItem { public final int itemId; public final String itemName; public final int count;
        MassItem(int itemId, String itemName, int count) { this.itemId = itemId; this.itemName = itemName; this.count = count; } }
    public static class MassDrop { public final Integer itemId; public final String itemName; public final String rsn; public final String at;
        MassDrop(Integer itemId, String itemName, String rsn, String at) { this.itemId = itemId; this.itemName = itemName; this.rsn = rsn; this.at = at; } }

    /** One mass's card (API: GET /clans/:slug/masses/:id). */
    public static class MassCard
    {
        public final String id, title, bossName, phase, start, end, killsUpdatedAt;
        public final int goingCount; public final boolean youreGoing; public final Integer totalKills;
        public final List<MassItem> items; public final List<MassDrop> drops;
        /** Top 10 by kills, highest first (empty until WOM has reported, or from an older server). */
        public final List<MassKiller> killers;
        MassCard(String id, String title, String bossName, String phase, String start, String end, int goingCount, boolean youreGoing,
                 Integer totalKills, String killsUpdatedAt, List<MassItem> items, List<MassDrop> drops, List<MassKiller> killers)
        {
            this.id = id; this.title = title; this.bossName = bossName; this.phase = phase; this.start = start; this.end = end;
            this.goingCount = goingCount; this.youreGoing = youreGoing; this.totalKills = totalKills; this.killsUpdatedAt = killsUpdatedAt;
            this.items = items; this.drops = drops; this.killers = killers;
        }
    }
    public static class MassKiller { public final String rsn; public final int kills;
        MassKiller(String rsn, int kills) { this.rsn = rsn; this.kills = kills; } }

    static MassCard parseMassCard(JsonObject o)
    {
        List<MassItem> items = new ArrayList<>();
        if (o.has("items") && o.get("items").isJsonArray())
            for (JsonElement el : o.getAsJsonArray("items")) { JsonObject i = el.getAsJsonObject();
                items.add(new MassItem(i.get("itemId").getAsInt(), jsonStr(i, "itemName"), i.get("count").getAsInt())); }
        List<MassDrop> drops = new ArrayList<>();
        if (o.has("drops") && o.get("drops").isJsonArray())
            for (JsonElement el : o.getAsJsonArray("drops")) { JsonObject d = el.getAsJsonObject();
                Integer itemId = d.has("itemId") && !d.get("itemId").isJsonNull() ? d.get("itemId").getAsInt() : null;
                drops.add(new MassDrop(itemId, jsonStr(d, "itemName"), jsonStr(d, "rsn"), jsonStr(d, "at"))); }
        Integer totalKills = o.has("totalKills") && !o.get("totalKills").isJsonNull() ? o.get("totalKills").getAsInt() : null;
        List<MassKiller> killers = new ArrayList<>();
        if (o.has("killers") && o.get("killers").isJsonArray())
            for (JsonElement el : o.getAsJsonArray("killers")) { JsonObject k = el.getAsJsonObject();
                killers.add(new MassKiller(jsonStr(k, "rsn"), k.has("kills") ? k.get("kills").getAsInt() : 0)); }
        return new MassCard(jsonStr(o, "id"), jsonStr(o, "title"), jsonStr(o, "bossName"), jsonStr(o, "phase"),
            jsonStr(o, "start"), jsonStr(o, "end"), o.has("goingCount") ? o.get("goingCount").getAsInt() : 0,
            o.has("youreGoing") && o.get("youreGoing").getAsBoolean(), totalKills, jsonStr(o, "killsUpdatedAt"), items, drops, killers);
    }

    /** Fetch one mass card. Off the client thread; null on failure. */
    public MassCard fetchMassCard(String baseUrl, String apiKey, String clanSlug, String massId)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/masses/" + encodePath(massId), apiKey);
        if (root == null) return null;
        try { return parseMassCard(root); } catch (Exception ex) { log.debug("parse mass card failed: {}", ex.getMessage()); return null; }
    }

    /** Ask the server to DM this member the Discord event link. Synchronous; call off the client
     *  thread. Returns "sent", "dm_closed" or "failed". */
    public String signUpForMass(String baseUrl, String apiKey, String clanSlug, String massId)
    {
        Request request = new Request.Builder()
            .url(baseUrl + "/clans/" + clanSlug + "/masses/" + encodePath(massId) + "/signup")
            .header("Authorization", "Bearer " + apiKey)
            .post(RequestBody.create(JSON, "{}"))
            .build();
        try (Response response = httpClient.newCall(request).execute())
        {
            checkAuth(response.code());
            if (!response.isSuccessful() || response.body() == null) return "failed";
            JsonObject o = Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
            String result = jsonStr(o, "result");
            return result != null ? result : "failed";
        }
        catch (Exception e)
        {
            log.debug("Mass sign-up failed", e);
            return "failed";
        }
    }

    // ── BOTW collection log view (server: GET /events/:id/clog) ─────────────────────────────────
    public static class BotwItem { public final int itemId; public final String itemName; public final int count;
        BotwItem(int itemId, String itemName, int count) { this.itemId = itemId; this.itemName = itemName; this.count = count; } }
    public static class BotwRank { public final String rsn; public final int kc; public final String source;
        BotwRank(String rsn, int kc, String source) { this.rsn = rsn; this.kc = kc; this.source = source; } }
    public static class BotwDrop { public final String rsn; public final String itemName; public final Integer itemId; public final String at;
        BotwDrop(String rsn, String itemName, Integer itemId, String at) { this.rsn = rsn; this.itemName = itemName; this.itemId = itemId; this.at = at; } }
    public static class BotwView
    {
        public final String category; public final String phase; public final String start; public final String end;
        public final List<BotwItem> grid; public final List<BotwRank> ranking; public final List<BotwDrop> drops;
        public final int page; public final int pages; public final int total;
        BotwView(String category, String phase, String start, String end, List<BotwItem> grid, List<BotwRank> ranking, List<BotwDrop> drops, int page, int pages, int total)
        { this.category = category; this.phase = phase; this.start = start; this.end = end; this.grid = grid; this.ranking = ranking; this.drops = drops; this.page = page; this.pages = pages; this.total = total; }
    }
    public static class BotwPlayerItem { public final Integer itemId; public final String itemName; public final int count; public final String firstAt;
        BotwPlayerItem(Integer itemId, String itemName, int count, String firstAt) { this.itemId = itemId; this.itemName = itemName; this.count = count; this.firstAt = firstAt; } }
    public static class BotwPlayer { public final String rsn; public final int kc; public final String kcSource; public final List<BotwPlayerItem> items;
        BotwPlayer(String rsn, int kc, String kcSource, List<BotwPlayerItem> items) { this.rsn = rsn; this.kc = kc; this.kcSource = kcSource; this.items = items; } }
    /** From the bootstrap: a BOTW to report KC for (by the name in the game's completion message), and
     *  a collection log page the server still needs, read from the game. Either may be null. */
    public static class BotwInfo { public final String eventId; public final String gameName; public final String clogCategoryNeeded;
        BotwInfo(String eventId, String gameName, String clogCategoryNeeded) { this.eventId = eventId; this.gameName = gameName; this.clogCategoryNeeded = clogCategoryNeeded; } }

    private static int intOr(JsonObject o, String key, int fallback)
    {
        return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsInt() : fallback;
    }

    private static Integer intOrNull(JsonObject o, String key)
    {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsInt() : null;
    }

    static BotwView parseBotwView(JsonObject o)
    {
        List<BotwItem> grid = new ArrayList<>();
        if (o.has("grid") && o.get("grid").isJsonArray())
            for (JsonElement el : o.getAsJsonArray("grid")) { JsonObject i = el.getAsJsonObject();
                grid.add(new BotwItem(intOr(i, "itemId", 0), jsonStr(i, "itemName"), intOr(i, "count", 0))); }
        List<BotwRank> ranking = new ArrayList<>();
        if (o.has("ranking") && o.get("ranking").isJsonArray())
            for (JsonElement el : o.getAsJsonArray("ranking")) { JsonObject r = el.getAsJsonObject();
                ranking.add(new BotwRank(jsonStr(r, "rsn"), intOr(r, "kc", 0), jsonStr(r, "source"))); }
        List<BotwDrop> drops = new ArrayList<>();
        JsonObject d = o.has("drops") && o.get("drops").isJsonObject() ? o.getAsJsonObject("drops") : null;
        if (d != null && d.has("items") && d.get("items").isJsonArray())
            for (JsonElement el : d.getAsJsonArray("items")) { JsonObject x = el.getAsJsonObject();
                drops.add(new BotwDrop(jsonStr(x, "rsn"), jsonStr(x, "itemName"), intOrNull(x, "itemId"), jsonStr(x, "at"))); }
        return new BotwView(jsonStr(o, "category"), jsonStr(o, "phase"), jsonStr(o, "start"), jsonStr(o, "end"), grid, ranking, drops,
            intOr(d, "page", 1), intOr(d, "pages", 1), intOr(d, "total", 0));
    }

    static BotwPlayer parseBotwPlayer(JsonObject o)
    {
        List<BotwPlayerItem> items = new ArrayList<>();
        if (o.has("items") && o.get("items").isJsonArray())
            for (JsonElement el : o.getAsJsonArray("items")) { JsonObject i = el.getAsJsonObject();
                items.add(new BotwPlayerItem(intOrNull(i, "itemId"), jsonStr(i, "itemName"), intOr(i, "count", 0), jsonStr(i, "firstAt"))); }
        return new BotwPlayer(jsonStr(o, "rsn"), intOr(o, "kc", 0), jsonStr(o, "kcSource"), items);
    }

    static List<BotwInfo> parseBotwInfo(JsonObject bootstrap)
    {
        List<BotwInfo> out = new ArrayList<>();
        if (bootstrap == null || !bootstrap.has("botw") || !bootstrap.get("botw").isJsonArray()) return out;
        for (JsonElement el : bootstrap.getAsJsonArray("botw"))
        {
            JsonObject b = el.getAsJsonObject();
            String id = jsonStr(b, "eventId");
            if (id != null) out.add(new BotwInfo(id, jsonStr(b, "gameName"), jsonStr(b, "clogCategoryNeeded")));
        }
        return out;
    }

    /** One page of a BOTW's collection log view. Off the client thread; null on failure. */
    public BotwView fetchBotwView(String baseUrl, String apiKey, String clanSlug, String eventId, int page)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/events/" + encodePath(eventId) + "/clog?page=" + Math.max(1, page), apiKey);
        if (root == null) return null;
        try { return parseBotwView(root); } catch (Exception ex) { log.debug("parse botw view failed: {}", ex.getMessage()); return null; }
    }

    /** What one player got during a BOTW. Off the client thread; null on failure. */
    public BotwPlayer fetchBotwPlayer(String baseUrl, String apiKey, String clanSlug, String eventId, String rsn)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/events/" + encodePath(eventId) + "/clog/player/" + encodePath(rsn), apiKey);
        if (root == null) return null;
        try { return parseBotwPlayer(root); } catch (Exception ex) { log.debug("parse botw player failed: {}", ex.getMessage()); return null; }
    }

    /** The game's completion count for a BOTW boss (KC backup until Wise Old Man tracks it). */
    public void reportBotwKc(String baseUrl, String apiKey, String clanSlug, String eventId, String rsn, int count)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        payload.addProperty("count", count);
        postAsync(baseUrl + "/clans/" + clanSlug + "/events/" + encodePath(eventId) + "/kc", apiKey, payload, "BOTW KC");
    }

    /** A collection log page read from the game, for a BOTW the server is waiting on. */
    public void reportClogCategory(String baseUrl, String apiKey, String clanSlug, ClogCategoryReader.Category category)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("tab", category.tab);
        payload.addProperty("category", category.category);
        JsonArray items = new JsonArray();
        for (ClogCategoryReader.Item i : category.items)
        {
            JsonObject it = new JsonObject();
            it.addProperty("itemId", i.itemId);
            it.addProperty("itemName", i.itemName);
            it.addProperty("sortOrder", i.sortOrder);
            items.add(it);
        }
        payload.add("items", items);
        postAsync(baseUrl + "/clans/" + clanSlug + "/clog-catalog/category", apiKey, payload, "Clog page");
    }

    /** The current open draft's signup list, for the Events tab signup section. */
    public static class Signups
    {
        public final boolean open;
        public final String eventName;
        public final List<String> rsns;
        /** This viewer's own signup state for the event: "none" | "pending" | "signed_up". The
         *  server also sends a `questionnaireUrl` alongside a pending state, for the website's own
         *  page to use; this class deliberately has no field for it and parseSignups() never reads
         *  it (Hub rule: the plugin must never hold a server-supplied URL). */
        public final String youState;
        public Signups(boolean open, String eventName, List<String> rsns, String youState)
        {
            this.open = open; this.eventName = eventName; this.rsns = rsns;
            this.youState = youState != null ? youState : "none";
        }
    }

    /** Fetch the current open draft's signups. Returns a closed (open=false) Signups on 404/failure. */
    public Signups fetchSignups(String baseUrl, String apiKey, String clanSlug)
    {
        return parseSignups(getSync(baseUrl + "/clans/" + clanSlug + "/signups", apiKey));
    }

    /** Fetch signups for a SPECIFIC event (the Events tab nests each event's list under it), tagged
     *  with the given RSN's own state so the button can render "none"/"pending"/"signed_up". A
     *  non-draft or closed event returns a closed (open=false) Signups. */
    public Signups fetchSignups(String baseUrl, String apiKey, String clanSlug, String eventId, String rsn)
    {
        HttpUrl base = HttpUrl.parse(baseUrl + "/clans/" + clanSlug + "/signups");
        if (base == null) return new Signups(false, null, new ArrayList<>(), "none");
        HttpUrl.Builder ub = base.newBuilder();
        if (eventId != null) ub.addQueryParameter("eventId", eventId);
        if (rsn != null) ub.addQueryParameter("rsn", rsn);
        return parseSignups(getSync(ub.build().toString(), apiKey));
    }

    /** Pure parsing, no network - takes the raw /signups response and builds the client model.
     *  Package-visible (not private) so tests can exercise it directly with hand-built payloads,
     *  the same way parseBingoCard/parseBingoPlayer are tested. */
    public static Signups parseSignups(JsonObject root)
    {
        if (root == null) return new Signups(false, null, new ArrayList<>(), "none");
        try
        {
            boolean open = root.has("open") && !root.get("open").isJsonNull() && root.get("open").getAsBoolean();
            String youState = parseYouState(root);
            if (!open) return new Signups(false, null, new ArrayList<>(), youState);
            String eventName = jsonStr(root, "eventName");
            List<String> rsns = new ArrayList<>();
            if (root.has("signups") && root.get("signups").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("signups"))
                {
                    String rsn = jsonStr(el.getAsJsonObject(), "rsn");
                    if (rsn != null) rsns.add(rsn);
                }
            }
            return new Signups(true, eventName, rsns, youState);
        }
        catch (Exception ex)
        {
            log.debug("parse signups failed: {}", ex.getMessage());
            return new Signups(false, null, new ArrayList<>(), "none");
        }
    }

    /**
     * Parse only the viewer's own state out of the optional `you` object the signups response is
     * gaining: {@code you: { state, rsn, questionnaireUrl }}. This reads `state` and nothing else -
     * never `questionnaireUrl` (the Hub-compliance rule this feature turns on: the plugin must never
     * display, link, tooltip or open a server-supplied URL; the server sends that field for the
     * website's benefit only) and not even `rsn` (the plugin already knows its own logged-in name).
     * A missing `you` (an older server that predates this field) or an unrecognised state string
     * both fall back to "none" so the plugin keeps working either way.
     */
    private static String parseYouState(JsonObject root)
    {
        try
        {
            if (root.has("you") && root.get("you").isJsonObject())
            {
                String state = jsonStr(root.getAsJsonObject("you"), "state");
                if ("pending".equals(state) || "signed_up".equals(state)) return state;
            }
        }
        catch (Exception ignored) { }
        return "none";
    }

    /** Sign up the given RSN for the current open draft (fire-and-forget; the poll refreshes the list). */
    public void signup(String baseUrl, String apiKey, String clanSlug, String rsn)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        postAsync(baseUrl + "/clans/" + clanSlug + "/signups", apiKey, payload, "Draft signup");
    }

    /** Result of a per-event signup POST: the server's status string only, e.g. "added" (joined the
     *  pool), "already" (was already signed up), "pending" (a questionnaire-gated event created a
     *  pending request instead of joining the pool) or "error". A questionnaire-gated event's
     *  response also carries `questionnaireUrl`; this class has no field for it and signup() below
     *  never reads it (same Hub rule as Signups.youState above). */
    public static class SignupResult
    {
        public final String status;
        public SignupResult(String status) { this.status = status; }
    }

    /** Sign up the local player for a SPECIFIC event (per-event signup from the Events tab).
     *  Synchronous: the caller already runs this off the client thread and the EDT (the plugin's
     *  background executor), so a blocking call here is safe and lets it act on the result - e.g.
     *  switch straight to the "pending" state - instead of only ever firing-and-forgetting like the
     *  old postAsync did. */
    public SignupResult signup(String baseUrl, String apiKey, String clanSlug, String rsn, String eventId)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        payload.addProperty("eventId", eventId);
        Request request = new Request.Builder()
            .url(baseUrl + "/clans/" + clanSlug + "/signups")
            .header("Authorization", "Bearer " + apiKey)
            .post(RequestBody.create(JSON, gson.toJson(payload)))
            .build();
        try (Response response = httpClient.newCall(request).execute())
        {
            checkAuth(response.code());
            if (!response.isSuccessful() || response.body() == null)
            {
                log.error("Draft signup failed with status: {}", response.code());
                return new SignupResult("error");
            }
            JsonObject root = Html.defang(gson.fromJson(response.body().string(), JsonObject.class));
            String status = root != null ? jsonStr(root, "status") : null;
            return new SignupResult(status != null ? status : "error");
        }
        catch (Exception e)
        {
            log.error("Failed to submit Draft signup", e);
            return new SignupResult("error");
        }
    }

    private static String encodePath(String s)
    {
        try { return java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20"); }
        catch (Exception e) { return s; }
    }

    /** A player's best time at one boss/team-size. */
    public static class PlayerPb
    {
        public final String bossKey;
        public final int teamSize;
        public final int timeMs;
        public final String teamMembers; // comma-joined roster for team content, else null
        public PlayerPb(String bossKey, int teamSize, int timeMs, String teamMembers)
        {
            this.bossKey = bossKey; this.teamSize = teamSize; this.timeMs = timeMs;
            this.teamMembers = teamMembers;
        }
    }

    /** One of a player's recent drops. */
    public static class PlayerDrop
    {
        public final String itemName;
        public final int itemId;
        public final long value;
        public final String monsterName;
        public final int killCount;
        public final double points; // precise; rounded to 1dp only at display
        public PlayerDrop(String itemName, int itemId, long value, String monsterName, int killCount, double points)
        {
            this.itemName = itemName; this.itemId = itemId; this.value = value; this.monsterName = monsterName;
            this.killCount = killCount; this.points = points;
        }
    }

    /** A member's profile for the Members tab: clog counts + their PBs + recent drops. */
    public static class PlayerProfile
    {
        public final int clogObtained;
        public final int clogTotal;
        public final int caCompleted;
        public final int caTotal;
        public final List<PlayerPb> pbs;
        public final List<PlayerDrop> drops;
        // Diary + quest standing (null when the member hasn't synced with a current plugin yet)
        public final DiariesAndQuests diariesAndQuests;
        public final String accountType; // exact type incl GIM flavours (null if unknown)
        public final Double ehb;         // WOM type-aware EHB (null if unknown)
        public PlayerProfile(int clogObtained, int clogTotal, int caCompleted, int caTotal,
                             List<PlayerPb> pbs, List<PlayerDrop> drops, DiariesAndQuests diariesAndQuests,
                             String accountType, Double ehb)
        {
            this.clogObtained = clogObtained; this.clogTotal = clogTotal;
            this.caCompleted = caCompleted; this.caTotal = caTotal;
            this.pbs = pbs; this.drops = drops; this.diariesAndQuests = diariesAndQuests;
            this.accountType = accountType; this.ehb = ehb;
        }
    }

    /** A member's diary + quest standing, with per-region / missing-quest drill-down detail. */
    public static class DiariesAndQuests
    {
        public final int questPoints, questsComplete, questsTotal;
        public final boolean questCape, diaryCape;
        public final int diaryEasy, diaryMedium, diaryHard, diaryElite;
        public final List<DiaryRegion> diaries;       // may be empty (older sync)
        public final List<String> questsMissing;      // may be empty
        public DiariesAndQuests(int questPoints, int questsComplete, int questsTotal,
                                boolean questCape, boolean diaryCape,
                                int diaryEasy, int diaryMedium, int diaryHard, int diaryElite,
                                List<DiaryRegion> diaries, List<String> questsMissing)
        {
            this.questPoints = questPoints; this.questsComplete = questsComplete; this.questsTotal = questsTotal;
            this.questCape = questCape; this.diaryCape = diaryCape;
            this.diaryEasy = diaryEasy; this.diaryMedium = diaryMedium;
            this.diaryHard = diaryHard; this.diaryElite = diaryElite;
            this.diaries = diaries; this.questsMissing = questsMissing;
        }
    }

    /** A member's customizable "about" — the fields they set on the website. Any can be null. */
    public static class MemberAbout
    {
        public final String bio;
        public final String favoriteBoss;
        public final String favoriteSkill;
        public final String goal;
        public MemberAbout(String bio, String favoriteBoss, String favoriteSkill, String goal)
        {
            this.bio = bio; this.favoriteBoss = favoriteBoss;
            this.favoriteSkill = favoriteSkill; this.goal = goal;
        }
        public boolean isEmpty()
        {
            return (bio == null || bio.isEmpty()) && (favoriteBoss == null || favoriteBoss.isEmpty())
                && (favoriteSkill == null || favoriteSkill.isEmpty()) && (goal == null || goal.isEmpty());
        }
    }

    /** Fetch a member's customizable profile (bio / favorite boss+skill / goal). Never throws. */
    public MemberAbout fetchMemberAbout(String baseUrl, String apiKey, String clanSlug, String rsn)
    {
        try
        {
            JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/players/" + encodePath(rsn) + "/profile", apiKey);
            if (root == null || !root.has("profile") || root.get("profile").isJsonNull()) return null;
            JsonObject p = root.getAsJsonObject("profile");
            return new MemberAbout(str(p, "bio"), str(p, "favoriteBoss"), str(p, "favoriteSkill"), str(p, "goal"));
        }
        catch (Exception ex)
        {
            return null;
        }
    }

    private static String str(JsonObject o, String k)
    {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : null;
    }

    /** Fetch a member's profile (PBs + recent drops + clog counts) in one call. */
    public PlayerProfile fetchPlayerProfile(String baseUrl, String apiKey, String clanSlug, String rsn)
    {
        JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/players/" + encodePath(rsn), apiKey);
        if (root == null) return null;

        List<PlayerPb> pbs = new ArrayList<>();
        if (root.has("personalBests"))
        {
            for (JsonElement el : root.getAsJsonArray("personalBests"))
            {
                JsonObject o = el.getAsJsonObject();
                pbs.add(new PlayerPb(
                    o.has("bossKey") ? o.get("bossKey").getAsString() : "",
                    o.has("teamSize") ? o.get("teamSize").getAsInt() : 1,
                    o.has("timeMs") && !o.get("timeMs").isJsonNull() ? o.get("timeMs").getAsInt() : 0,
                    o.has("teamMembers") && !o.get("teamMembers").isJsonNull() ? o.get("teamMembers").getAsString() : null));
            }
        }

        List<PlayerDrop> drops = new ArrayList<>();
        if (root.has("recentDrops"))
        {
            for (JsonElement el : root.getAsJsonArray("recentDrops"))
            {
                JsonObject o = el.getAsJsonObject();
                drops.add(new PlayerDrop(
                    o.has("itemName") ? o.get("itemName").getAsString() : "",
                    o.has("itemId") && !o.get("itemId").isJsonNull() ? o.get("itemId").getAsInt() : 0,
                    o.has("value") && !o.get("value").isJsonNull() ? o.get("value").getAsLong() : 0,
                    o.has("monsterName") && !o.get("monsterName").isJsonNull() ? o.get("monsterName").getAsString() : "",
                    o.has("killCount") && !o.get("killCount").isJsonNull() ? o.get("killCount").getAsInt() : 0,
                    o.has("points") && !o.get("points").isJsonNull() ? o.get("points").getAsDouble() : 0.0));
            }
        }

        int clogObtained = root.has("collectionLogCount") && !root.get("collectionLogCount").isJsonNull() ? root.get("collectionLogCount").getAsInt() : 0;
        int clogTotal = root.has("collectionLogTotal") && !root.get("collectionLogTotal").isJsonNull() ? root.get("collectionLogTotal").getAsInt() : 0;
        int caCompleted = root.has("caCompleted") && !root.get("caCompleted").isJsonNull() ? root.get("caCompleted").getAsInt() : 0;
        int caTotal = root.has("caTotal") && !root.get("caTotal").isJsonNull() ? root.get("caTotal").getAsInt() : 0;

        DiariesAndQuests dq = null;
        if (root.has("diariesAndQuests") && !root.get("diariesAndQuests").isJsonNull())
        {
            JsonObject d = root.getAsJsonObject("diariesAndQuests");
            List<DiaryRegion> regions = new ArrayList<>();
            if (d.has("diaries") && d.get("diaries").isJsonArray())
            {
                for (JsonElement el : d.getAsJsonArray("diaries"))
                {
                    JsonObject r = el.getAsJsonObject();
                    regions.add(new DiaryRegion(
                        r.has("name") ? r.get("name").getAsString() : "",
                        r.has("easy") && r.get("easy").getAsBoolean(),
                        r.has("medium") && r.get("medium").getAsBoolean(),
                        r.has("hard") && r.get("hard").getAsBoolean(),
                        r.has("elite") && r.get("elite").getAsBoolean()));
                }
            }
            List<String> missing = new ArrayList<>();
            if (d.has("questsMissing") && d.get("questsMissing").isJsonArray())
            {
                for (JsonElement el : d.getAsJsonArray("questsMissing")) missing.add(el.getAsString());
            }
            dq = new DiariesAndQuests(
                d.has("questPoints") ? d.get("questPoints").getAsInt() : 0,
                d.has("questsComplete") ? d.get("questsComplete").getAsInt() : 0,
                d.has("questsTotal") ? d.get("questsTotal").getAsInt() : 0,
                d.has("questCape") && d.get("questCape").getAsBoolean(),
                d.has("diaryCape") && d.get("diaryCape").getAsBoolean(),
                d.has("diaryEasy") ? d.get("diaryEasy").getAsInt() : 0,
                d.has("diaryMedium") ? d.get("diaryMedium").getAsInt() : 0,
                d.has("diaryHard") ? d.get("diaryHard").getAsInt() : 0,
                d.has("diaryElite") ? d.get("diaryElite").getAsInt() : 0,
                regions, missing);
        }
        String accountType = null;
        Double ehb = null;
        if (root.has("player") && root.get("player").isJsonObject())
        {
            JsonObject p = root.getAsJsonObject("player");
            if (p.has("accountType") && !p.get("accountType").isJsonNull()) accountType = p.get("accountType").getAsString();
            if (p.has("ehb") && !p.get("ehb").isJsonNull()) ehb = p.get("ehb").getAsDouble();
        }
        return new PlayerProfile(clogObtained, clogTotal, caCompleted, caTotal, pbs, drops, dq, accountType, ehb);
    }

    /** Create an announcement (admin — needs a key whose owner has manage_announcements/admin). */
    public boolean createAnnouncement(String baseUrl, String apiKey, String clanSlug, String message, boolean pinned)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("message", message);
        payload.addProperty("pinned", pinned);
        return mutateSync("POST", baseUrl + "/clans/" + clanSlug + "/announcements", apiKey, payload);
    }

    /** Edit an announcement's message and/or pinned flag (null = leave unchanged). */
    public boolean updateAnnouncement(String baseUrl, String apiKey, String clanSlug, String id, String message, Boolean pinned)
    {
        JsonObject payload = new JsonObject();
        if (message != null) payload.addProperty("message", message);
        if (pinned != null) payload.addProperty("pinned", pinned.booleanValue());
        return mutateSync("PATCH", baseUrl + "/clans/" + clanSlug + "/announcements/" + id, apiKey, payload);
    }

    public boolean deleteAnnouncement(String baseUrl, String apiKey, String clanSlug, String id)
    {
        return mutateSync("DELETE", baseUrl + "/clans/" + clanSlug + "/announcements/" + id, apiKey, null);
    }

    /** Synchronous POST/PATCH/DELETE returning whether the server accepted it. */
    private boolean mutateSync(String method, String url, String apiKey, JsonObject payload)
    {
        Request.Builder b = new Request.Builder().url(url).header("Authorization", "Bearer " + apiKey);
        if ("DELETE".equals(method)) b.delete();
        else b.method(method, RequestBody.create(JSON, payload != null ? gson.toJson(payload) : "{}"));
        try (Response response = httpClient.newCall(b.build()).execute())
        {
            return response.isSuccessful();
        }
        catch (Exception e)
        {
            log.warn("{} {} failed: {}", method, url, e.getMessage());
            return false;
        }
    }

    /** Active Boss/Skill-of-the-Week race (event + leaderboard). Null when none. */
    public JsonObject fetchActiveEvent(String baseUrl, String apiKey, String clanSlug)
    {
        try
        {
            JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/events/active", apiKey);
            boolean hasActive = root != null && root.has("event") && !root.get("event").isJsonNull();
            boolean hasUpcoming = root != null && root.has("upcoming") && !root.get("upcoming").isJsonNull();
            if (hasActive || hasUpcoming)
            {
                return root;
            }
        }
        catch (Exception e)
        {
            log.debug("active event fetch failed", e);
        }
        return null;
    }

    /** Item ids of every collection-log item (server catalog). Sync; empty set on failure. */
    public java.util.Set<Integer> fetchClogCatalogIds(String baseUrl, String apiKey, String clanSlug)
    {
        java.util.Set<Integer> ids = new java.util.HashSet<>();
        try
        {
            JsonObject root = getSync(baseUrl + "/clans/" + clanSlug + "/collection-log/catalog-ids", apiKey);
            if (root != null && root.has("itemIds"))
            {
                for (com.google.gson.JsonElement el : root.getAsJsonArray("itemIds"))
                {
                    ids.add(el.getAsInt());
                }
            }
        }
        catch (Exception e)
        {
            log.debug("clog catalog ids fetch failed", e);
        }
        return ids;
    }

    /**
     * Live clog quantity bumps from loot events (already-unlocked items only, server-side).
     * items: itemId -> quantity looted this kill.
     */
    public void submitClogIncrements(String baseUrl, String apiKey, String clanSlug,
                                     String rsn, java.util.Map<Integer, Integer> items)
    {
        if (items.isEmpty()) return;
        JsonObject payload = new JsonObject();
        payload.addProperty("rsn", rsn);
        com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
        for (java.util.Map.Entry<Integer, Integer> e : items.entrySet())
        {
            JsonObject item = new JsonObject();
            item.addProperty("itemId", e.getKey());
            item.addProperty("quantity", e.getValue());
            arr.add(item);
        }
        payload.add("items", arr);
        postAsync(baseUrl + "/clans/" + clanSlug + "/collection-log/increment", apiKey, payload, "Clog increment");
    }

    private void postAsync(String url, String apiKey, JsonObject payload, String label)
    {
        postAsync(url, apiKey, payload, label, true);
    }

    /**
     * retryWithoutScreenshot guards a single fallback attempt. A 413 means the body was too large
     * for our API or something in front of it, and in practice that is always the screenshot: it is
     * orders of magnitude bigger than the rest of the payload, and bigger again because it travels
     * base64 inside JSON. The EVENT is what matters, so rather than lose the drop along with the
     * picture, resend it without the image. Unlike Dink we cannot post straight to Discord (the
     * Plugin Hub forbids the plugin holding webhook URLs), so our payload crosses an extra hop with
     * its own size ceiling, and this is the seam where that difference bites.
     */
    private void postAsync(String url, String apiKey, JsonObject payload, String label,
                           boolean retryWithoutScreenshot)
    {
        RequestBody body = RequestBody.create(JSON, gson.toJson(payload));
        Request request = new Request.Builder()
            .url(url)
            .header("Authorization", "Bearer " + apiKey)
            .post(body)
            .build();

        // A screenshot is the only payload big enough to need the patient client.
        final OkHttpClient client = payload.has("screenshot") ? uploadClient : httpClient;
        client.newCall(request).enqueue(new Callback()
        {
            @Override
            public void onFailure(Call call, IOException e)
            {
                log.error("Failed to submit {}", label, e);
            }

            @Override
            public void onResponse(Call call, Response response)
            {
                checkAuth(response.code());
                response.close();
                if (response.isSuccessful())
                {
                    log.debug("{} submitted successfully", label);
                }
                else if (response.code() == 413 && retryWithoutScreenshot && payload.has("screenshot"))
                {
                    JsonObject slim = payload.deepCopy();
                    slim.remove("screenshot");
                    log.warn("{} rejected as too large ({}); resubmitting without the screenshot so the event is still recorded",
                        label, response.code());
                    postAsync(url, apiKey, slim, label + " (no screenshot)", false);
                }
                else
                {
                    log.error("{} submit failed with status: {}", label, response.code());
                }
            }
        });
    }

    /** PUT/DELETE helper for admin mutations (rank overrides). */
    private void mutateAsync(String url, String apiKey, JsonObject payload, String method, String label)
    {
        Request.Builder b = new Request.Builder().url(url).header("Authorization", "Bearer " + apiKey);
        if ("DELETE".equals(method))
        {
            b.delete();
        }
        else
        {
            b.put(RequestBody.create(JSON, gson.toJson(payload == null ? new JsonObject() : payload)));
        }
        httpClient.newCall(b.build()).enqueue(new Callback()
        {
            @Override public void onFailure(Call call, IOException e) { log.error("Failed {}", label, e); }
            @Override public void onResponse(Call call, Response response)
            {
                int code = response.code();
                checkAuth(code);
                response.close();
                if (code >= 200 && code < 300) { log.debug("{} ok", label); }
                else { log.error("{} failed with status {}", label, code); }
            }
        });
    }

    /** Admin: set a member's rank eval override (clog_only / admin_set). Sticky until cleared. */
    public void setRankOverride(String baseUrl, String apiKey, String clanSlug, String rsn,
                                String mode, String assignedRank, String setBy)
    {
        JsonObject payload = new JsonObject();
        payload.addProperty("mode", mode);
        if (assignedRank != null) payload.addProperty("assignedRank", assignedRank);
        if (setBy != null) payload.addProperty("setBy", setBy);
        mutateAsync(baseUrl + "/clans/" + clanSlug + "/rank-overrides/" + encodePath(rsn), apiKey, payload, "PUT", "Set rank override");
    }

    /** Admin: clear a member's rank override → back to default auto-eval. */
    public void clearRankOverride(String baseUrl, String apiKey, String clanSlug, String rsn)
    {
        mutateAsync(baseUrl + "/clans/" + clanSlug + "/rank-overrides/" + encodePath(rsn), apiKey, null, "DELETE", "Clear rank override");
    }
}
