/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.SAXParserFactory;
import org.json.JSONObject;
import org.xml.sax.*;
import org.xml.sax.helpers.DefaultHandler;

import static app.foldcade.thor.SettingFixes.*;

/** Validate with SAX. Keep offsets into the original text so even Android's escaping survives. */
record PrefsXml(byte[] data, String text, String key, int value, int start, int end,
                int valueStart, boolean shadowed) implements Config {
    static final int EMPTY_MAP = -3;
    private static final Pattern VALUE = Pattern.compile("\\svalue\\s*=\\s*(['\"])(true|false)\\1");

    static boolean defaultSwapSave(byte[] bytes, String title) {
        if (bytes.length > LIMIT) throw new IllegalArgumentException("Oversized preferences");
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            return !validate(null, text).names.contains("folder_save_" + title);
        } catch (Exception invalid) { throw new IllegalArgumentException("Invalid preferences", invalid); }
    }

    static boolean defaultFlycastHome(byte[] bytes) {
        if (bytes.length > LIMIT) return false;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            Handler h = validate(FLYCAST, text);
            return ("/storage/emulated/0/Android/data/com.flycast.emulator/files").equals(h.home);
        } catch (Exception invalid) { return false; }
    }

    private static Handler validate(Fix fix, String text) throws Exception {
        // Never pass a DTD to a parser, even on Android versions without SAX feature switches.
        if (text.contains("<!DOCTYPE") || text.contains("<![CDATA[") || text.indexOf('<') < 0)
            throw new SAXException();
        Handler h = new Handler(fix, text);
        SAXParserFactory.newInstance().newSAXParser().parse(new InputSource(new StringReader(text)), h);
        return h;
    }

    static PrefsXml parse(Fix fix, byte[] data, String text) {
        try {
            Handler h = validate(fix, text);
            if (h.start < 0) {
                if (h.emptyMap) h.start = text.indexOf("/>", h.root);
                else h.start = h.close;
                h.end = h.start + (h.emptyMap ? 2 : 0);
                h.value = fix == ARMS ? 0 : h.emptyMap ? EMPTY_MAP : -1;
            }
            return new PrefsXml(data, text, fix.keys().get(0), h.value, h.start, h.end, h.valueStart, h.shadowed());
        } catch (Exception invalid) { return null; }
    }

    public byte[] edit(int target) {
        if (value == target || (valueStart == 0 && value == 0)) return data;
        int from = start, to = end;
        String replacement;
        if (target == -1 || target == EMPTY_MAP) {
            replacement = "";
            if (target == EMPTY_MAP && text.substring(0, start).matches("(?s).*<map\\s*>")
                    && text.startsWith("</map>", end)) {
                from--;
                to += 6;
                replacement = "/>";
            }
        } else if (value < 0) {
            replacement = "<boolean name=\"" + key + "\" value=\"false\" />";
            if (value == EMPTY_MAP) replacement = ">" + replacement + "</map>";
        } else {
            from = valueStart;
            to = from + (value == 1 ? 4 : 5);
            replacement = target == 1 ? "true" : "false";
        }
        byte[] bytes = (text.substring(0, from) + replacement + text.substring(to)).getBytes(StandardCharsets.UTF_8);
        return bytes.length <= LIMIT ? bytes : null;
    }

    private static final class Handler extends DefaultHandler {
        final Fix fix;
        final String text;
        final Set<String> names = new HashSet<>();
        int depth, cursor, root, close, value, start = -1, end, valueStart;
        boolean emptyMap, global, set;
        final boolean[] closed = new boolean[3];
        StringBuilder game, directory;
        String home;
        JSONObject defaults = new JSONObject();
        final List<JSONObject> overrides = new ArrayList<>();

        boolean shadowed() throws SAXException {
            String filename = "memoryCardSlot1Filename", enabled = "memoryCardSlot1Enabled";
            String card = defaults.optString(filename, "mcd001.ps2");
            boolean on = defaults.optBoolean(enabled, true);
            for (JSONObject override : overrides) {
                if (override.has(filename) && !card.equals(override.opt(filename))) return true;
                if (override.has(enabled) && !Boolean.valueOf(on).equals(override.opt(enabled))) return true;
            }
            return false;
        }

        Handler(Fix fix, String text) { this.fix = fix; this.text = text; }

        // SAX location units differ across Android and the JDK. Walk the same tags in lockstep.
        int nextTag() throws SAXException {
            while (true) {
                int pos = text.indexOf('<', cursor);
                if (pos < 0) throw new SAXException();
                if (text.startsWith("<!--", pos)) cursor = text.indexOf("-->", pos) + 3;
                else if (text.startsWith("<?", pos)) cursor = text.indexOf("?>", pos) + 2;
                else {
                    cursor = pos + 1;
                    char quote = 0;
                    while (cursor < text.length()) {
                        char c = text.charAt(cursor++);
                        if (quote != 0) {
                            if (c == quote) quote = 0;
                        } else if (c == '\'' || c == '"') quote = c;
                        else if (c == '>') break;
                    }
                    return pos;
                }
                if (cursor <= pos) throw new SAXException();
            }
        }

        @Override public void startElement(String uri, String local, String tag, Attributes attrs) throws SAXException {
            int pos = nextTag();
            if (!text.startsWith("<" + tag, pos)) throw new SAXException();
            if (depth >= closed.length) throw new SAXException();
            closed[depth] = text.charAt(cursor - 2) == '/';
            if (++depth == 1) {
                if (!tag.equals("map") || attrs.getLength() != 0) throw new SAXException();
                root = pos;
                emptyMap = closed[0];
                return;
            }
            if (depth == 3 && set && tag.equals("string")) return;
            String name = attrs.getValue("name");
            if (depth != 2 || name == null || !names.add(name)) throw new SAXException();
            set = tag.equals("set");
            global = name.equals("config.global");
            if (fix == null) return; // Only collect the preference names.
            if (fix == FLYCAST) {
                if (name.equals("home_directory")) {
                    if (!tag.equals("string")) throw new SAXException();
                    directory = new StringBuilder();
                }
                return;
            }
            if (fix == ARMS && (global || name.startsWith("config.game."))) {
                if (!tag.equals("string")) throw new SAXException();
                game = new StringBuilder();
            }
            if (!fix.keys().get(0).equals(name)) return;
            Matcher m = VALUE.matcher(text).region(pos, cursor);
            if (!tag.equals("boolean") || attrs.getLength() != 2 || !m.find()
                    || !m.group(2).equals(attrs.getValue("value"))) throw new SAXException();
            start = pos;
            valueStart = m.start(2);
            value = m.group(2).equals("true") ? 1 : 0;
        }

        @Override public void characters(char[] ch, int offset, int length) throws SAXException {
            if (directory != null) directory.append(ch, offset, length);
            if (game != null) game.append(ch, offset, length);
            if (depth == 1 && !new String(ch, offset, length).trim().isEmpty()) throw new SAXException();
        }

        @Override public void endElement(String uri, String local, String tag) throws SAXException {
            if (!closed[depth - 1]) {
                close = nextTag();
                if (!text.startsWith("</" + tag, close)) throw new SAXException();
            }
            if (depth == 2) {
                if (directory != null) {
                    home = directory.toString();
                    directory = null;
                }
                if (start >= 0 && end == 0) end = cursor;
                if (game != null) {
                    try {
                        JSONObject json = new JSONObject(game.toString());
                        if (global) defaults = json;
                        else overrides.add(json);
                    } catch (Exception invalid) { throw new SAXException(); }
                    game = null;
                }
            }
            depth--;
        }
    }
}
