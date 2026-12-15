/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import java.nio.charset.StandardCharsets;
import java.util.*;
import static app.foldcade.thor.SettingFixes.*;

/** Only canonical emulator-written booleans. Never serialize the rest of a config. */
record LaunchIni(Fix fix, byte[] data, String text, List<SettingsIni.Field> fields,
                 int value, int insertion) implements Config {
    // Dolphin inverse bits: missing section, missing answer, missing Enabled, Enabled was true.
    static final int SECTION = 1, ANSWER = 2, ENABLE = 4, OPTED_IN = 8, BOTH_FALSE = 16;
    static boolean validInverse(Fix fix, int inverse) {
        if (fix != ANALYTICS) return inverse == 1;
        return switch (inverse) {
            case SECTION | ANSWER | ENABLE, ANSWER, ENABLE, ANSWER | ENABLE,
                 OPTED_IN, ANSWER | OPTED_IN, BOTH_FALSE -> true;
            default -> false;
        };
    }

    static Config parse(Fix fix, byte[] data, String text, List<SettingsIni.Field> fields,
                        int insertion, boolean hasSection) {
        if (!hasSection) return null;
        String[] values = new String[fix.keys().size()];
        for (var field : fields) values[field.index()] = text.substring(field.start(), field.end());
        if (fix != ANALYTICS) {
            // A false default marker with true is an explicit choice. Mixed pairs are ambiguous.
            if (fix == PSP) return values[0] == null ? null :
                new LaunchIni(fix, data, text, fields, values[0].equals("True") ? 1 : 0, insertion);
            if (fix == DRIVER) {
                // Never chosen (the default marker with no path), or Foldcade's own driver. Nothing else is touched.
                if ("".equals(values[0]) && "true".equals(values[1])) return new LaunchIni(fix, data, text, fields, 1, insertion);
                return values[0] != null && !values[0].isEmpty() && "false".equals(values[1])
                    ? new LaunchIni(fix, data, text, fields, 0, insertion) : null;
            }
            if (values[0] == null || !values[0].equals(values[1])) return null;
            return new LaunchIni(fix, data, text, fields, values[0].equals("true") ? 1 : 0, insertion);
        }
        // Usage statistics turned on without the prompt's answer is the player's opt-in: leave it alone.
        if ("True".equals(values[1]) && !"True".equals(values[0])) return null;
        int inverse = insertion < 0 ? SECTION : 0;
        if (values[0] == null) inverse |= ANSWER;
        if (values[1] == null) inverse |= ENABLE;
        if ("True".equals(values[1])) inverse |= OPTED_IN;
        return new LaunchIni(fix, data, text, fields, "True".equals(values[0]) ? 0 :
            inverse == 0 ? BOTH_FALSE : inverse, insertion);
    }

    boolean declined() {
        return value == 0 && fields.stream().anyMatch(f -> f.index() == 1 &&
            text.substring(f.start(), f.end()).equals("False"));
    }

    @Override public byte[] restore(int inverse, int target) {
        // An answered prompt can also mean the player later opted in.
        if (fix == ANALYTICS && !declined()) return data;
        return Config.super.restore(inverse, target);
    }

    @Override public byte[] edit(int target) {
        if (target == value) return data;
        StringBuilder result = new StringBuilder(text);
        boolean apply = target == 0;
        for (int i = fields.size() - 1; i >= 0; i--) {
            var field = fields.get(i);
            String replacement;
            if (fix == DRIVER) replacement = field.index() == 0 ? (apply ? GpuDrivers.HOKKAIDO_TURNIP.selection() : "")
                : Boolean.toString(!apply);
            else if (fix != ANALYTICS) replacement = fix == PSP ? (apply ? "False" : "True") : Boolean.toString(!apply);
            else if (!apply && (target & (field.index() == 0 ? ANSWER : ENABLE)) != 0) {
                int start = text.lastIndexOf('\n', field.start()) + 1;
                int end = text.indexOf('\n', field.end());
                result.delete(start, end < 0 ? text.length() : end + 1);
                continue;
            } else replacement = (field.index() == 0 ? apply : !apply && (target & OPTED_IN) != 0) ? "True" : "False";
            result.replace(field.start(), field.end(), replacement);
        }
        if (fix == ANALYTICS) {
            String nl = text.contains("\r\n") ? "\r\n" : "\n";
            String header = "[Analytics]" + nl;
            int start = text.startsWith("\ufeff") ? 1 : 0;
            if (apply) {
                String addition = (insertion < 0 ? header : "")
                    + ((value & ANSWER) != 0 ? "PermissionAsked = True" + nl : "")
                    + ((value & ENABLE) != 0 ? "Enabled = False" + nl : "");
                result.insert(insertion < 0 ? start : insertion, addition);
            } else if ((target & SECTION) != 0 && result.indexOf(header) == start) {
                int end = start + header.length();
                if (result.length() == end || result.charAt(end) == '[') result.delete(start, end);
            }
        }
        byte[] bytes = result.toString().getBytes(StandardCharsets.UTF_8);
        return bytes.length <= LIMIT ? bytes : null;
    }
}
