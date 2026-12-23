package com.droplogger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Bingo bank check. Before a bingo starts, members must hold none of a short list of items that
 * could be stockpiled and opened during the event (reward caskets, loot sacks...). The server
 * sends that list by item name and says when the check is open. When the member opens their bank
 * while it is open, the plugin counts ONLY the listed items in the bank, inventory and worn
 * equipment and reports those counts. Nothing else about the bank leaves the client.
 *
 * Immutable; a new one replaces the old on every fetch or report.
 */
final class BankCheck
{
    static final class Rule
    {
        final String key;
        final String label;
        final List<String> names;    // exact item names, lower case
        final List<String> prefixes; // item-name prefixes, lower case
        final boolean manual;        // not an item: an admin checks it by hand
        final String note;

        Rule(String key, String label, List<String> names, List<String> prefixes, boolean manual, String note)
        {
            this.key = key;
            this.label = label;
            this.names = names;
            this.prefixes = prefixes;
            this.manual = manual;
            this.note = note;
        }

        boolean matches(String itemName)
        {
            if (manual || itemName == null) return false;
            String n = itemName.trim().toLowerCase(Locale.ROOT);
            if (n.isEmpty()) return false;
            if (names.contains(n)) return true;
            for (String p : prefixes)
            {
                if (!p.isEmpty() && n.startsWith(p)) return true;
            }
            return false;
        }
    }

    static final class Found
    {
        final String label;
        final String name;
        final int itemId;
        final long qty;

        Found(String label, String name, int itemId, long qty)
        {
            this.label = label;
            this.name = name;
            this.itemId = itemId;
            this.qty = qty;
        }
    }

    final String eventId;
    final String eventName;
    final Instant opensAt;  // null when the server sent none
    final Instant closesAt;
    final List<Rule> rules;
    /** "pass", "fail", or null when this account has not been checked yet. */
    final String status;
    final List<Found> found;
    final Instant checkedAt;
    /** "plugin" or "admin" (an admin checked by hand), null when not checked. */
    final String source;

    BankCheck(String eventId, String eventName, Instant opensAt, Instant closesAt, List<Rule> rules,
              String status, List<Found> found, Instant checkedAt, String source)
    {
        this.eventId = eventId;
        this.eventName = eventName;
        this.opensAt = opensAt;
        this.closesAt = closesAt;
        this.rules = rules;
        this.status = status;
        this.found = found;
        this.checkedAt = checkedAt;
        this.source = source;
    }

    /** Decided here from the times, not from a flag, so the check opens on time between polls. */
    boolean isOpen(Instant now)
    {
        return opensAt != null && closesAt != null && !now.isBefore(opensAt) && now.isBefore(closesAt);
    }

    boolean isClosed(Instant now)
    {
        return closesAt != null && !now.isBefore(closesAt);
    }

    Rule ruleFor(String itemName)
    {
        for (Rule r : rules)
        {
            if (r.matches(itemName)) return r;
        }
        return null;
    }

    /** Add one stack to a running tally (keyed by item name, so bank + inventory add up). */
    void tally(Map<String, Found> into, String itemName, int itemId, long qty)
    {
        if (qty <= 0) return;
        Rule r = ruleFor(itemName);
        if (r == null) return;
        String key = itemName.trim().toLowerCase(Locale.ROOT);
        Found have = into.get(key);
        into.put(key, new Found(r.label, itemName.trim(), have != null ? have.itemId : itemId, (have != null ? have.qty : 0) + qty));
    }

    static Map<String, Found> newTally()
    {
        return new TreeMap<>();
    }

    /** Stable text for "is this the same result I already reported". */
    static String signature(Collection<Found> found)
    {
        StringBuilder sb = new StringBuilder();
        for (Found f : found)
        {
            sb.append(f.name.toLowerCase(Locale.ROOT)).append('x').append(f.qty).append(';');
        }
        return sb.toString();
    }

    /**
     * Parse a GET (window + rules + you) or a POST reply (window + you, no rules: the previous
     * check's rules and event name carry over). Never throws; null when there is nothing usable.
     */
    static BankCheck parse(String eventId, JsonObject root, BankCheck previous)
    {
        if (root == null) return null;
        try
        {
            List<Rule> rules = new ArrayList<>();
            if (root.has("rules") && root.get("rules").isJsonArray())
            {
                for (JsonElement el : root.getAsJsonArray("rules"))
                {
                    if (!el.isJsonObject()) continue;
                    JsonObject o = el.getAsJsonObject();
                    String key = str(o, "key");
                    String label = str(o, "label");
                    if (key == null || label == null) continue;
                    rules.add(new Rule(key, label, lowerList(o, "names"), lowerList(o, "prefixes"),
                        o.has("manual") && o.get("manual").isJsonPrimitive() && o.get("manual").getAsBoolean(), str(o, "note")));
                }
            }
            else if (previous != null)
            {
                rules.addAll(previous.rules);
            }

            String status = null;
            List<Found> found = new ArrayList<>();
            Instant checkedAt = null;
            String source = null;
            if (root.has("you") && root.get("you").isJsonObject())
            {
                JsonObject you = root.getAsJsonObject("you");
                String s = str(you, "status");
                if ("pass".equals(s) || "fail".equals(s)) status = s;
                checkedAt = instant(str(you, "checkedAt"));
                source = str(you, "source");
                if (you.has("found") && you.get("found").isJsonArray())
                {
                    for (JsonElement el : you.getAsJsonArray("found"))
                    {
                        if (!el.isJsonObject()) continue;
                        JsonObject o = el.getAsJsonObject();
                        String name = str(o, "name");
                        if (name == null) continue;
                        String label = str(o, "label");
                        found.add(new Found(label != null ? label : name, name, (int) num(o, "itemId"), (long) num(o, "qty")));
                    }
                }
            }

            String eventName = str(root, "eventName");
            if (eventName == null && previous != null) eventName = previous.eventName;
            return new BankCheck(eventId, eventName, instant(str(root, "opensAt")), instant(str(root, "closesAt")),
                Collections.unmodifiableList(rules), status, Collections.unmodifiableList(found), checkedAt, source);
        }
        catch (Exception ex)
        {
            return null;
        }
    }

    /** The JSON body of a report: only the listed items that were found, with counts. */
    static JsonObject reportBody(String rsn, Collection<Found> found)
    {
        JsonObject body = new JsonObject();
        body.addProperty("rsn", rsn);
        body.addProperty("bankSeen", true);
        JsonArray arr = new JsonArray();
        for (Found f : found)
        {
            JsonObject o = new JsonObject();
            o.addProperty("name", f.name);
            if (f.itemId > 0) o.addProperty("itemId", f.itemId);
            o.addProperty("qty", f.qty);
            arr.add(o);
        }
        body.add("found", arr);
        return body;
    }

    private static List<String> lowerList(JsonObject o, String key)
    {
        List<String> out = new ArrayList<>();
        if (o.has(key) && o.get(key).isJsonArray())
        {
            for (JsonElement el : o.getAsJsonArray(key))
            {
                if (el.isJsonPrimitive()) out.add(el.getAsString().trim().toLowerCase(Locale.ROOT));
            }
        }
        return out;
    }

    private static String str(JsonObject o, String key)
    {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    private static double num(JsonObject o, String key)
    {
        try
        {
            return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsDouble() : 0;
        }
        catch (Exception ex)
        {
            return 0;
        }
    }

    private static Instant instant(String iso)
    {
        if (iso == null) return null;
        try
        {
            return Instant.parse(iso);
        }
        catch (Exception ex)
        {
            return null;
        }
    }
}
