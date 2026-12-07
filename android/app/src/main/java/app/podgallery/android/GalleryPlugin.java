package app.podgallery.android;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Size;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.json.JSONObject;

/**
 * The gallery's own add-on: lists the phone's photos and makes small cached copies
 * (thumbnails and screen-sized pictures) that the app can show. Nothing leaves the phone.
 */
@CapacitorPlugin(
    name = "Gallery",
    permissions = {
        @Permission(strings = { Manifest.permission.READ_MEDIA_IMAGES }, alias = "media33"),
        @Permission(strings = { Manifest.permission.READ_EXTERNAL_STORAGE }, alias = "media")
    }
)
public class GalleryPlugin extends Plugin {

    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    /** The add-on's calls wait here, so Capacitor's single shared thread stays free for everything else. */
    private final ExecutorService calls = Executors.newFixedThreadPool(3);

    private String alias() {
        return Build.VERSION.SDK_INT >= 33 ? "media33" : "media";
    }

    private boolean granted() {
        return getPermissionState(alias()) == PermissionState.GRANTED;
    }

    @PluginMethod
    public void status(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", granted());
        r.put("sdk", Build.VERSION.SDK_INT);
        call.resolve(r);
    }

    @PluginMethod
    public void requestAccess(PluginCall call) {
        if (granted()) {
            JSObject r = new JSObject();
            r.put("granted", true);
            call.resolve(r);
            return;
        }
        requestPermissionForAlias(alias(), call, "accessCallback");
    }

    @PermissionCallback
    private void accessCallback(PluginCall call) {
        JSObject r = new JSObject();
        r.put("granted", granted());
        call.resolve(r);
    }

    /** Every photo on the phone: [id, time in ms, folder id, width, height, modified seconds]. */
    @PluginMethod
    public void list(final PluginCall call) {
        calls.execute(() -> {
            try {
                listNow(call);
            } catch (Throwable t) {
                call.reject("list failed: " + t);
            }
        });
    }

    private void listNow(PluginCall call) {
        if (!granted()) {
            call.reject("No access to photos yet");
            return;
        }
        try {
            ContentResolver cr = getContext().getContentResolver();
            Uri uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
            String[] proj = {
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_MODIFIED,
                MediaStore.Images.Media.BUCKET_ID,
                MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.WIDTH,
                MediaStore.Images.Media.HEIGHT
            };
            JSArray items = new JSArray();
            Map<String, String[]> names = new LinkedHashMap<>();
            Map<String, Integer> counts = new LinkedHashMap<>();
            try (Cursor c = cr.query(uri, proj, null, null, MediaStore.Images.Media.DATE_TAKEN + " DESC")) {
                if (c != null) {
                    while (c.moveToNext()) {
                        long id = c.getLong(0);
                        long taken = c.getLong(1);
                        long mod = c.getLong(2);
                        String bid = String.valueOf(c.getLong(3));
                        String bname = c.getString(4);
                        String bpath = c.getString(5);
                        long t = taken > 0 ? taken : mod * 1000L;
                        JSArray row = new JSArray();
                        row.put(id);
                        row.put(t);
                        row.put(bid);
                        row.put(c.getInt(6));
                        row.put(c.getInt(7));
                        row.put(mod);
                        items.put(row);
                        if (!names.containsKey(bid)) {
                            names.put(bid, new String[] { bname == null ? "Unnamed" : bname, bpath == null ? "" : bpath });
                        }
                        Integer n = counts.get(bid);
                        counts.put(bid, n == null ? 1 : n + 1);
                    }
                }
            }
            JSArray folders = new JSArray();
            for (Map.Entry<String, String[]> e : names.entrySet()) {
                JSObject f = new JSObject();
                f.put("id", e.getKey());
                f.put("name", e.getValue()[0]);
                f.put("path", e.getValue()[1]);
                f.put("count", counts.get(e.getKey()));
                folders.put(f);
            }
            JSObject ret = new JSObject();
            ret.put("items", items);
            ret.put("folders", folders);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("list failed: " + e.getMessage());
        }
    }

    private File cacheFile(long id, long mod, int size) {
        File dir = new File(getContext().getCacheDir(), "gal");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, size + "_" + id + "_" + mod + ".jpg");
    }

    /** Shrinks one photo to the wanted size (longest side) and saves it as a small JPEG. */
    private boolean make(long id, final int target, int quality, File out) {
        try {
            Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id);
            ImageDecoder.Source src = ImageDecoder.createSource(getContext().getContentResolver(), uri);
            Bitmap bmp = ImageDecoder.decodeBitmap(src, (decoder, info, s) -> {
                Size sz = info.getSize();
                int w = sz.getWidth();
                int h = sz.getHeight();
                int m = Math.max(w, h);
                if (m > target) {
                    float f = (float) target / (float) m;
                    decoder.setTargetSize(Math.max(1, Math.round(w * f)), Math.max(1, Math.round(h * f)));
                }
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
            File tmp = new File(out.getParentFile(), out.getName() + ".tmp");
            try (FileOutputStream fo = new FileOutputStream(tmp)) {
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, fo);
            }
            bmp.recycle();
            return tmp.renameTo(out);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Thumbnails for a batch: items [{id, mod}], size. Returns {paths: {id: file path}}. */
    @PluginMethod
    public void thumbs(final PluginCall call) {
        calls.execute(() -> {
            try {
                thumbsNow(call);
            } catch (Throwable t) {
                call.reject("thumbs failed: " + t);
            }
        });
    }

    private void thumbsNow(PluginCall call) {
        JSArray arr = call.getArray("items");
        final int size = call.getInt("size", 320);
        final int quality = call.getInt("quality", 82);
        if (arr == null) {
            call.reject("items missing");
            return;
        }
        try {
            List<Callable<String[]>> jobs = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                final long id = o.getLong("id");
                final long mod = o.optLong("mod", 0);
                jobs.add(() -> {
                    File f = cacheFile(id, mod, size);
                    if (!f.exists() && !make(id, size, quality, f)) {
                        return new String[] { String.valueOf(id), "" };
                    }
                    return new String[] { String.valueOf(id), f.getAbsolutePath() };
                });
            }
            List<Future<String[]>> res = pool.invokeAll(jobs);
            JSObject paths = new JSObject();
            for (Future<String[]> fu : res) {
                String[] r = fu.get();
                if (r[1].length() > 0) paths.put(r[0], r[1]);
            }
            JSObject ret = new JSObject();
            ret.put("paths", paths);
            call.resolve(ret);
        } catch (Exception e) {
            call.reject("thumbs failed: " + e.getMessage());
        }
    }

    /** One photo at screen size for the full-screen viewer. */
    @PluginMethod
    public void display(final PluginCall call) {
        calls.execute(() -> {
            try {
                displayNow(call);
            } catch (Throwable t) {
                call.reject("display failed: " + t);
            }
        });
    }

    private void displayNow(PluginCall call) {
        Long id = call.getLong("id");
        Long mod = call.getLong("mod", 0L);
        int size = call.getInt("size", 2048);
        if (id == null) {
            call.reject("id missing");
            return;
        }
        File f = cacheFile(id, mod, size);
        if (!f.exists() && !make(id, size, 90, f)) {
            call.reject("could not open this photo");
            return;
        }
        JSObject r = new JSObject();
        r.put("path", f.getAbsolutePath());
        call.resolve(r);
    }
}
