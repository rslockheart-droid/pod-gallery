package app.podgallery.android;

import android.Manifest;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.ContentValues;
import android.content.Intent;
import android.content.IntentSender;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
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
import java.io.InputStream;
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

    private static Long idOf(PluginCall call) {
        try {
            Object o = call.getData().opt("id");
            if (o == null) return null;
            if (o instanceof Number) return ((Number) o).longValue();
            return Long.parseLong(String.valueOf(o).trim());
        } catch (Throwable t) { return null; }
    }

    private void displayNow(PluginCall call) {
        Long id = idOf(call);
        Long mod = call.getLong("mod", 0L);
        int size = call.getInt("size", 2048);
        int quality = call.getInt("quality", 90);
        if (id == null) {
            call.reject("id missing");
            return;
        }
        File f = cacheFile(id, mod, size);
        if (!f.exists() && !make(id, size, quality, f)) {
            call.reject("could not open this photo");
            return;
        }
        JSObject r = new JSObject();
        r.put("path", f.getAbsolutePath());
        call.resolve(r);
    }

    /** Camera details for a batch of photos: items [{id}]. Rows: [id, make, model, lens, iso, f x100, exposure in microseconds, focal x10, focal in 35mm]. */
    @PluginMethod
    public void exif(final PluginCall call) {
        calls.execute(() -> {
            try {
                exifNow(call);
            } catch (Throwable t) {
                call.reject("exif failed: " + t);
            }
        });
    }

    private void exifNow(PluginCall call) throws Exception {
        JSArray arr = call.getArray("items");
        if (arr == null) {
            call.reject("items missing");
            return;
        }
        List<Callable<JSArray>> jobs = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            final long id = arr.getJSONObject(i).getLong("id");
            jobs.add(() -> readExif(id));
        }
        List<Future<JSArray>> res = pool.invokeAll(jobs);
        JSArray rows = new JSArray();
        for (Future<JSArray> fu : res) rows.put(fu.get());
        JSObject ret = new JSObject();
        ret.put("rows", rows);
        call.resolve(ret);
    }

    private static String clean(String v) {
        return v == null ? "" : v.trim();
    }

    private JSArray readExif(long id) {
        String make = "", model = "", lens = "";
        int iso = 0, f100 = 0, focal10 = 0, f35 = 0;
        long expUs = 0;
        try {
            Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id);
            try (InputStream in = getContext().getContentResolver().openInputStream(uri)) {
                if (in != null) {
                    ExifInterface ex = new ExifInterface(in);
                    make = clean(ex.getAttribute(ExifInterface.TAG_MAKE));
                    model = clean(ex.getAttribute(ExifInterface.TAG_MODEL));
                    lens = clean(ex.getAttribute("LensModel"));
                    iso = ex.getAttributeInt("PhotographicSensitivity", 0);
                    if (iso == 0) iso = ex.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0);
                    f100 = (int) Math.round(ex.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0) * 100);
                    expUs = Math.round(ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0) * 1000000d);
                    focal10 = (int) Math.round(ex.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0) * 10);
                    f35 = ex.getAttributeInt(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, 0);
                }
            }
        } catch (Throwable t) {
            // photo without readable details: leave the row blank
        }
        JSArray row = new JSArray();
        row.put(id);
        row.put(make);
        row.put(model);
        row.put(lens);
        row.put(iso);
        row.put(f100);
        row.put(expUs);
        row.put(focal10);
        row.put(f35);
        return row;
    }

    // ---------- moving photos into a folder ----------
    static final int MOVE_REQ = 7411;
    private PluginCall moveCall;
    private List<Uri> moveWait = new ArrayList<>();
    private List<Long> moveWaitIds = new ArrayList<>();
    private String moveRel;
    private JSObject moveOlds = new JSObject();
    private JSArray moveDone = new JSArray();

    /** Moves photos: {ids:[...], rel:"Pictures/Name/"}. Android asks once for permission to change them. */
    @PluginMethod
    public void moveTo(final PluginCall call) {
        calls.execute(() -> {
            try {
                moveNow(call);
            } catch (Throwable t) {
                call.reject("move failed: " + t);
            }
        });
    }

    private String relOf(Uri uri) {
        try (Cursor c = getContext().getContentResolver().query(uri, new String[] { MediaStore.Images.Media.RELATIVE_PATH }, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception e) { }
        return null;
    }

    private boolean setRel(Uri uri, String rel) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Images.Media.RELATIVE_PATH, rel);
            return getContext().getContentResolver().update(uri, v, null, null) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void moveNow(PluginCall call) throws Exception {
        if (Build.VERSION.SDK_INT < 30) {
            call.reject("Moving photos needs Android 11 or newer");
            return;
        }
        JSArray ids = call.getArray("ids");
        String rel = call.getString("rel");
        if (ids == null || rel == null || !rel.startsWith("Pictures/") && !rel.startsWith("DCIM/")) {
            call.reject("Bad move request");
            return;
        }
        if (!rel.endsWith("/")) rel = rel + "/";
        if (moveCall != null) {
            call.reject("Another move is still waiting for Android");
            return;
        }
        Uri base = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
        JSObject olds = new JSObject();
        JSArray done = new JSArray();
        List<Uri> wait = new ArrayList<>();
        List<Long> waitIds = new ArrayList<>();
        for (int i = 0; i < ids.length(); i++) {
            long id = ids.getLong(i);
            Uri u = ContentUris.withAppendedId(base, id);
            String old = relOf(u);
            if (old == null) continue;
            if (old.equals(rel)) { continue; }
            if (setRel(u, rel)) {
                olds.put(String.valueOf(id), old);
                done.put(id);
            } else {
                wait.add(u);
                waitIds.add(id);
                olds.put(String.valueOf(id), old);
            }
        }
        if (wait.isEmpty()) {
            JSObject r = new JSObject();
            r.put("moved", done);
            r.put("olds", olds);
            call.resolve(r);
            return;
        }
        PendingIntent pi = MediaStore.createWriteRequest(getContext().getContentResolver(), wait);
        moveCall = call;
        moveWait = wait;
        moveWaitIds = waitIds;
        moveRel = rel;
        moveOlds = olds;
        moveDone = done;
        getActivity().runOnUiThread(() -> {
            try {
                getActivity().startIntentSenderForResult(pi.getIntentSender(), MOVE_REQ, null, 0, 0, 0);
            } catch (IntentSender.SendIntentException e) {
                PluginCall c = moveCall;
                moveCall = null;
                if (c != null) c.reject("Could not ask Android: " + e.getMessage());
            }
        });
    }

    /** Called by MainActivity when the Android permission screen closes. */
    public void moveResult(final int resultCode) {
        final PluginCall c = moveCall;
        if (c == null) return;
        moveCall = null;
        calls.execute(() -> {
            try {
                JSArray done = moveDone;
                JSObject olds = moveOlds;
                if (resultCode == Activity.RESULT_OK) {
                    for (int i = 0; i < moveWait.size(); i++) {
                        if (setRel(moveWait.get(i), moveRel)) done.put(moveWaitIds.get(i));
                        else olds.remove(String.valueOf(moveWaitIds.get(i)));
                    }
                } else {
                    for (int i = 0; i < moveWaitIds.size(); i++) olds.remove(String.valueOf(moveWaitIds.get(i)));
                }
                JSObject r = new JSObject();
                r.put("moved", done);
                r.put("olds", olds);
                r.put("cancelled", resultCode != Activity.RESULT_OK);
                c.resolve(r);
            } catch (Throwable t) {
                c.reject("move failed: " + t);
            }
        });
    }

    // ---------- Android's own bin ----------
    static final int TRASH_REQ = 7412;
    private PluginCall trashCall;
    private List<Uri> trashWait = new ArrayList<>();
    private List<Long> trashWaitIds = new ArrayList<>();
    private JSArray trashDone = new JSArray();
    private boolean trashFlag = true;

    /** Puts photos in (or takes them out of) Android's bin: {ids:[...], trash:true|false}. */
    @PluginMethod
    public void trash(final PluginCall call) {
        calls.execute(() -> {
            try {
                trashNow(call);
            } catch (Throwable t) {
                call.reject("bin failed: " + t);
            }
        });
    }

    private boolean setTrashed(Uri uri, boolean on) {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.IS_TRASHED, on ? 1 : 0);
            return getContext().getContentResolver().update(uri, v, null, null) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void trashNow(PluginCall call) throws Exception {
        if (Build.VERSION.SDK_INT < 30) {
            call.reject("The bin needs Android 11 or newer");
            return;
        }
        JSArray ids = call.getArray("ids");
        boolean on = call.getBoolean("trash", true);
        boolean forever = call.getBoolean("forever", false);
        if (ids == null) {
            call.reject("Bad request");
            return;
        }
        if (trashCall != null) {
            call.reject("Another request is still waiting for Android");
            return;
        }
        Uri base = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
        JSArray done = new JSArray();
        List<Uri> wait = new ArrayList<>();
        List<Long> waitIds = new ArrayList<>();
        for (int i = 0; i < ids.length(); i++) {
            long id = ids.getLong(i);
            Uri u = ContentUris.withAppendedId(base, id);
            if (!forever && setTrashed(u, on)) done.put(id);
            else { wait.add(u); waitIds.add(id); }
        }
        if (wait.isEmpty()) {
            JSObject r = new JSObject();
            r.put("done", done);
            call.resolve(r);
            return;
        }
        PendingIntent pi = forever
            ? MediaStore.createDeleteRequest(getContext().getContentResolver(), wait)
            : MediaStore.createTrashRequest(getContext().getContentResolver(), wait, on);
        trashCall = call;
        trashWait = wait;
        trashWaitIds = waitIds;
        trashDone = done;
        trashFlag = on;
        getActivity().runOnUiThread(() -> {
            try {
                getActivity().startIntentSenderForResult(pi.getIntentSender(), TRASH_REQ, null, 0, 0, 0);
            } catch (IntentSender.SendIntentException e) {
                PluginCall c = trashCall;
                trashCall = null;
                if (c != null) c.reject("Could not ask Android: " + e.getMessage());
            }
        });
    }

    /** Called by MainActivity when Android's bin permission screen closes. */
    public void trashResult(final int resultCode) {
        final PluginCall c = trashCall;
        if (c == null) return;
        trashCall = null;
        calls.execute(() -> {
            try {
                JSArray done = trashDone;
                if (resultCode == Activity.RESULT_OK) {
                    // Android applied the change itself once the person agreed.
                    for (int i = 0; i < trashWaitIds.size(); i++) done.put(trashWaitIds.get(i));
                }
                JSObject r = new JSObject();
                r.put("done", done);
                r.put("cancelled", resultCode != Activity.RESULT_OK);
                c.resolve(r);
            } catch (Throwable t) {
                c.reject("bin failed: " + t);
            }
        });
    }

    /** Photos in Android's bin: [id, time ms, modified s, seconds left before Android empties it]. */
    @PluginMethod
    public void binList(final PluginCall call) {
        calls.execute(() -> {
            try {
                if (Build.VERSION.SDK_INT < 30) {
                    JSObject r = new JSObject();
                    r.put("items", new JSArray());
                    call.resolve(r);
                    return;
                }
                Uri uri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
                Bundle b = new Bundle();
                b.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY);
                b.putString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER, MediaStore.Images.Media.DATE_EXPIRES + " ASC");
                String[] proj = { MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.DATE_MODIFIED, MediaStore.MediaColumns.DATE_EXPIRES };
                JSArray items = new JSArray();
                long now = System.currentTimeMillis() / 1000L;
                try (Cursor c = getContext().getContentResolver().query(uri, proj, b, null)) {
                    if (c != null) {
                        while (c.moveToNext()) {
                            JSArray row = new JSArray();
                            long taken = c.getLong(1);
                            long mod = c.getLong(2);
                            row.put(c.getLong(0));
                            row.put(taken > 0 ? taken : mod * 1000L);
                            row.put(mod);
                            row.put(Math.max(0, c.getLong(3) - now));
                            items.put(row);
                        }
                    }
                }
                JSObject r = new JSObject();
                r.put("items", items);
                call.resolve(r);
            } catch (Throwable t) {
                call.reject("bin list failed: " + t);
            }
        });
    }

    // ---------- main colour of each photo ----------
    /** Colour family of a batch: items [{id}] returns rows [id, code]. Codes: 0 red 1 orange 2 yellow 3 green 4 blue 5 purple 6 pink 7 brown 8 black 9 grey 10 white, -1 unreadable. */
    @PluginMethod
    public void colours(final PluginCall call) {
        calls.execute(() -> {
            try {
                JSArray arr = call.getArray("items");
                if (arr == null) {
                    call.reject("items missing");
                    return;
                }
                List<Callable<JSArray>> jobs = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    final long id = arr.getJSONObject(i).getLong("id");
                    jobs.add(() -> readColour(id));
                }
                List<Future<JSArray>> res = pool.invokeAll(jobs);
                JSArray rows = new JSArray();
                for (Future<JSArray> fu : res) rows.put(fu.get());
                JSObject ret = new JSObject();
                ret.put("rows", rows);
                call.resolve(ret);
            } catch (Throwable t) {
                call.reject("colours failed: " + t);
            }
        });
    }

    private JSArray readColour(long id) {
        // Shares in percent of: neutral, reds and oranges, yellows and gold, greens, blues, purples and pinks.
        int[] sh = new int[6];
        boolean ok = false;
        try {
            Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id);
            ImageDecoder.Source src = ImageDecoder.createSource(getContext().getContentResolver(), uri);
            Bitmap bmp = ImageDecoder.decodeBitmap(src, (decoder, info, s) -> {
                Size sz = info.getSize();
                int m = Math.max(sz.getWidth(), sz.getHeight());
                if (m > 32) {
                    float f = 32f / (float) m;
                    decoder.setTargetSize(Math.max(1, Math.round(sz.getWidth() * f)), Math.max(1, Math.round(sz.getHeight() * f)));
                }
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int[] px = new int[w * h];
            bmp.getPixels(px, 0, w, 0, 0, w, h);
            bmp.recycle();
            int[] cnt = new int[6];
            float[] hsv = new float[3];
            for (int p : px) {
                android.graphics.Color.colorToHSV(p, hsv);
                int f;
                if (hsv[1] < 0.2f || hsv[2] < 0.2f) f = 0;
                else {
                    float hu = hsv[0];
                    if (hu < 45 || hu >= 345) f = 1;
                    else if (hu < 70) f = 2;
                    else if (hu < 170) f = 3;
                    else if (hu < 260) f = 4;
                    else f = 5;
                }
                cnt[f]++;
            }
            int n = px.length;
            if (n > 0) {
                int total = 0;
                for (int i = 0; i < 6; i++) {
                    sh[i] = Math.round(cnt[i] * 100f / n);
                    total += sh[i];
                }
                // make the shares add up to 100
                int big = 0;
                for (int i = 1; i < 6; i++) if (sh[i] > sh[big]) big = i;
                sh[big] += 100 - total;
                ok = true;
            }
        } catch (Throwable t) {
            ok = false;
        }
        JSArray row = new JSArray();
        row.put(id);
        for (int i = 0; i < 6; i++) row.put(ok ? sh[i] : -1);
        return row;
    }

    private static final String[] DIR_ROOTS = {"Pictures", "DCIM", "Download"};

    /** Empty means nothing but the system's own bookkeeping files. Trashed photos (.trashed-*) keep a folder non-empty on purpose. */
    private static boolean onlyHidden(File d) {
        String[] n = d.list();
        if (n == null) return false;
        for (String x : n) if (!x.equals(".nomedia") && !x.equals(".thumbnails")) return false;
        return true;
    }

    private void scanEmpty(File d, String rel, int depth, JSArray out) {
        File[] kids = d.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (!k.isDirectory() || k.getName().startsWith(".")) continue;
            String r = rel + k.getName() + "/";
            if (onlyHidden(k)) out.put(r);
            else if (depth < 3) scanEmpty(k, r, depth + 1, out);
        }
    }

    /** Folders under Pictures, DCIM and Download that hold no files. Returns {dirs: ["Pictures/Name/", ...]}. */
    @PluginMethod
    public void emptyDirs(final PluginCall call) {
        calls.execute(() -> {
            try {
                JSArray out = new JSArray();
                File base = Environment.getExternalStorageDirectory();
                for (String r : DIR_ROOTS) scanEmpty(new File(base, r), r + "/", 1, out);
                JSObject o = new JSObject();
                o.put("dirs", out);
                call.resolve(o);
            } catch (Throwable t) {
                call.reject("scan failed: " + t);
            }
        });
    }

    /** Delete one empty folder from the phone. rel like "Pictures/Name/". Missing folder counts as done. */
    @PluginMethod
    public void removeDir(final PluginCall call) {
        calls.execute(() -> {
            try {
                String rel = call.getString("rel", "");
                String[] parts = rel.split("/");
                boolean ok = parts.length >= 2 && !rel.contains("..");
                boolean root = false;
                for (String r : DIR_ROOTS) if (parts.length > 0 && parts[0].equals(r)) root = true;
                if (!ok || !root) {
                    call.reject("not allowed");
                    return;
                }
                File d = new File(Environment.getExternalStorageDirectory(), rel);
                JSObject o = new JSObject();
                if (!d.exists()) {
                    o.put("ok", true);
                    o.put("gone", true);
                } else if (!d.isDirectory() || !onlyHidden(d)) {
                    o.put("ok", false);
                    o.put("why", "still holds files");
                } else {
                    File[] hid = d.listFiles();
                    if (hid != null) for (File h : hid) { if (h.getName().equals(".nomedia")) h.delete(); else if (h.isDirectory()) h.delete(); }
                    o.put("ok", d.delete());
                    if (d.exists()) o.put("why", "Android would not let the app delete it");
                }
                call.resolve(o);
            } catch (Throwable t) {
                call.reject("delete failed: " + t);
            }
        });
    }

    /** Share photos by id through Android's share sheet. */
    @PluginMethod
    public void shareIds(final PluginCall call) {
        try {
            JSArray ids = call.getArray("ids");
            java.util.ArrayList<android.net.Uri> uris = new java.util.ArrayList<>();
            for (int i = 0; i < ids.length(); i++) {
                long id = ids.getLong(i);
                uris.add(android.content.ContentUris.withAppendedId(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id));
            }
            if (uris.isEmpty()) { call.reject("nothing to share"); return; }
            android.content.Intent it = new android.content.Intent(uris.size() == 1 ? android.content.Intent.ACTION_SEND : android.content.Intent.ACTION_SEND_MULTIPLE);
            it.setType("image/*");
            if (uris.size() == 1) it.putExtra(android.content.Intent.EXTRA_STREAM, uris.get(0));
            else it.putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris);
            it.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            android.content.Intent ch = android.content.Intent.createChooser(it, "Share");
            ch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(ch);
            call.resolve();
        } catch (Throwable t) {
            call.reject("share failed: " + t);
        }
    }

    /** The untouched original file for the viewer: copied as is (no re-encoding) when the phone's browser can show its type. */
    @PluginMethod
    public void original(final PluginCall call) {
        calls.execute(() -> {
            try {
                Long id = idOf(call);
                Long mod = call.getLong("mod", 0L);
                if (id == null) { call.reject("id missing"); return; }
                Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id);
                String mime = getContext().getContentResolver().getType(uri);
                String ext = null;
                if ("image/jpeg".equals(mime)) ext = ".jpg";
                else if ("image/png".equals(mime)) ext = ".png";
                else if ("image/webp".equals(mime)) ext = ".webp";
                else if ("image/avif".equals(mime)) ext = ".avif";
                if (ext == null) { call.reject("type not shown directly"); return; }
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                try (java.io.InputStream in = getContext().getContentResolver().openInputStream(uri)) {
                    android.graphics.BitmapFactory.decodeStream(in, null, o);
                }
                if (o.outWidth > 0 && (long) o.outWidth * o.outHeight > 60000000L) { call.reject("too large to show directly"); return; }
                File dir = new File(getContext().getCacheDir(), "gal");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, "orig_" + id + "_" + mod + ext);
                if (!f.exists()) {
                    File tmp = new File(dir, f.getName() + ".tmp");
                    try (java.io.InputStream in = getContext().getContentResolver().openInputStream(uri); FileOutputStream fo = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[65536];
                        int n;
                        while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
                    }
                    if (!tmp.renameTo(f)) { call.reject("could not copy"); return; }
                    File[] all = dir.listFiles((d, name) -> name.startsWith("orig_") && !name.endsWith(".tmp"));
                    if (all != null && all.length > 40) {
                        java.util.Arrays.sort(all, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                        for (int i = 0; i < all.length - 40; i++) all[i].delete();
                    }
                }
                f.setLastModified(System.currentTimeMillis());
                JSObject r = new JSObject();
                r.put("path", f.getAbsolutePath());
                call.resolve(r);
            } catch (Throwable t) {
                call.reject("original failed: " + t);
            }
        });
    }

    /** Set a photo as the phone's wallpaper. which: 1 home screen, 2 lock screen, 3 both. */
    @PluginMethod
    public void setWallpaper(final PluginCall call) {
        calls.execute(() -> {
            try {
                Long id = idOf(call);
                int which = call.getInt("which", 3);
                if (id == null) { call.reject("id missing"); return; }
                Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id);
                android.app.WallpaperManager wm = android.app.WallpaperManager.getInstance(getContext());
                try (java.io.InputStream in = getContext().getContentResolver().openInputStream(uri)) {
                    int flags = (which & 1) != 0 ? android.app.WallpaperManager.FLAG_SYSTEM : 0;
                    if ((which & 2) != 0) flags |= android.app.WallpaperManager.FLAG_LOCK;
                    wm.setStream(in, null, true, flags);
                }
                call.resolve();
            } catch (Throwable t) {
                call.reject("wallpaper failed: " + t);
            }
        });
    }
}
