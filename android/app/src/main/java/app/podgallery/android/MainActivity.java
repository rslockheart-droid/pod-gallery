package app.podgallery.android;

import android.os.Bundle;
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
}
