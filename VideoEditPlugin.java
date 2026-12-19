package APP_PACKAGE;

import android.content.Context;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.WindowManager;
import androidx.media3.common.C;
import androidx.media3.common.Effect;
import androidx.media3.common.MediaItem;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.Crop;
import androidx.media3.effect.MatrixTransformation;
import androidx.media3.effect.RgbMatrix;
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
    private final List<File> temps = new ArrayList<>();   // silent filler files, deleted when the job ends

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

            JSONArray segments = parts.getJSONObject(index).getJSONArray("segments");
            JSONObject tr = call.getData().optJSONObject("transition");
            String ttype = tr == null ? "none" : tr.optString("type", "none");
            long tms = tr == null ? 600 : tr.optLong("ms", 600);
            JSONObject mu = musicOf();
            float orig = mu == null ? 1f : (float) mu.optDouble("orig", 1.0);

            // length of every segment (ms), so transitions and the music know where clips end
            int n = segments.length();
            long[] len = new long[n];
            long total = 0, srcDur = -1;
            for (int i = 0; i < n; i++) {
                JSONObject s = segments.getJSONObject(i);
                long to = s.getLong("to");
                if (to < 0) { if (srcDur < 0) srcDur = durMs(src); to = srcDur; }
                len[i] = Math.max(1, to - s.getLong("from"));
                total += len[i];
            }

            // where the music starts and stops in the finished video (its range is given in the original's time)
            long rf = mu == null ? 0 : mu.optLong("from", 0), rt = mu == null ? -1 : mu.optLong("to", -1);
            if (rt < 0) rt = Long.MAX_VALUE;
            long musicStart = -1, musicEnd = total, off = 0;
            for (int i = 0; i < n; i++) {
                long sf = segments.getJSONObject(i).getLong("from");
                if (musicStart < 0 && rf <= sf + len[i]) musicStart = off + Math.max(0, rf - sf);
                if (rt >= sf) musicEnd = off + Math.min(len[i], rt - sf);
                off += len[i];
            }
            if (musicStart < 0) musicStart = total;

            List<EditedMediaItem> items = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                JSONObject s = segments.getJSONObject(i);
                MediaItem.ClippingConfiguration.Builder clip = new MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(s.getLong("from"));
                if (s.getLong("to") >= 0) clip.setEndPositionMs(s.getLong("to"));
                MediaItem item = new MediaItem.Builder().setUri(Uri.fromFile(src)).setClippingConfiguration(clip.build()).build();
                items.add(new EditedMediaItem.Builder(item)
                        .setRemoveAudio(call.getBoolean("mute", false))
                        .setEffects(new Effects(audioFx(orig), withTransition(video, ttype, tms, i, n, len[i])))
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
            running.start(compose(items, mu, total, musicStart, musicEnd), current.getAbsolutePath());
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

            JSONObject tr = call.getData().optJSONObject("transition");
            String ttype = tr == null ? "none" : tr.optString("type", "none");
            long tms = tr == null ? 600 : tr.optLong("ms", 600);
            JSONObject mu = musicOf();
            float orig = mu == null ? 1f : (float) mu.optDouble("orig", 1.0);
            int count = paths.length();
            long total = 0;
            List<EditedMediaItem> items = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                File f = new File(paths.getString(i));
                long d = Math.max(1, durMs(f));
                total += d;
                List<Effect> video = new ArrayList<>();
                video.add(Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT));
                MediaItem item = MediaItem.fromUri(Uri.fromFile(f));
                items.add(new EditedMediaItem.Builder(item)
                        .setRemoveAudio(mute)
                        .setEffects(new Effects(audioFx(orig), withTransition(video, ttype, tms, i, count, d)))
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
            running.start(compose(items, mu, total, 0, total), current.getAbsolutePath());
        } catch (Exception e) {
            if (current != null && !made.contains(current)) current.delete();
            finish("Could not join: " + e.getMessage());
        } finally {
            try { m.release(); } catch (Exception ignored) {}
        }
    }

    // ---------------------------------------------------------------- music

    /** The "music" option from the call, or null when there is none. */
    private JSONObject musicOf() {
        JSONObject m = call.getData().optJSONObject("music");
        return m != null && !m.optString("path", "").isEmpty() ? m : null;
    }

    private static long durMs(File f) {
        MediaMetadataRetriever m = new MediaMetadataRetriever();
        try {
            m.setDataSource(f.getAbsolutePath());
            return Long.parseLong(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
        } catch (Exception e) {
            return 0;
        } finally {
            try { m.release(); } catch (Exception ignored) {}
        }
    }

    private List<AudioProcessor> audioFx(float orig) {
        List<AudioProcessor> l = new ArrayList<>();
        if (orig < 0.999f) l.add(new AudioGain(Math.max(0f, orig), 0, 0));
        return l;
    }

    /**
     * The video, plus the music mixed under it between startMs and endMs of the finished video.
     * The song is cut to that length (repeated if shorter) and fades out at its end if asked. Before
     * startMs the music track holds a silent filler so the song begins at the right moment.
     */
    private Composition compose(List<EditedMediaItem> items, JSONObject mu, long totalMs, long startMs, long endMs) throws Exception {
        EditedMediaItemSequence video = new EditedMediaItemSequence(items);
        if (mu == null) return new Composition.Builder(video).build();
        long end = Math.min(endMs, totalMs - 100);   // a hair short of the video's end so it never makes it longer
        long start = startMs < 50 ? 0 : startMs;
        long want = end - start;
        if (want < 500) return new Composition.Builder(video).build();

        File song = new File(mu.getString("path"));
        long songMs = durMs(song);
        if (songMs <= 0) throw new Exception("Could not read the music file");
        float vol = (float) Math.max(0, Math.min(1, mu.optDouble("volume", 0.8)));
        boolean fade = mu.optBoolean("fade", true);
        List<EditedMediaItem> songs = new ArrayList<>();
        if (start > 0) {
            MediaItem gap = new MediaItem.Builder().setUri(Uri.fromFile(silence(start))).build();
            songs.add(new EditedMediaItem.Builder(gap).setRemoveVideo(true).build());
        }
        for (long left = want; left > 0 && songs.size() < 300; ) {
            long take = Math.min(songMs, left);
            boolean last = left - take <= 0;
            MediaItem.ClippingConfiguration.Builder clip = new MediaItem.ClippingConfiguration.Builder().setStartPositionMs(0);
            if (take < songMs) clip.setEndPositionMs(take);
            MediaItem item = new MediaItem.Builder().setUri(Uri.fromFile(song)).setClippingConfiguration(clip.build()).build();
            List<AudioProcessor> fx = new ArrayList<>();
            long fadeUs = last && fade ? Math.min(1_500_000L, take * 500L) : 0;
            if (vol < 0.999f || fadeUs > 0) fx.add(new AudioGain(vol, take * 1000L - fadeUs, fadeUs));
            songs.add(new EditedMediaItem.Builder(item).setRemoveVideo(true)
                    .setEffects(new Effects(fx, new ArrayList<Effect>())).build());
            left -= take;
        }
        return new Composition.Builder(video, new EditedMediaItemSequence(songs)).build();
    }

    /** A silent 44.1 kHz stereo WAV file of the given length. */
    private File silence(long ms) throws IOException {
        int rate = 44100, ch = 2;
        long data = ms * rate / 1000 * ch * 2;
        File f = File.createTempFile("gap", ".wav", getContext().getCacheDir());
        temps.add(f);
        try (FileOutputStream o = new FileOutputStream(f)) {
            ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes()).putInt((int) (36 + data)).put("WAVE".getBytes()).put("fmt ".getBytes())
                    .putInt(16).putShort((short) 1).putShort((short) ch).putInt(rate).putInt(rate * ch * 2)
                    .putShort((short) (ch * 2)).putShort((short) 16).put("data".getBytes()).putInt((int) data);
            o.write(h.array());
            byte[] zeros = new byte[65536];
            for (long left = data; left > 0; ) {
                int n = (int) Math.min(zeros.length, left);
                o.write(zeros, 0, n);
                left -= n;
            }
        }
        return f;
    }

    /** Volume, optionally fading to silence from fadeStartUs over fadeLenUs. 16-bit or float PCM. */
    @androidx.annotation.OptIn(markerClass = UnstableApi.class)
    private static final class AudioGain extends BaseAudioProcessor {
        private final float gain;
        private final long fadeStartUs, fadeLenUs;
        private int rate = 44100, channels = 2, encoding = C.ENCODING_PCM_16BIT;
        private long frames;

        AudioGain(float gain, long fadeStartUs, long fadeLenUs) {
            this.gain = gain;
            this.fadeStartUs = fadeStartUs;
            this.fadeLenUs = fadeLenUs;
        }

        @Override
        protected AudioProcessor.AudioFormat onConfigure(AudioProcessor.AudioFormat in) throws AudioProcessor.UnhandledAudioFormatException {
            if (in.encoding != C.ENCODING_PCM_16BIT && in.encoding != C.ENCODING_PCM_FLOAT)
                throw new AudioProcessor.UnhandledAudioFormatException(in);
            rate = Math.max(1, in.sampleRate);
            channels = Math.max(1, in.channelCount);
            encoding = in.encoding;
            return in;
        }

        @Override
        public void queueInput(ByteBuffer in) {
            int size = in.remaining();
            if (size == 0) return;
            ByteBuffer out = replaceOutputBuffer(size);
            boolean pcm16 = encoding == C.ENCODING_PCM_16BIT;
            int frameBytes = (pcm16 ? 2 : 4) * channels;
            while (in.remaining() >= frameBytes) {
                float g = gain;
                if (fadeLenUs > 0) {
                    long us = frames * 1_000_000L / rate;
                    if (us >= fadeStartUs) g *= Math.max(0f, 1f - (float) (us - fadeStartUs) / fadeLenUs);
                }
                frames++;
                for (int c = 0; c < channels; c++) {
                    if (pcm16) {
                        int v = Math.round(in.getShort() * g);
                        out.putShort((short) Math.max(-32768, Math.min(32767, v)));
                    } else {
                        out.putFloat(in.getFloat() * g);
                    }
                }
            }
            if (in.hasRemaining()) out.put(in);
            out.flip();
        }

        @Override
        protected void onFlush() { frames = 0; }
    }

    // ---------------------------------------------------------- transitions

    /**
     * The effects for clip i of n with a transition at its start and end. "fade" dips to black at every
     * join and also fades in/out at the very start and end; "slide" and "zoom" only act where clips meet.
     * Each clip gets its own timer, started on its first frame, so it does not matter whether the
     * presentation times it is given are relative to the clip or to the whole video.
     */
    private static List<Effect> withTransition(List<Effect> base, String type, long ms, int i, int n, long durMs) {
        List<Effect> l = new ArrayList<>(base);
        if (type == null || "none".equals(type)) return l;
        boolean fade = "fade".equals(type);
        boolean in = i > 0 || fade, out = i < n - 1 || fade;
        if (!in && !out) return l;
        long dur = durMs * 1000L;
        long half = Math.max(40_000L, Math.min(ms * 500L, dur / 2));
        final Ramp r = new Ramp(dur, half, in, out);
        if ("slide".equals(type)) {
            l.add(new MatrixTransformation() {
                @Override
                public android.graphics.Matrix getMatrix(long t) {
                    android.graphics.Matrix m = new android.graphics.Matrix();
                    m.postTranslate(2f * r.in(t) - 2f * r.out(t), 0f);
                    return m;
                }
            });
        } else {
            if ("zoom".equals(type)) {
                l.add(new MatrixTransformation() {
                    @Override
                    public android.graphics.Matrix getMatrix(long t) {
                        float s = 1f + 0.45f * Math.max(r.in(t), r.out(t));
                        android.graphics.Matrix m = new android.graphics.Matrix();
                        m.postScale(s, s);
                        return m;
                    }
                });
            }
            l.add(new RgbMatrix() {
                @Override
                public float[] getMatrix(long t, boolean useHdr) {
                    float k = 1f - Math.max(r.in(t), r.out(t));
                    return new float[]{k, 0, 0, 0, 0, k, 0, 0, 0, 0, k, 0, 0, 0, 0, 1};
                }
            });
        }
        return l;
    }

    /** How far into its fade-in / fade-out a clip is (1 = fully hidden, 0 = fully shown), eased. */
    private static final class Ramp {
        private final long dur, half;
        private final boolean in, out;
        private long t0 = -1;

        Ramp(long dur, long half, boolean in, boolean out) { this.dur = dur; this.half = half; this.in = in; this.out = out; }

        private long rel(long t) {
            if (t0 < 0 && t > 0) t0 = t;       // a call at time 0 can be a setup call, not the first frame
            return t0 < 0 ? 0 : Math.max(0, t - t0);
        }

        private static float ease(float x) { x = Math.max(0f, Math.min(1f, x)); return x * x * (3f - 2f * x); }

        float in(long t) { return !in ? 0f : ease(1f - (float) rel(t) / half); }

        float out(long t) { return !out ? 0f : ease((float) (rel(t) - (dur - half)) / half); }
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
        for (File t : temps) t.delete();
        temps.clear();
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
