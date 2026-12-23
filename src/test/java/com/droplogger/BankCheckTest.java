package com.droplogger;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.*;

public class BankCheckTest
{
    private static final String RULES = "\"rules\":["
        + "{\"key\":\"clue_caskets\",\"label\":\"Clue scroll caskets\",\"names\":[],\"prefixes\":[\"reward casket\"]},"
        + "{\"key\":\"unsired\",\"label\":\"Unsired\",\"names\":[\"unsired\"],\"prefixes\":[]},"
        + "{\"key\":\"petes\",\"label\":\"Petrified Pete's Ore Shop points\",\"names\":[],\"prefixes\":[],\"manual\":true,\"note\":\"by hand\"}]";

    private static BankCheck parse(String youJson)
    {
        String json = "{\"eventName\":\"SWB27\",\"open\":true,\"opensAt\":\"2027-01-08T16:00:00.000Z\",\"closesAt\":\"2027-01-08T17:00:00.000Z\","
            + RULES + ",\"you\":" + youJson + "}";
        return BankCheck.parse("ev1", new Gson().fromJson(json, JsonObject.class), null);
    }

    private static List<String> texts(BankCheck bc, String error, String now)
    {
        List<String> out = new ArrayList<>();
        for (Object[] line : ClanPanel.bankCheckLines(bc, error, Instant.parse(now), true)) out.add((String) line[0]);
        return out;
    }

    @Test
    public void withTheSettingOffTheSectionAsksForIt()
    {
        List<String> out = new ArrayList<>();
        for (Object[] line : ClanPanel.bankCheckLines(parse("null"), null, Instant.parse("2027-01-08T16:30:00Z"), false)) out.add((String) line[0]);
        assertEquals("The bank check is open.", out.get(0));
        assertTrue(out.get(1).contains("turn on Bingo Bank Check"));
    }

    @Test
    public void theWindowIsDecidedFromTheTimes()
    {
        BankCheck bc = parse("null");
        assertFalse(bc.isOpen(Instant.parse("2027-01-08T15:59:59Z")));
        assertTrue(bc.isOpen(Instant.parse("2027-01-08T16:00:00Z")));
        assertTrue(bc.isOpen(Instant.parse("2027-01-08T16:59:59Z")));
        assertFalse(bc.isOpen(Instant.parse("2027-01-08T17:00:00Z")));
        assertTrue(bc.isClosed(Instant.parse("2027-01-08T17:00:00Z")));
        assertNull(bc.status);
    }

    @Test
    public void itemsMatchByNameOrPrefixAndManualRulesNeverMatch()
    {
        BankCheck bc = parse("null");
        assertEquals("clue_caskets", bc.ruleFor("Reward casket (elite)").key);
        assertEquals("unsired", bc.ruleFor("UNSIRED").key);
        assertNull(bc.ruleFor("Casket"));
        assertNull(bc.ruleFor("Petrified Pete's Ore Shop points"));
        assertNull(bc.ruleFor(null));
    }

    @Test
    public void theTallyAddsBankAndInventoryAndIgnoresEverythingElse()
    {
        BankCheck bc = parse("null");
        Map<String, BankCheck.Found> found = BankCheck.newTally();
        bc.tally(found, "Reward casket (hard)", 20544, 2);
        bc.tally(found, "Reward casket (hard)", 20544, 3);
        bc.tally(found, "Abyssal whip", 4151, 1);
        bc.tally(found, "Unsired", 13273, 0);
        assertEquals(1, found.size());
        BankCheck.Found f = found.values().iterator().next();
        assertEquals(5, f.qty);
        assertEquals("Clue scroll caskets", f.label);

        JsonObject body = BankCheck.reportBody("BlG WOODY", found.values());
        assertTrue(body.get("bankSeen").getAsBoolean());
        assertEquals(1, body.getAsJsonArray("found").size());
        assertEquals("Reward casket (hard)", body.getAsJsonArray("found").get(0).getAsJsonObject().get("name").getAsString());
        assertEquals("reward casket (hard)x5;", BankCheck.signature(found.values()));
    }

    @Test
    public void aReportReplyKeepsTheRulesItWasSentWith()
    {
        BankCheck before = parse("null");
        JsonObject reply = new Gson().fromJson("{\"open\":true,\"opensAt\":\"2027-01-08T16:00:00.000Z\",\"closesAt\":\"2027-01-08T17:00:00.000Z\","
            + "\"you\":{\"rsn\":\"BlG WOODY\",\"status\":\"fail\",\"source\":\"plugin\",\"checkedAt\":\"2027-01-08T16:05:00.000Z\","
            + "\"found\":[{\"ruleKey\":\"unsired\",\"label\":\"Unsired\",\"name\":\"Unsired\",\"itemId\":13273,\"qty\":2}]}}", JsonObject.class);
        BankCheck after = BankCheck.parse("ev1", reply, before);
        assertEquals("fail", after.status);
        assertEquals(3, after.rules.size());
        assertEquals("SWB27", after.eventName);
        assertEquals(2, after.found.get(0).qty);
    }

    @Test
    public void theSectionSaysWhatToDoInEveryState()
    {
        BankCheck none = parse("null");
        assertTrue(texts(none, null, "2027-01-08T12:00:00Z").get(0).startsWith("Opens "));
        assertEquals("Open your bank now to be checked.", texts(none, null, "2027-01-08T16:30:00Z").get(0));
        assertEquals("Not checked", texts(none, null, "2027-01-08T18:00:00Z").get(0));

        BankCheck pass = parse("{\"status\":\"pass\",\"source\":\"plugin\",\"found\":[]}");
        assertEquals("Passed", texts(pass, null, "2027-01-08T16:30:00Z").get(0));

        BankCheck fail = parse("{\"status\":\"fail\",\"source\":\"plugin\",\"found\":[{\"label\":\"Unsired\",\"name\":\"Unsired\",\"itemId\":13273,\"qty\":2}]}");
        List<String> lines = texts(fail, "That account is not linked to your key.", "2027-01-08T16:30:00Z");
        assertEquals("Not passed", lines.get(0));
        assertTrue(lines.contains("2 x Unsired"));
        assertTrue(lines.contains("Use or get rid of them, then open your bank again to re-check."));
        assertTrue(lines.contains("Not recorded: That account is not linked to your key."));
        assertTrue(lines.contains("You must hold none of: Clue scroll caskets, Unsired."));
        assertTrue(lines.contains("Checked by an admin, not by the plugin: Petrified Pete's Ore Shop points."));
        assertTrue(texts(fail, null, "2027-01-08T18:00:00Z").contains("The check has closed. Speak to an admin."));
    }

    @Test
    public void badJsonIsNoCheckAtAll()
    {
        assertNull(BankCheck.parse("ev1", null, null));
        BankCheck odd = BankCheck.parse("ev1", new Gson().fromJson("{\"opensAt\":\"nope\"}", JsonObject.class), null);
        assertNotNull(odd);
        assertFalse(odd.isOpen(Instant.now()));
    }
}
