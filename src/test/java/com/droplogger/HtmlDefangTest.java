package com.droplogger;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.swing.JLabel;
import javax.swing.plaf.basic.BasicHTML;
import org.junit.Test;
import static org.junit.Assert.*;

public class HtmlDefangTest
{
    private static final String EVIL = "<html><img src=http://example.invalid/x.png>";

    @Test
    public void ordinaryTextIsLeftAlone()
    {
        assertEquals("Zezima", Html.plain("Zezima"));
        assertEquals("1 < 2 <b>", Html.plain("1 < 2 <b>"));
        assertNull(Html.plain(null));
    }

    @Test
    public void textThatSwingWouldRenderAsHtmlNoLongerDoes()
    {
        assertTrue(BasicHTML.isHTMLString(EVIL));
        for (String s : new String[] { EVIL, "<HTML>x", "  <html>x", "<hTmL><body>" })
        {
            String safe = Html.plain(s);
            assertFalse(s, BasicHTML.isHTMLString(safe));
            assertFalse(s, BasicHTML.isHTMLString(safe.trim()));
            assertNull(new JLabel(safe.trim()).getClientProperty(BasicHTML.propertyKey));
        }
    }

    @Test
    public void everyStringInAResponseIsCovered()
    {
        JsonObject root = new Gson().fromJson(
            "{\"event\":{\"name\":\"" + EVIL.replace("\"", "\\\"") + "\",\"teams\":[{\"name\":\"<html>Red\",\"members\":[\"<HTML>a\",\"Bob\"]}]},\"n\":3,\"ok\":true,\"none\":null}",
            JsonObject.class);
        Html.defang(root);
        JsonObject event = root.getAsJsonObject("event");
        assertFalse(BasicHTML.isHTMLString(event.get("name").getAsString()));
        JsonObject team = event.getAsJsonArray("teams").get(0).getAsJsonObject();
        assertFalse(BasicHTML.isHTMLString(team.get("name").getAsString()));
        assertFalse(BasicHTML.isHTMLString(team.getAsJsonArray("members").get(0).getAsString()));
        assertEquals("Bob", team.getAsJsonArray("members").get(1).getAsString());
        assertEquals(3, root.get("n").getAsInt());
        assertNull(Html.defang((JsonObject) null));
    }

    @Test
    public void cachesReadFromDiskAreCoveredToo()
    {
        Map<String, Object> cache = new HashMap<>();
        List<Object> rows = new ArrayList<>();
        Map<String, Object> row = new HashMap<>();
        row.put("item", EVIL);
        row.put("qty", 2.0);
        rows.add(row);
        rows.add("<html>x");
        cache.put("rows", rows);
        cache.put("title", EVIL);
        Html.defangTree(cache);
        assertFalse(BasicHTML.isHTMLString((String) cache.get("title")));
        assertFalse(BasicHTML.isHTMLString((String) row.get("item")));
        assertFalse(BasicHTML.isHTMLString((String) rows.get(1)));
        assertEquals(2.0, row.get("qty"));
    }
}
