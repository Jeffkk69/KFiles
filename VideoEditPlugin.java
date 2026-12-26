package APP_PACKAGE;

import android.content.Context;
import java.nio.ByteBuffer;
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
import androidx.media3.common.audio.SonicAudioProcessor;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.effect.Crop;
import androidx.media3.effect.MatrixTransformation;
import androidx.media3.effect.RgbMatrix;
import androidx.media3.effect.Presentation;
import androidx.media3.effect.ScaleAndRotateTransformation;
import androidx.media3.effect.SpeedChangeEffect;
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

            JSONArray segments = parts.getJSONObject(index).getJSONArray("segments");
            // transitions: each segment may carry "tr" (the transition between it and the next one);
            // "ends" is the fade at the very start and end. Older calls send one global "transition" instead.
            Tx global = txOf(call.getData().optJSONObject("transition"));
            Tx ends = call.getData().has("ends") ? txOf(call.getData().optJSONObject("ends"))
                    : (global != null && global.dip() ? global : null);
            JSONObject mu = musicOf();
            float orig = (mu == null ? 1f : (float) mu.optDouble("orig", 1.0)) * (float) call.getData().optDouble("volume", 1.0);
            segments = withSpeed(segments, call.getData().optJSONObject("speed"), src);

            // length of every segment (ms), so transitions and the music know where clips end
            int n = segments.length();
            long[] len = new long[n], srcLen = new long[n];   // finished length and original length
            long total = 0, srcDur = -1;
            for (int i = 0; i < n; i++) {
                JSONObject s = segments.getJSONObject(i);
                long to = s.getLong("to");
                if (to < 0) { if (srcDur < 0) srcDur = durMs(src); to = srcDur; }
                srcLen[i] = Math.max(1, to - s.getLong("from"));
                len[i] = Math.max(1, (long) (srcLen[i] / s.optDouble("speed", 1.0)));
                total += len[i];
            }

            // where the music starts and stops in the finished video (its range is given in the original's time)
            long rf = mu == null ? 0 : mu.optLong("from", 0), rt = mu == null ? -1 : mu.optLong("to", -1);
            if (rt < 0) rt = Long.MAX_VALUE;
            long musicStart = -1, musicEnd = total, off = 0;
            for (int i = 0; i < n; i++) {
                long sf = segments.getJSONObject(i).getLong("from");
                double sp = segments.getJSONObject(i).optDouble("speed", 1.0);
                if (musicStart < 0 && rf <= sf + srcLen[i]) musicStart = off + (long) (Math.max(0, rf - sf) / sp);
                if (rt >= sf) musicEnd = off + Math.min(len[i], (long) ((rt - sf) / sp));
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
                Tx tin = i > 0 ? joinTx(segments.getJSONObject(i - 1), global) : ends;
                Tx tout = i < n - 1 ? joinTx(s, global) : ends;
                float sp = (float) s.optDouble("speed", 1.0);
                List<AudioProcessor> sound = audioFx(orig);
                List<Effect> picture = new ArrayList<>(video);
                if (sp != 1f) {
                    SonicAudioProcessor sonic = new SonicAudioProcessor();   // changes tempo, keeps the pitch
                    sonic.setSpeed(sp);
                    sound.add(0, sonic);
                    picture.add(0, new SpeedChangeEffect(sp));   // first, so transitions are timed on the new length
                }
                items.add(new EditedMediaItem.Builder(item)
                        .setRemoveAudio(call.getBoolean("mute", false))
                        .setEffects(new Effects(sound, withTransition(picture, tin, tout, len[i])))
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

            Tx g = txOf(call.getData().optJSONObject("transition"));
            Tx gEnds = g != null && g.dip() ? g : null;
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
                        .setEffects(new Effects(audioFx(orig), withTransition(video, i > 0 ? g : gEnds, i < count - 1 ? g : gEnds, d)))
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

    /** Cuts the segments at the edges of the speed range and marks the pieces inside it. */
    private static JSONArray withSpeed(JSONArray segments, JSONObject speed, File src) throws Exception {
        if (speed == null) return segments;
        double rate = Math.max(0.25, Math.min(4.0, speed.optDouble("rate", 1.0)));
        if (rate == 1.0) return segments;
        long a = speed.optLong("from", 0), b = speed.optLong("to", -1);
        if (b < 0) b = Long.MAX_VALUE;
        JSONArray out = new JSONArray();
        long dur = -1;
        for (int i = 0; i < segments.length(); i++) {
            JSONObject s = segments.getJSONObject(i);
            long from = s.getLong("from"), to = s.getLong("to");
            if (to < 0) { if (dur < 0) dur = durMs(src); to = dur; }
            List<Long> at = new ArrayList<>();
            at.add(from);
            if (a > from + 50 && a < to - 50) at.add(a);
            if (b > from + 50 && b < to - 50) at.add(b);
            at.add(to);
            for (int k = 0; k + 1 < at.size(); k++) {
                JSONObject p = new JSONObject().put("from", (long) at.get(k)).put("to", (long) at.get(k + 1));
                long mid = (at.get(k) + at.get(k + 1)) / 2;
                if (mid >= a && mid < b) p.put("speed", rate);
                if (k + 2 < at.size()) p.put("tr", new JSONObject().put("type", "none"));   // not a real cut
                else if (s.has("tr")) p.put("tr", s.get("tr"));
                out.put(p);
            }
        }
        return out;
    }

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
        if (Math.abs(orig - 1f) > 0.001f) l.add(new AudioGain(Math.max(0f, orig), 0, 0, 0));
        return l;
    }

    /**
     * The video, plus the music mixed under it between startMs and endMs of the finished video.
     * The song is cut to that length (repeated if shorter) and fades out at its end if asked. To start
     * later than the beginning, the first song item is held back by that much silence inside its own
     * audio processing, so the music track never changes format.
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
        for (long left = want; left > 0 && songs.size() < 300; ) {
            long take = Math.min(songMs, left);
            boolean last = left - take <= 0;
            MediaItem.ClippingConfiguration.Builder clip = new MediaItem.ClippingConfiguration.Builder().setStartPositionMs(0);
            if (take < songMs) clip.setEndPositionMs(take);
            MediaItem item = new MediaItem.Builder().setUri(Uri.fromFile(song)).setClippingConfiguration(clip.build()).build();
            List<AudioProcessor> fx = new ArrayList<>();
            long fadeUs = last && fade ? Math.min(1_500_000L, take * 500L) : 0;
            long delayUs = songs.isEmpty() ? start * 1000L : 0;   // the song begins 'start' into the video
            long inUs = songs.isEmpty() && mu.optBoolean("fadeIn", false) ? Math.min(1_500_000L, take * 500L) : 0;
            if (vol < 0.999f || fadeUs > 0 || delayUs > 0 || inUs > 0) {
                AudioGain gain = new AudioGain(vol, take * 1000L - fadeUs, fadeUs, delayUs);
                gain.fadeInUs = inUs;
                fx.add(gain);
            }
            songs.add(new EditedMediaItem.Builder(item).setRemoveVideo(true)
                    .setEffects(new Effects(fx, new ArrayList<Effect>())).build());
            left -= take;
        }
        return new Composition.Builder(video, new EditedMediaItemSequence(songs)).build();
    }

    /** Volume, optionally fading to silence from fadeStartUs over fadeLenUs. 16-bit or float PCM. */
    @androidx.annotation.OptIn(markerClass = UnstableApi.class)
    private static final class AudioGain extends BaseAudioProcessor {
        private final float gain;
        private final long fadeStartUs, fadeLenUs, delayUs;
        private int rate = 44100, channels = 2, encoding = C.ENCODING_PCM_16BIT;
        private long frames, delayLeft;
        long fadeInUs;

        AudioGain(float gain, long fadeStartUs, long fadeLenUs, long delayUs) {
            this.gain = gain;
            this.fadeStartUs = fadeStartUs;
            this.fadeLenUs = fadeLenUs;
            this.delayUs = delayUs;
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
            boolean pcm16 = encoding == C.ENCODING_PCM_16BIT;
            int frameBytes = (pcm16 ? 2 : 4) * channels;
            if (delayLeft > 0) {
                // hold the song back: give out a stretch of silence and leave the input untouched for the next call
                int n = (int) Math.min(delayLeft, 8192);
                ByteBuffer quiet = replaceOutputBuffer(n * frameBytes);
                for (int i = 0; i < n * frameBytes; i++) quiet.put((byte) 0);
                quiet.flip();
                delayLeft -= n;
                return;
            }
            ByteBuffer out = replaceOutputBuffer(size);
            while (in.remaining() >= frameBytes) {
                float g = gain;
                if (fadeInUs > 0) g *= Math.min(1f, (float) (frames * 1_000_000L / rate) / fadeInUs);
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
        protected void onFlush() { frames = 0; delayLeft = delayUs * rate / 1_000_000L; }
    }

    // ---------------------------------------------------------- transitions

    /** One transition: its name and its total length (both halves together). */
    private static final class Tx {
        final String type; final long ms;
        Tx(String type, long ms) { this.type = type; this.ms = ms; }
        boolean dip() { return "fade".equals(type) || "flash".equals(type); }
    }

    private static Tx txOf(JSONObject o) {
        if (o == null) return null;
        String t = o.optString("type", "none");
        return "none".equals(t) ? null : new Tx(t, o.optLong("ms", 600));
    }

    /** The transition after this segment: its own "tr" if it has one, else the global one. */
    private static Tx joinTx(JSONObject seg, Tx global) {
        return seg.has("tr") ? txOf(seg.optJSONObject("tr")) : global;
    }

    /** Movement / scale for one half of a transition. p: 0 = shown normally, 1 = fully hidden. */
    private static void geometry(android.graphics.Matrix m, String ty, float p, boolean arriving) {
        switch (ty) {
            case "zoom":                       // punch in on the way out, settle from a close-up on the way in
                m.postScale(1f + 0.6f * p, 1f + 0.6f * p);
                break;
            case "whip":                       // fast sideways whip, stretched like motion blur
                m.postScale(1f + 0.5f * p, 1f);
                m.postTranslate(arriving ? 2.2f * p : -2.2f * p, 0f);
                break;
            case "shutter":                    // squashes to a line and opens again, like an old TV
                m.postScale(1f, Math.max(0.012f, 1f - p));
                break;
            case "pop": {                      // shrinks in from small, grows away
                float s = arriving ? 1f - 0.4f * p : 1f + 0.4f * p;
                m.postScale(s, s);
                break;
            }
            case "rise":                       // new clip rises from below, old one lifts away
                m.postTranslate(0f, arriving ? -2.2f * p : 2.2f * p);
                break;
            default: break;
        }
    }

    private static float[] colour(String ty, float p) {
        if ("flash".equals(ty)) {              // dip to white: scale towards 0 and add white
            float w = p * p * (3f - 2f * p);
            float k = 1f - w;
            return new float[]{k, 0, 0, 0, 0, k, 0, 0, 0, 0, k, 0, w, w, w, 1};
        }
        float k;
        switch (ty) {
            case "fade": k = 1f - p; break;
            case "zoom": k = 1f - p * p; break;
            case "whip": k = 1f - 0.35f * p; break;
            case "shutter": k = 1f - 0.6f * p * p; break;
            case "pop": k = 1f - p; break;
            case "rise": k = 1f - 0.4f * p; break;
            default: k = 1f;
        }
        return new float[]{k, 0, 0, 0, 0, k, 0, 0, 0, 0, k, 0, 0, 0, 0, 1};
    }

    /**
     * The effects for one clip. tin is the transition arriving at its start (null = none) and tout the one
     * leaving at its end; they can be different kinds. Clips play one after the other, so every transition
     * is two halves: the clip leaving (out) and the next one arriving (in).
     * Each clip gets its own timer, started on its first frame, so it does not matter whether the
     * presentation times it is given are relative to the clip or to the whole video.
     */
    private static List<Effect> withTransition(List<Effect> base, Tx tin, Tx tout, long durMs) {
        List<Effect> l = new ArrayList<>(base);
        if (tin == null && tout == null) return l;
        long dur = durMs * 1000L;
        long hin = tin == null ? 0 : Math.max(40_000L, Math.min(tin.ms * 500L, dur / 2));
        long hout = tout == null ? 0 : Math.max(40_000L, Math.min(tout.ms * 500L, dur / 2));
        final Ramp r = new Ramp(dur, hin, hout, tin != null, tout != null);
        final String a = tin == null ? "" : tin.type, b = tout == null ? "" : tout.type;
        if ((tin != null && !tin.dip()) || (tout != null && !tout.dip())) {
            l.add(new MatrixTransformation() {
                @Override
                public android.graphics.Matrix getMatrix(long t) {
                    float pi = r.in(t), po = r.out(t);
                    android.graphics.Matrix m = new android.graphics.Matrix();
                    if (pi > 0 && pi >= po) geometry(m, a, pi, true);
                    else if (po > 0) geometry(m, b, po, false);
                    return m;
                }
            });
        }
        l.add(new RgbMatrix() {
            @Override
            public float[] getMatrix(long t, boolean useHdr) {
                float pi = r.in(t), po = r.out(t);
                if (pi > 0 && pi >= po) return colour(a, pi);
                if (po > 0) return colour(b, po);
                return colour("", 0f);
            }
        });
        return l;
    }

    /** How far into its fade-in / fade-out a clip is (1 = fully hidden, 0 = fully shown), eased. */
    private static final class Ramp {
        private final long dur, hin, hout;
        private final boolean in, out;
        private long t0 = -1;

        Ramp(long dur, long hin, long hout, boolean in, boolean out) { this.dur = dur; this.hin = hin; this.hout = hout; this.in = in; this.out = out; }

        private long rel(long t) {
            if (t0 < 0 && t > 0) t0 = t;       // a call at time 0 can be a setup call, not the first frame
            return t0 < 0 ? 0 : Math.max(0, t - t0);
        }

        private static float ease(float x) { x = Math.max(0f, Math.min(1f, x)); return x * x * (3f - 2f * x); }

        float in(long t) { return !in ? 0f : ease(1f - (float) rel(t) / hin); }

        float out(long t) { return !out ? 0f : ease((float) (rel(t) - (dur - hout)) / hout); }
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

    /** A small picture from a video, for the file list when the web view cannot make one. */
    @PluginMethod
    public void thumb(PluginCall c) {
        new Thread(() -> {
            MediaMetadataRetriever m = new MediaMetadataRetriever();
            try {
                m.setDataSource(c.getString("path"));
                Bitmap b = m.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                if (b == null) { c.reject("No picture"); return; }
                float k = Math.min(1f, 320f / Math.min(b.getWidth(), b.getHeight()));
                Bitmap s = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * k)), Math.max(1, Math.round(b.getHeight() * k)), true);
                java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
                s.compress(Bitmap.CompressFormat.JPEG, 75, o);
                JSObject r = new JSObject();
                r.put("jpg", android.util.Base64.encodeToString(o.toByteArray(), android.util.Base64.NO_WRAP));
                c.resolve(r);
            } catch (Exception e) {
                c.reject("No picture: " + e.getMessage());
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
