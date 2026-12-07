package app.podgallery.android;

import android.content.Intent;
import android.os.Bundle;
import com.getcapacitor.PluginHandle;
import android.webkit.WebSettings;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    public void onCreate(Bundle savedInstanceState) {
        // The gallery's own add-on (reads the phone's photos) must be registered before the app starts.
        registerPlugin(GalleryPlugin.class);
        super.onCreate(savedInstanceState);
        // No pinch or double-tap zoom: this is an app, not a web page.
        WebSettings ws = getBridge().getWebView().getSettings();
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == GalleryPlugin.MOVE_REQ) {
            PluginHandle h = getBridge().getPlugin("Gallery");
            if (h != null && h.getInstance() instanceof GalleryPlugin) {
                ((GalleryPlugin) h.getInstance()).moveResult(resultCode);
            }
            return;
        }
        if (requestCode == GalleryPlugin.TRASH_REQ) {
            PluginHandle h = getBridge().getPlugin("Gallery");
            if (h != null && h.getInstance() instanceof GalleryPlugin) {
                ((GalleryPlugin) h.getInstance()).trashResult(resultCode);
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }
}
