package APP_PACKAGE;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.WindowManager;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.Crop;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.ScaleAndRotateTransformation;
import androidx.media3.transformer.*;
import com.getcapacitor.*;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Video editing. Always writes new files next to the original. All state is touched on the main thread. */
@androidx.annotation.OptIn(markerClass = UnstableApi.class)
@CapacitorPlugin(name = "VideoEdit")
public class VideoEditPlugin extends Plugin {
    private final Handler main = new Handler(Looper.getMainLooper());
    private Transformer running;
    private PluginCall call;
    private File current;
    private final List<File> made = new ArrayList<>();
    private boolean joinMuted;

    @PluginMethod(returnType = PluginMethod.RETURN_PROMISE)
    public void export(PluginCall c) {
        main.post(() -> {
            if (call != null) { c.reject("Already saving a video"); return; }
            call = c;
            made.clear();
            joinMuted = false;
            keepAwake(true);
            next(0);
        });
    }

    private void next(int index) {
        try {
            File src = new File(call.getString("path"));
            JSONArray parts = call.getData().getJSONArray("parts");
            if (index >= parts.length()) { finish(null); return; }

            List<Effect> video = new ArrayList<>();
            JSONObject crop = call.getData().optJSONObject("crop");
            if (crop != null) {
                float x = (float) crop.getDouble("x"), y = (float) crop.getDouble("y");
                float w = (float) crop.getDouble("w"), h = (float) crop.getDouble("h");
                video.add(new Crop(2 * x - 1, Math.min(1f, 2 * (x + w) - 1), Math.max(-1f, 1 - 2 * (y + h)), 1 - 2 * y));
            }
            int rotate = call.getInt("rotate", 0);   // degrees clockwise
            if (rotate != 0) video.add(new ScaleAndRotateTransformation.Builder().setRotationDegrees(360 - rotate).build());

            List<EditedMediaItem> items = new ArrayList<>();
            JSONArray segments = parts.getJSONObject(index).getJSONArray("segments");
            for (int i = 0; i < segments.length(); i++) {
                JSONObject s = segments.getJSONObject(i);
                MediaItem.ClippingConfiguration.Builder clip = new MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(s.getLong("from"));
                if (s.getLong("to") >= 0) clip.setEndPositionMs(s.getLong("to"));
                MediaItem item = new MediaItem.Builder().setUri(Uri.fromFile(src)).setClippingConfiguration(clip.build()).build();
                items.add(new EditedMediaItem.Builder(item)
                        .setRemoveAudio(call.getBoolean("mute", false))
                        .setEffects(new Effects(new ArrayList<AudioProcessor>(), video))
                        .build());
            }

            current = free(src, parts.length() > 1 ? "_part" + (index + 1) : "_edit", ".mp4");
            running = new Transformer.Builder(getContext()).addListener(new Transformer.Listener() {
                @Override
                public void onCompleted(Composition composition, ExportResult result) {
                    if (call == null) return;
                    made.add(current);
                    scan(current);
                    next(index + 1);
                }

                @Override
                public void onError(Composition composition, ExportResult result, ExportException error) {
                    if (call == null) return;
                    current.delete();
                    finish("Could not save: " + error.getMessage());
                }
            }).build();
            running.start(new Composition.Builder(new EditedMediaItemSequence(items)).build(), current.getAbsolutePath());
        } catch (Exception e) {
            if (current != null && !made.contains(current)) current.delete();
            finish("Could not save: " + e.getMessage());
        }
    }

    /** Joins several videos, in the given order, into one new file next to the first. */
    @PluginMethod(returnType = PluginMethod.RETURN_PROMISE)
    public void join(PluginCall c) {
        main.post(() -> {
            if (call != null) { c.reject("Already saving a video"); return; }
            call = c;
            made.clear();
            joinMuted = false;
            keepAwake(true);
            runJoin();
        });
    }

