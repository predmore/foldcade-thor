/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** Re-emit preferences without comments, processing instructions or private subtrees. */
final class PreferenceFilter extends DefaultHandler {
    private final StringBuilder out = new StringBuilder();
    private int depth, skip;

    private final boolean mupen;
    private final Set<String> seen = new HashSet<>();
    private String stringKey;
    private final StringBuilder value = new StringBuilder();

    private final boolean poke;
    private PreferenceFilter(boolean mupen, boolean poke) { this.mupen = mupen; this.poke = poke; }

    static byte[] filter(String text, boolean mupen) throws IOException {
        return filter(text, mupen, false);
    }

    static byte[] filter(String text, boolean mupen, boolean poke) throws IOException {
        // Parse the very same decoded characters we checked. A declaration cannot switch encodings.
        if (text.contains("<!DOCTYPE")) throw new IOException("Unsupported preferences");
        PreferenceFilter handler = new PreferenceFilter(mupen, poke);
        try {
            SAXParserFactory.newInstance().newSAXParser().parse(new InputSource(new StringReader(text)), handler);
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Invalid preferences");
        }
        byte[] bytes = handler.out.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > SettingFixes.LIMIT) throw new IOException("Oversize preferences");
        return bytes;
    }

    @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
        throw new SAXException();
    }

    @Override public void startElement(String uri, String local, String tag, Attributes attrs) throws SAXException {
        if (++depth > 32 || depth == 1 && !tag.equals("map")) throw new SAXException();
        String key = attrs.getValue("name");
        if (mupen || poke) {
            if (depth == 1) out.append("<map>");
            if (stringKey != null) throw new SAXException();
            if (depth != 2 || key == null) return;
            if (poke) {
                if (key.equals("cloud_sync_saves")) {
                    String flag = attrs.getValue("value");
                    if (!tag.equals("boolean") || !seen.add(key) || !("true".equals(flag) || "false".equals(flag)))
                        throw new SAXException();
                    out.append("<boolean name=\"cloud_sync_saves\" value=\"").append(flag).append("\"/>");
                } else if (key.equals("saves_dir_override") || key.equals("extra_save_dirs") || key.startsWith("romsavedir_")) {
                    if (!tag.equals("string") || !seen.add(key)) throw new SAXException();
                    stringKey = key;
                    value.setLength(0);
                }
                return;
            }
            switch (key) {
                case "useFlatGameDataPath" -> {
                    String flag = attrs.getValue("value");
                    if (!tag.equals("boolean") || !seen.add(key) || !("true".equals(flag) || "false".equals(flag)))
                        throw new SAXException();
                    out.append("<boolean name=\"useFlatGameDataPath\" value=\"").append(flag).append("\"/>");
                }
                case "gameDataStorageType", "gameDataStoragePath" -> {
                    if (!tag.equals("string") || !seen.add(key)) throw new SAXException();
                    stringKey = key;
                    value.setLength(0);
                }
            }
            return;
        }
        if (skip > 0 || key != null && SaveSettings.SECRET.matcher(key).find()) {
            if (depth == 1) throw new SAXException();
            skip++;
            return;
        }
        out.append('<').append(tag);
        for (int i = 0; i < attrs.getLength(); i++) {
            out.append(' ').append(attrs.getQName(i)).append("=\"");
            escape(attrs.getValue(i));
            out.append('"');
        }
        out.append('>');
    }

    @Override public void endElement(String uri, String local, String tag) throws SAXException {
        depth--;
        if (mupen || poke) {
            if (depth == 0) out.append("</map>");
            if (stringKey != null) {
                String text = value.toString();
                if (poke) {
                    String[] paths = "extra_save_dirs".equals(stringKey) ? text.split("\n") : new String[]{text};
                    for (String path : paths) {
                        if (!path.isBlank() && !(path.startsWith("/") && folder(path))) throw new SAXException();
                    }
                } else if ("gameDataStorageType".equals(stringKey)
                        ? !("internal".equals(text) || "external".equals(text)) : !folder(text)) {
                    throw new SAXException();
                }
                out.append("<string name=\"");
                escape(stringKey);
                out.append("\">");
                escape(text);
                out.append("</string>");
                stringKey = null;
            }
            return;
        }
        if (skip > 0) skip--;
        else out.append("</").append(tag).append('>');
    }

    @Override public void characters(char[] data, int start, int length) {
        if (stringKey != null) value.append(data, start, length);
        else if (!mupen && !poke && skip == 0) escape(new String(data, start, length));
    }

    private static boolean folder(String text) {
        if (text.isEmpty() || text.length() > 4096) return false;
        String path = text;
        if (!text.startsWith("/")) {
            URI uri;
            try { uri = URI.create(text); }
            catch (IllegalArgumentException e) { return false; }
            if (uri.getQuery() != null || uri.getFragment() != null) return false;
            if ("content".equals(uri.getScheme())) {
                if (uri.getRawAuthority() == null || !uri.getRawAuthority().matches("[a-zA-Z0-9._-]+")
                        || uri.getRawPath() == null || !uri.getRawPath().matches("/tree/[^/]+")) return false;
            } else if (!"file".equals(uri.getScheme()) || uri.getAuthority() != null) return false;
            path = uri.getPath();
        }
        if (path == null || !path.startsWith("/") || path.startsWith("//") || path.contains("\\")
                || path.codePoints().anyMatch(Character::isISOControl)) return false;
        for (String part : path.split("/"))
            if (part.equals(".") || part.equals("..")) return false;
        return true;
    }

    private void escape(String value) {
        out.append(value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("\r", "&#13;").replace("\n", "&#10;").replace("\t", "&#9;"));
    }
}
