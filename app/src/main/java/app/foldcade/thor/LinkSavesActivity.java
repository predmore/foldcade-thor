/* SPDX-License-Identifier: Apache-2.0 */
package app.foldcade.thor;

import android.app.Activity;
import android.content.ComponentName;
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
        String id = getIntent().getStringExtra("root");
        if (id == null || !SavePath.ROOTS.containsKey(id)) { cancel("unknown_root"); return; }
        if (!SavePath.ROOTS.get(id).installed(this)) { cancel("not_installed"); return; }
        DeviceController controller = DeviceController.get(this);
        controller.submit(() -> {
            boolean granted = "granted".equals(controller.root.probe(false));
            runOnUiThread(() -> {
                if (!granted) { cancel("no_root"); return; }
                setResult(RESULT_OK, new Intent().setData(DocumentsContract.buildTreeDocumentUri(
                    getPackageName() + ".saves", id)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
                finish();
            });
            return null;
        });
    }
    private void cancel(String reason) {
        setResult(RESULT_CANCELED, new Intent().putExtra("error", reason));
        finish();
    }
}
