/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.app.Activity;
import android.content.ComponentName;
import android.content.ClipData;
import android.net.Uri;
import android.content.Intent;
import android.os.Bundle;
import android.provider.DocumentsContract;

public final class LinkSavesActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        ComponentName caller = getCallingActivity();
        if (caller == null || !CallerAuth.allowed(this, caller.getPackageName(), null)) {
            cancel("not_allowed");
            return;
        }
        SaveWire.Link link;
        try { link = SaveWire.link(getIntent().getStringExtra("root"), getIntent().getStringArrayExtra("roots")); }
        catch (SecurityException e) { cancel("unknown_root"); return; }
        DeviceController controller = DeviceController.get(this);
        controller.submit(() -> {
            boolean granted = "granted".equals(controller.root.probe(false));
            boolean available = granted && link.available(
                SavePath.base(SaveRules.LEGACY).installed(this), () -> controller.saves.available(this));
            runOnUiThread(() -> {
                if (!granted) { cancel("no_root"); return; }
                if (!available) { cancel("not_installed"); return; }
                Intent result = new Intent().setData(uri(link.trees().get(0))).addFlags(SaveWire.FLAGS);
                if (link.clip()) {
                    ClipData clip = ClipData.newRawUri("Saves", result.getData());
                    for (int i = 1; i < link.trees().size(); i++) clip.addItem(new ClipData.Item(uri(link.trees().get(i))));
                    result.setClipData(clip);
                }
                setResult(RESULT_OK, result);
                finish();
            });
            return null;
        });
    }
    private Uri uri(String root) {
        return DocumentsContract.buildTreeDocumentUri(getPackageName() + ".saves", root);
    }
    private void cancel(String reason) {
        setResult(RESULT_CANCELED, new Intent().putExtra("error", reason));
        finish();
    }
}