    private void runJoin() {
        MediaMetadataRetriever m = new MediaMetadataRetriever();
        try {
            JSONArray paths = call.getData().getJSONArray("paths");
            if (paths.length() < 2) { finish("Choose at least two videos"); return; }
            File first = new File(paths.getString(0));
            m.setDataSource(first.getAbsolutePath());
            int w = num(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int h = num(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int rot = num(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            if (rot == 90 || rot == 270) { int t = w; w = h; h = t; }
            if (w <= 0 || h <= 0) { w = 1280; h = 720; }
            w &= ~1; h &= ~1;

            // Clips without sound can't be mixed in with clips that have it, so drop sound from all of them.
            int withAudio = 0;
            for (int i = 0; i < paths.length(); i++) {
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                try {
                    r.setDataSource(paths.getString(i));
                    if ("yes".equals(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))) withAudio++;
                } finally { try { r.release(); } catch (Exception ignored) {} }
            }
            boolean mute = withAudio < paths.length();
            joinMuted = mute && withAudio > 0;

            List<EditedMediaItem> items = new ArrayList<>();
            for (int i = 0; i < paths.length(); i++) {
                List<Effect> video = new ArrayList<>();
                video.add(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT));
                MediaItem item = MediaItem.fromUri(Uri.fromFile(new File(paths.getString(i))));
                items.add(new EditedMediaItem.Builder(item)
                        .setRemoveAudio(mute)
                        .setEffects(new Effects(new ArrayList<AudioProcessor>(), video))
                        .build());
            }

            current = free(first, "_joined", ".mp4");
            running = new Transformer.Builder(getContext()).addListener(new Transformer.Listener() {
                @Override
                public void onCompleted(Composition composition, ExportResult result) {
                    if (call == null) return;
                    made.add(current);
                    scan(current);
                    finish(null);
                }

                @Override
                public void onError(Composition composition, ExportResult result, ExportException error) {
                    if (call == null) return;
                    current.delete();
                    finish("Could not join: " + error.getMessage());
                }
            }).build();
            running.start(new Composition.Builder(new EditedMediaItemSequence(items)).build(), current.getAbsolutePath());
        } catch (Exception e) {
            if (current != null && !made.contains(current)) current.delete();
            finish("Could not join: " + e.getMessage());
        } finally {
            try { m.release(); } catch (Exception ignored) {}
        }
    }

    private static int num(String s) {
        try { return Integer.parseInt(s); } catch (Exception e) { return 0; }
    }

    private void finish(String error) {
        PluginCall c = call;
        if (c == null) return;
        call = null;
        running = null;
        current = null;
        keepAwake(false);
        if (error != null) { c.reject(error); return; }
        JSArray names = new JSArray();
        for (File f : made) names.put(f.getName());
        JSObject o = new JSObject();
        o.put("files", names);
        if (joinMuted) o.put("muted", true);
        c.resolve(o);
    }

    @PluginMethod
    public void progress(PluginCall c) {
        main.post(() -> {
            JSObject o = new JSObject();
            ProgressHolder h = new ProgressHolder();
            if (running != null && running.getProgress(h) == Transformer.PROGRESS_STATE_AVAILABLE) o.put("percent", h.progress);
            o.put("part", made.size() + 1);
            c.resolve(o);
        });
    }

    @PluginMethod
    public void cancel(PluginCall c) {
        main.post(() -> {
            if (running != null) running.cancel();
            if (current != null && !made.contains(current)) current.delete();
            finish("Cancelled");
            c.resolve();
        });
    }

    @PluginMethod
    public void frame(PluginCall c) {
        new Thread(() -> {
            MediaMetadataRetriever m = new MediaMetadataRetriever();
            try {
                File src = new File(c.getString("path"));
                m.setDataSource(src.getAbsolutePath());
                Bitmap b = m.getFrameAtTime(c.getInt("at", 0) * 1000L, MediaMetadataRetriever.OPTION_CLOSEST);
                if (b == null) { c.reject("No frame there"); return; }
                File out = free(src, "_frame", ".jpg");
                try (FileOutputStream o = new FileOutputStream(out)) { b.compress(Bitmap.CompressFormat.JPEG, 95, o); }
                scan(out);
                JSObject r = new JSObject();
                r.put("file", out.getName());
                c.resolve(r);
            } catch (Exception e) {
                c.reject("Could not grab the frame: " + e.getMessage());
            } finally {
                try { m.release(); } catch (Exception ignored) {}
            }
        }).start();
    }

    /** The device's media volume (the same one the volume keys change). */
    @PluginMethod
    public void getVolume(PluginCall c) {
        AudioManager a = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        JSObject o = new JSObject();
        o.put("level", a.getStreamVolume(AudioManager.STREAM_MUSIC));
        o.put("max", a.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        c.resolve(o);
    }

    /** level is 0..1 of the device's media volume range. */
    @PluginMethod
    public void setVolume(PluginCall c) {
        try {
            AudioManager a = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
            int max = a.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            double f = c.getDouble("level", 0.0);
            int v = Math.max(0, Math.min(max, (int) Math.round(f * max)));
            a.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
            JSObject o = new JSObject();
            o.put("level", v);
            o.put("max", max);
            c.resolve(o);
        } catch (Exception e) {
            c.reject("Could not change the volume: " + e.getMessage());
        }
    }

    /** Screen brightness 0..1: this window's if it has been changed, else the system setting. */
    @PluginMethod
    public void getBrightness(PluginCall c) {
        getActivity().runOnUiThread(() -> {
            float b = getActivity().getWindow().getAttributes().screenBrightness;
            if (b < 0) {
                try { b = Settings.System.getInt(getContext().getContentResolver(), Settings.System.SCREEN_BRIGHTNESS) / 255f; }
                catch (Exception e) { b = 0.5f; }
            }
            JSObject o = new JSObject();
            o.put("level", Math.max(0.01f, Math.min(1f, b)));
            c.resolve(o);
        });
    }

    /** level 0..1 sets this app's screen brightness; a negative level goes back to the system setting. No permission needed. */
    @PluginMethod
    public void setBrightness(PluginCall c) {
        double f = c.getDouble("level", -1.0);
        getActivity().runOnUiThread(() -> {
            try {
                WindowManager.LayoutParams lp = getActivity().getWindow().getAttributes();
                lp.screenBrightness = f < 0 ? WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE : (float) Math.max(0.01, Math.min(1.0, f));
                getActivity().getWindow().setAttributes(lp);
                c.resolve();
            } catch (Exception e) {
                c.reject("Could not change the brightness: " + e.getMessage());
            }
        });
    }

    /** A new name beside the original that does not overwrite anything. */
    private static File free(File src, String suffix, String ext) {
        String n = src.getName();
        int dot = n.lastIndexOf('.');
        String base = (dot > 0 ? n.substring(0, dot) : n) + suffix;
        File f = new File(src.getParentFile(), base + ext);
        for (int i = 2; f.exists(); i++) f = new File(src.getParentFile(), base + "_" + i + ext);
        return f;
    }

    private void scan(File f) {
        if (!f.getPath().startsWith(getContext().getFilesDir().getPath()))
            MediaScannerConnection.scanFile(getContext(), new String[]{f.getAbsolutePath()}, null, null);
    }

    private void keepAwake(boolean on) {
        if (on) getActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
}
