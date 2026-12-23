package com.droplogger;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.List;
import java.util.Map;
import org.apache.commons.text.StringEscapeUtils;

/**
 * Keeping server and user text from ever being read as markup by Swing.
 *
 * Two different holes, two tools:
 *
 * esc: for text placed INSIDE an html string the plugin builds itself.
 *
 * defang: for text handed to a label, button or tooltip as-is. Swing renders any such string as
 * HTML when the string itself begins with "<html>", and HTML in Swing can load a remote image. A
 * team, event or item name that began that way would make every viewer's client contact a host of
 * the writer's choosing. Every response is passed through defang as it is parsed, so no label
 * anywhere has to remember to do it.
 */
final class Html
{
    private Html() { }

    static String esc(String s)
    {
        return s == null ? "" : StringEscapeUtils.escapeHtml4(s);
    }

    /** The same text, unless it would be read as HTML: then its opening bracket is swapped for a
     *  look-alike so it shows as typed. Leading whitespace counts, because callers often trim. */
    static String plain(String s)
    {
        if (s == null) return null;
        int i = 0;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        if (s.regionMatches(true, i, "<html", 0, 5))
        {
            return s.substring(0, i) + '\u2039' + s.substring(i + 1);
        }
        return s;
    }

    /** Applies plain() to every string in a parsed response, in place. Returns its argument. */
    static <T extends JsonElement> T defang(T el)
    {
        if (el == null) return null;
        if (el.isJsonObject())
        {
            for (Map.Entry<String, JsonElement> e : el.getAsJsonObject().entrySet())
            {
                e.setValue(defangValue(e.getValue()));
            }
        }
        else if (el.isJsonArray())
        {
            JsonArray arr = el.getAsJsonArray();
            for (int i = 0; i < arr.size(); i++)
            {
                arr.set(i, defangValue(arr.get(i)));
            }
        }
        return el;
    }

    private static JsonElement defangValue(JsonElement v)
    {
        if (v == null) return null;
        if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isString())
        {
            String s = v.getAsString();
            String p = plain(s);
            return p.equals(s) ? v : new JsonPrimitive(p);
        }
        return defang(v);
    }

    /** The same for data read back as plain maps and lists (the on-disk caches). In place. */
    @SuppressWarnings("unchecked")
    static <T> T defangTree(T node)
    {
        if (node instanceof Map)
        {
            for (Map.Entry<Object, Object> e : ((Map<Object, Object>) node).entrySet())
            {
                Object v = e.getValue();
                if (v instanceof String) e.setValue(plain((String) v));
                else defangTree(v);
            }
        }
        else if (node instanceof List)
        {
            List<Object> list = (List<Object>) node;
            for (int i = 0; i < list.size(); i++)
            {
                Object v = list.get(i);
                if (v instanceof String) list.set(i, plain((String) v));
                else defangTree(v);
            }
        }
        return node;
    }
}
