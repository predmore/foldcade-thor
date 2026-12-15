/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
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

    private final boolean flatModeOnly;
    private String flatMode;

    private PreferenceFilter(boolean flatModeOnly) { this.flatModeOnly = flatModeOnly; }

    static byte[] filter(String text, boolean flatModeOnly) throws IOException {
        // Parse the very same decoded characters we checked. A declaration cannot switch encodings.
        if (text.contains("<!DOCTYPE")) throw new IOException("Unsupported preferences");
        PreferenceFilter handler = new PreferenceFilter(flatModeOnly);
        try {
            SAXParserFactory.newInstance().newSAXParser().parse(new InputSource(new StringReader(text)), handler);
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Invalid preferences");
        }
        if (flatModeOnly) {
            String value = handler.flatMode == null ? "" :
                "<boolean name=\"useFlatGameDataPath\" value=\"" + handler.flatMode + "\"/>";
            return ("<map>" + value + "</map>").getBytes(StandardCharsets.UTF_8);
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
        if (flatModeOnly) {
            if (depth == 2 && "useFlatGameDataPath".equals(key)) {
                String value = attrs.getValue("value");
                if (!tag.equals("boolean") || flatMode != null || !("true".equals(value) || "false".equals(value)))
                    throw new SAXException();
                flatMode = value;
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

    @Override public void endElement(String uri, String local, String tag) {
        depth--;
        if (flatModeOnly) return;
        if (skip > 0) skip--;
        else out.append("</").append(tag).append('>');
    }

    @Override public void characters(char[] data, int start, int length) {
        if (!flatModeOnly && skip == 0) escape(new String(data, start, length));
    }

    private void escape(String value) {
        out.append(value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;").replace("\r", "&#13;").replace("\n", "&#10;").replace("\t", "&#9;"));
    }
}
