// AlbumModule.java — the Android host module behind canopy/album (module "Album").
//
// Reached via the shared JNI-module mechanism: C++ canopy::JniModule("Album").invoke(ctx)
// parks ctx.complete keyed by callId and calls this class's static invoke(method, argsJson,
// callId). We do the real work — save a native image handle into the device photo gallery —
// on a worker thread, read the android.graphics.Bitmap out of the shared C++ BlobRegistry
// via CanopyBlobs, write it into MediaStore (Pictures/<album>, scoped storage), and call
// ModuleReply.ok / ModuleReply.err when done.
//
// Threading: invoke() returns immediately; the heavy work (compress + MediaStore insert)
// runs on a single-thread executor so the JS/main thread is never blocked. resolveModule
// hops the completion back onto the JS thread (the C1 worker->JS-thread hop), so it is safe
// to call from here.
//
// Handle discipline: this is a CONSUMER. CanopyBlobs.compressTo encodes the handle's pixels
// into the MediaStore item's output stream (the shared encode path, CONSOLIDATION W2-6). It does
// NOT release the handle (the caller owns it and releases it via Native.Blob.release).
// Pixels NEVER cross as JSON — only the int handle does.
//
// Scoped storage (API 29+): we insert with RELATIVE_PATH = "Pictures/<album>" and
// IS_PENDING = 1, stream the bytes into the content uri, then clear IS_PENDING so the item
// becomes visible to the gallery. No WRITE_EXTERNAL_STORAGE permission is required. On API
// <29 we fall back to MediaStore.Images.Media.insertImage-style behavior via a direct
// content-values insert without RELATIVE_PATH/IS_PENDING (DATA-less); see saveLegacy.
//
// Wire contract (must match album.js / Album.can):
//   save   {image:<handle>, format:"jpeg"|"png"} -> {uri:"content://…"}

package com.canopyhost.modules;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import com.canopyhost.CanopyBlobs;
import com.canopyhost.CanopyImageCodec;
import com.canopyhost.ModuleReply;
import com.canopyhost.MainActivity;

import org.json.JSONObject;

import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class AlbumModule {

  // One worker so saves serialize (bounded memory) but never touch the JS/main thread.
  private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

  /** Entry point the C++ JniModule calls. Dispatches off the JS thread. */
  public static void invoke(String method, String argsJson, String callId) {
    EXEC.execute(() -> {
      try {
        JSONObject args = new JSONObject(argsJson == null || argsJson.isEmpty() ? "{}" : argsJson);
        switch (method) {
          case "save": doSave(args, callId); break;
          default:     ModuleReply.err(callId, "module_not_found", "Album." + method);
        }
      } catch (Throwable t) {
        ModuleReply.err(callId, "rejected", String.valueOf(t.getMessage()));
      }
    });
  }

  // ---- save (MediaStore, scoped storage) ------------------------------------

  private static void doSave(JSONObject args, String callId) throws Exception {
    int handle = args.getInt("image");
    String format = args.optString("format", "jpeg");
    boolean png = CanopyImageCodec.isPng(format);
    // App-chosen gallery sub-album (the package never hardcodes an app name).
    String album = args.optString("album", "Canopy").replaceAll("[^A-Za-z0-9 _-]", "");
    if (album.isEmpty()) album = "Canopy";
    String relativeDir = "Pictures/" + album;

    Context ctx = context();
    ContentResolver cr = ctx.getContentResolver();
    String mime = CanopyImageCodec.mimeType(format);
    String name = album + "-" + System.currentTimeMillis() + CanopyImageCodec.extension(format);

    Uri collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    ContentValues values = new ContentValues();
    values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
    values.put(MediaStore.Images.Media.MIME_TYPE, mime);

    boolean scoped = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
    if (scoped) {
      values.put(MediaStore.Images.Media.RELATIVE_PATH, relativeDir);
      values.put(MediaStore.Images.Media.IS_PENDING, 1);
    }

    Uri item = cr.insert(collection, values);
    if (item == null) { ModuleReply.err(callId, "rejected", "MediaStore insert returned null"); return; }

    try (OutputStream out = cr.openOutputStream(item)) {
      if (out == null) {
        cr.delete(item, null, null);
        ModuleReply.err(callId, "rejected", "could not open MediaStore output stream");
        return;
      }
      // consumer: the handle is NOT released (the caller owns it)
      boolean ok = CanopyBlobs.compressTo(handle, format, png ? 1.0 : 0.95, out);
      if (!ok) {
        cr.delete(item, null, null);
        ModuleReply.err(callId, "rejected", "bitmap compress failed");
        return;
      }
    } catch (CanopyBlobs.UnknownHandleException e) {
      cr.delete(item, null, null);
      ModuleReply.err(callId, "rejected", e.getMessage());
      return;
    } catch (Exception e) {
      cr.delete(item, null, null);
      throw e;
    }

    if (scoped) {
      // Clear IS_PENDING so the gallery sees the finished item.
      ContentValues done = new ContentValues();
      done.put(MediaStore.Images.Media.IS_PENDING, 0);
      cr.update(item, done, null, null);
    }

    JSONObject res = new JSONObject();
    res.put("uri", item.toString());  // content://…
    ModuleReply.ok(callId, res.toString());
  }

  // ---- helpers --------------------------------------------------------------

  private static Context context() {
    Context c = MainActivity.appContext();
    if (c == null) { throw new IllegalStateException("Album: no app context"); }
    return c;
  }

  private AlbumModule() {}
}
