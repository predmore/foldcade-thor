/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.content.Intent;
import java.util.*;

/** Keep the single-root grant and status reply stable for pre-0.4 hosts. */
final class SaveWire {
    static final int FLAGS = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION;
    record Link(List<String> roots, List<String> trees, boolean clip) {
        boolean available(boolean hokkaidoInstalled, java.util.function.Supplier<SaveSession.Available> discovery) {
            if (roots.contains(SavePath.HOKKAIDO) && !hokkaidoInstalled) return false;
            return roots.stream().allMatch(SavePath.HOKKAIDO::equals)
                || Arrays.asList(discovery.get().roots()).containsAll(roots);
        }
    }
    static Link link(String single, String[] requested) {
        String[] roots = requested == null ? new String[]{single} : requested;
        if (roots.length == 0 || roots.length > 3) throw new SecurityException("Unknown save root");
        List<String> trees = new ArrayList<>();
        for (String root : roots) trees.add(SavePath.tree(root));
        return new Link(List.of(roots), trees, requested != null);
    }
    static SavePath scope(SavePath base, String document, String title) {
        SavePath scope = document == null ? base : SavePath.parse(document);
        if (document != null && (scope.unit() == null || !scope.pkg().equals(base.pkg()))
                || title != null && !SavePath.validTitle(title)) throw new IllegalArgumentException();
        new SaveSession.Request(SaveSession.Op.STATUS, scope, title == null ? "" : title);
        return scope;
    }
    static Map<String, Object> status(boolean legacy, String root, boolean installed, SaveBusy b, boolean title) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("ok", true);
        fields.put("root", root);
        fields.put("installed", installed);
        fields.put("running", b.running());
        if (b.title() != null) fields.put("runningTitle", b.title());
        if (title) fields.put("titleBusy", b.locked() || b.journal());
        fields.put("journal", b.journal());
        if (!legacy) {
            fields.put("game", b.game());
            fields.put("open", b.open());
            fields.put("activity", b.activity());
        }
        return fields;
    }
}
