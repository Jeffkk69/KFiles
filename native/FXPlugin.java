package com.jeff.filex;
import android.content.Intent;
import android.net.Uri;
import android.database.Cursor;
import android.provider.DocumentsContract;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import com.getcapacitor.*;
import com.getcapacitor.annotation.CapacitorPlugin;
import android.util.Base64;
import java.io.*;
import java.util.*;
import android.view.WindowManager;
import android.media.MediaScannerConnection;
import java.util.zip.*;
import android.webkit.MimeTypeMap;
import androidx.core.content.FileProvider;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;

@CapacitorPlugin(name = "FX")
public class FXPlugin extends Plugin {
  // FileProvider that also reports mime_type and last_modified, which browsers read when uploading.
  // AndroidManifest: the ".fxprovider" <provider> must use android:name="<package>.FXPlugin$FXProvider"
  public static class FXProvider extends FileProvider {
    @Override public android.database.Cursor query(Uri u, String[] proj, String sel, String[] args, String sort) {
      android.database.Cursor c = super.query(u, null, sel, args, sort);
      if (proj == null) proj = new String[]{"_display_name", "_size", "mime_type", "last_modified"};
      android.database.MatrixCursor m = new android.database.MatrixCursor(proj, 1);
      Object[] row = new Object[proj.length];
      boolean ok = c.moveToFirst();
      for (int i = 0; ok && i < proj.length; i++) {
        int k = c.getColumnIndex(proj[i]);
        if (proj[i].equals("mime_type")) row[i] = getType(u);
        else if (proj[i].equals("last_modified")) {
          try (android.os.ParcelFileDescriptor f = openFile(u, "r")) {
            row[i] = android.system.Os.fstat(f.getFileDescriptor()).st_mtime * 1000L;
          } catch (Exception e) {}
        } else if (k >= 0) row[i] = proj[i].equals("_size") ? (Object) c.getLong(k) : c.getString(k);
      }
      if (ok) m.addRow(row);
      c.close();
      return m;
    }
  }
  // ---- act as a file picker for other apps (PickerActivity): return the chosen file(s) as content:// URIs ----
  @PluginMethod public void mode(PluginCall c) {
    android.app.Activity a = getActivity(); JSObject o = new JSObject();
    boolean p = a instanceof PickerActivity;
    o.put("pick", p); o.put("multi", p && a.getIntent() != null && a.getIntent().getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false));
    c.resolve(o);
  }
  @PluginMethod public void pick(PluginCall c) {
    try {
      android.app.Activity a = getActivity();
      List<Uri> us = new ArrayList<>(); List<String> ms = new ArrayList<>();
      for (Object p : c.getArray("paths").toList()) {
        File f = new File(p.toString()); if (!f.isFile()) continue;
        us.add(uri(f.getPath()));
        String m = mime(f.getPath()); if (m.equals("*/*")) m = "application/octet-stream";
        if (!ms.contains(m)) ms.add(m);
      }
      if (us.isEmpty()) { done(c, false); return; }
      // real mime types on the clip + result (browsers use them to validate the picked file)
      android.content.ClipData cd = new android.content.ClipData(new android.content.ClipDescription("files", ms.toArray(new String[0])), new android.content.ClipData.Item(us.get(0)));
      for (int i = 1; i < us.size(); i++) cd.addItem(new android.content.ClipData.Item(us.get(i)));
      Intent r = new Intent(); r.setClipData(cd);
      if (us.size() == 1) r.setDataAndType(us.get(0), ms.get(0)); else r.setData(us.get(0));
      r.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
      // also grant read access to the calling app directly (the browser) so uploads can read the bytes
      String pk = a.getCallingPackage();
      if (pk != null) for (Uri u : us) { try { a.grantUriPermission(pk, u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception e) {} }
      a.setResult(android.app.Activity.RESULT_OK, r); done(c, true); a.finish();
    } catch (Exception e) { done(c, false); }
  }
  @PluginMethod public void cancel(PluginCall c) { android.app.Activity a = getActivity(); a.setResult(android.app.Activity.RESULT_CANCELED); c.resolve(); a.finish(); }
  @PluginMethod public void access(PluginCall c) {
    boolean ok = Build.VERSION.SDK_INT >= 30 ? Environment.isExternalStorageManager()
      : getContext().checkSelfPermission("android.permission.READ_EXTERNAL_STORAGE") == 0;
    JSObject o = new JSObject(); o.put("ok", ok); c.resolve(o);
  }
  @PluginMethod public void request(PluginCall c) {
    try {
      if (Build.VERSION.SDK_INT >= 30) {
        Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + getContext().getPackageName()));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(i);
      } else getActivity().requestPermissions(new String[]{"android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE"}, 1);
    } catch (Exception e) {}
    c.resolve();
  }
  // every mounted volume, including USB flash drives (which often have no app-specific folder)
  @PluginMethod public void roots(PluginCall c) {
    String main = Environment.getExternalStorageDirectory().getAbsolutePath();
    Map<String, String> vols = new LinkedHashMap<>(); vols.put(main, "Internal storage"); Map<String, String> ids = new HashMap<>();
    android.os.storage.StorageManager sm = (android.os.storage.StorageManager) getContext().getSystemService(android.content.Context.STORAGE_SERVICE);
    for (android.os.storage.StorageVolume v : sm.getStorageVolumes()) {
      String state = v.getState();
      if (v.isPrimary() || !(state.equals(Environment.MEDIA_MOUNTED) || state.equals(Environment.MEDIA_MOUNTED_READ_ONLY))) continue;
      File d = null;
      if (Build.VERSION.SDK_INT >= 30) d = v.getDirectory();
      else try { d = new File((String) v.getClass().getMethod("getPath").invoke(v)); } catch (Exception e) {}
      if (d == null && v.getUuid() != null) d = new File("/storage/" + v.getUuid());
      if (d == null) continue;
      String name = v.getDescription(getContext());
      vols.put(d.getAbsolutePath(), name); if (v.getUuid() != null) ids.put(d.getAbsolutePath(), v.getUuid());
    }
    JSArray a = new JSArray();
    for (Map.Entry<String, String> e : vols.entrySet()) {
      File f = new File(e.getKey()); JSObject o = new JSObject(); o.put("path", e.getKey()); o.put("name", e.getValue());
      o.put("free", f.getFreeSpace()); o.put("total", f.getTotalSpace());
      if (!e.getKey().equals(main)) {
        o.put("removable", true);
        if (f.listFiles() == null) { Uri t = tree(ids.get(e.getKey())); if (t == null) o.put("locked", true); else { o.put("saf", t.toString()); o.put("uuid", ids.get(e.getKey())); } }
      }
      a.put(o);
    }
    JSObject r = new JSObject(); r.put("roots", a); c.resolve(r);
  }
  @PluginMethod public void list(PluginCall c) {
    String p = c.getString("path"); JSArray a = new JSArray();
    Uri[] s = saf(p);
    if (s == null) {
      File[] fs = new File(p).listFiles();
      if (fs != null) for (File f : fs) a.put(item(f.getName(), f.isDirectory(), f.length(), f.lastModified()));
    } else {
      Uri kids = DocumentsContract.buildChildDocumentsUriUsingTree(s[0], DocumentsContract.getDocumentId(s[1]));
      try (Cursor q = cr().query(kids, COLS, null, null, null)) {
        while (q != null && q.moveToNext()) a.put(item(q.getString(0), DocumentsContract.Document.MIME_TYPE_DIR.equals(q.getString(1)), q.getLong(2), q.getLong(3)));
      } catch (Exception e) {}
    }
    JSObject r = new JSObject(); r.put("files", a); c.resolve(r);
  }
  @PluginMethod public void mkdir(PluginCall c) { done(c, mk(c.getString("path"))); }
  @PluginMethod public void rename(PluginCall c) { String f = c.getString("from"), t = c.getString("to"); done(c, saf(f) == null ? new File(f).renameTo(new File(t)) : mv(f, t)); }
  @PluginMethod public void remove(PluginCall c) { done(c, rm(c.getString("path"))); }
  @PluginMethod public void copy(PluginCall c) {
    try { cpAny(c.getString("from"), c.getString("to")); done(c, true); } catch (Exception e) { done(c, false); }
  }
  @PluginMethod public void move(PluginCall c) { done(c, mv(c.getString("from"), c.getString("to"))); }
  @PluginMethod public void write(PluginCall c) {
    try (OutputStream o = out(c.getString("path"))) { o.write(Base64.decode(c.getString("data"), Base64.DEFAULT)); done(c, true); }
    catch (Exception e) { done(c, false); }
  }
  private JSObject info(File f) { JSObject o = new JSObject(); o.put("name", f.getName()); o.put("dir", f.isDirectory()); o.put("size", f.length()); o.put("mtime", f.lastModified()); o.put("path", f.getAbsolutePath()); return o; }
  @PluginMethod public void search(PluginCall c) {
    String q = c.getString("q", "").toLowerCase(); Set<String> ex = new HashSet<>();
    try { if (c.getArray("exts") != null) for (Object o : c.getArray("exts").toList()) ex.add(o.toString()); } catch (Exception e) {}
    List<File> out = new ArrayList<>(); walk(new File(c.getString("path")), q, ex, out, Boolean.TRUE.equals(c.getBoolean("hidden")));
    if (Boolean.TRUE.equals(c.getBoolean("recent"))) Collections.sort(out, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
    if (Boolean.TRUE.equals(c.getBoolean("big"))) Collections.sort(out, (a, b) -> Long.compare(b.length(), a.length()));
    JSArray a = new JSArray(); int n = 0, max = c.getInt("max", 500);
    for (File f : out) { if (n++ >= max) break; a.put(info(f)); }
    JSObject r = new JSObject(); r.put("files", a); c.resolve(r);
  }
  private void walk(File d, String q, Set<String> ex, List<File> out, boolean hid) {
    File[] fs = d.listFiles(); if (fs == null || out.size() > 20000) return;
    for (File f : fs) {
      String n = f.getName(), l = n.toLowerCase(); if (!hid && n.startsWith(".")) continue;
      if (f.isDirectory()) { if (!n.equals("Android")) walk(f, q, ex, out, hid); if (ex.isEmpty() && !q.isEmpty() && l.contains(q)) out.add(f); }
      else if (l.contains(q) && (ex.isEmpty() || ex.contains(l.substring(l.lastIndexOf('.') + 1)))) out.add(f);
    }
  }
  @PluginMethod public void size(PluginCall c) { long[] t = new long[2]; sz(new File(c.getString("path")), t); JSObject o = new JSObject(); o.put("bytes", t[0]); o.put("count", t[1]); c.resolve(o); }
  private void sz(File f, long[] t) { if (f.isDirectory()) { File[] k = f.listFiles(); if (k != null) for (File x : k) sz(x, t); } else { t[0] += f.length(); t[1]++; } }
  @PluginMethod public void unzip(PluginCall c) {
    try {
      File to = new File(c.getString("to")); to.mkdirs(); String root = to.getCanonicalPath() + File.separator;
      try (ZipInputStream z = new ZipInputStream(new FileInputStream(c.getString("from")))) {
        ZipEntry e; byte[] b = new byte[65536];
        while ((e = z.getNextEntry()) != null) {
          File f = new File(to, e.getName()); if (!f.getCanonicalPath().startsWith(root)) continue;
          if (e.isDirectory()) { f.mkdirs(); continue; }
          f.getParentFile().mkdirs();
          try (OutputStream o = new FileOutputStream(f)) { int n; while ((n = z.read(b)) > 0) o.write(b, 0, n); }
        }
      }
      done(c, true);
    } catch (Exception e) { done(c, false); }
  }
  @PluginMethod public void zip(PluginCall c) {
    try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(c.getString("to")))) {
      for (Object p : c.getArray("paths").toList()) { File f = new File(p.toString()); zadd(z, f, f.getName()); }
      done(c, true);
    } catch (Exception e) { done(c, false); }
  }
  private void zadd(ZipOutputStream z, File f, String n) throws IOException {
    if (f.isDirectory()) { File[] k = f.listFiles(); if (k != null) for (File x : k) zadd(z, x, n + "/" + x.getName()); return; }
    z.putNextEntry(new ZipEntry(n));
    try (InputStream i = new FileInputStream(f)) { byte[] b = new byte[65536]; int r; while ((r = i.read(b)) > 0) z.write(b, 0, r); }
    z.closeEntry();
  }
  private Uri uri(String p) { Uri[] s = saf(p); if (s != null) return s[1]; return FileProvider.getUriForFile(getContext(), getContext().getPackageName() + ".fxprovider", new File(p)); }
  private String mime(String p) { String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(p.substring(p.lastIndexOf('.') + 1).toLowerCase()); return m == null ? "*/*" : m; }
  @PluginMethod public void open(PluginCall c) {
    try {
      String p = c.getString("path");
      String lp = p.toLowerCase(); if (lp.endsWith(".html") || lp.endsWith(".htm")) { openHtml(c, p); return; }
      Intent i = new Intent(Intent.ACTION_VIEW); i.setDataAndType(uri(p), mime(p));
      i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(i); done(c, true);
    } catch (Exception e) { done(c, false); }
  }
  // install an .apk through the PackageInstaller session API: reads the file directly (no FileProvider/URI grants),
  // shows the system confirm dialog, and reports the real result back (success / cancelled / the system's error text)
  @PluginMethod public void install(PluginCall c) {
    try {
      final android.content.Context ctx = getContext();
      String p = c.getString("path");
      if (Build.VERSION.SDK_INT >= 26 && !ctx.getPackageManager().canRequestPackageInstalls()) {
        Intent s = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.getPackageName()));
        s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); ctx.startActivity(s);
        JSObject o = new JSObject(); o.put("ok", false); o.put("error", "Allow installs from this app, then tap the APK again"); c.resolve(o); return;
      }
      File f = new File(p);
      if (!f.isFile()) { JSObject o = new JSObject(); o.put("ok", false); o.put("error", "APK file not found"); c.resolve(o); return; }
      final android.content.pm.PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
      android.content.pm.PackageInstaller.SessionParams sp = new android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL);
      sp.setSize(f.length());
      final int id = pi.createSession(sp);
      android.content.pm.PackageInstaller.Session ses = pi.openSession(id);
      try {
        try (java.io.InputStream in = new java.io.FileInputStream(f); java.io.OutputStream out = ses.openWrite("base.apk", 0, f.length())) {
          byte[] buf = new byte[65536]; int n; while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
          ses.fsync(out);
        }
        final String action = ctx.getPackageName() + ".FX_INSTALL_" + id;
        android.content.BroadcastReceiver rc = new android.content.BroadcastReceiver() {
          @Override public void onReceive(android.content.Context x, Intent r) {
            int st = r.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS, -1);
            if (st == android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION) {
              Intent a = r.getParcelableExtra(Intent.EXTRA_INTENT);
              if (a != null) { a.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); x.startActivity(a); }
              return;
            }
            try { x.unregisterReceiver(this); } catch (Exception e) { }
            JSObject o = new JSObject(); o.put("ok", st == android.content.pm.PackageInstaller.STATUS_SUCCESS);
            if (st != android.content.pm.PackageInstaller.STATUS_SUCCESS)
              o.put("error", st == android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED ? "Install cancelled"
                  : "Install failed: " + r.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE));
            c.resolve(o);
          }
        };
        androidx.core.content.ContextCompat.registerReceiver(ctx, rc, new android.content.IntentFilter(action), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
        Intent ri = new Intent(action).setPackage(ctx.getPackageName());
        int fl = android.app.PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? android.app.PendingIntent.FLAG_MUTABLE : 0);
        ses.commit(android.app.PendingIntent.getBroadcast(ctx, id, ri, fl).getIntentSender());
      } finally { ses.close(); }
    } catch (Exception e) {
      JSObject o = new JSObject(); o.put("ok", false); o.put("error", "Install failed: " + e); c.resolve(o);
    }
  }
  // lock the screen to portrait / landscape for the video player ("auto" frees it again)
  @PluginMethod public void orient(final PluginCall c) {
    final String m = c.getString("mode", "auto");
    getActivity().runOnUiThread(new Runnable() { public void run() {
      int o = m.equals("land") ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            : m.equals("port") ? android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            : android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
      getActivity().setRequestedOrientation(o); c.resolve();
    }});
  }
  private void copyFile(File a, File b) throws java.io.IOException {
    try (java.io.InputStream in = new java.io.FileInputStream(a); java.io.OutputStream out = new java.io.FileOutputStream(b)) {
      byte[] buf = new byte[65536]; int n; while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }
  }
  @PluginMethod public void share(PluginCall c) {
    try {
      ArrayList<Uri> u = new ArrayList<>(); for (Object p : c.getArray("paths").toList()) { File f = new File(p.toString()); if (f.isFile()) u.add(uri(f.getPath())); }
      Intent i = new Intent(Intent.ACTION_SEND_MULTIPLE); i.setType("*/*"); i.putParcelableArrayListExtra(Intent.EXTRA_STREAM, u);
      i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); Intent ch = Intent.createChooser(i, "Share"); ch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(ch); done(c, true);
    } catch (Exception e) { done(c, false); }
  }
  @PluginMethod public void vault(PluginCall c) { File d = new File(getContext().getFilesDir(), "vault"); d.mkdirs(); JSObject o = new JSObject(); o.put("path", d.getAbsolutePath()); c.resolve(o); }
  @PluginMethod public void secure(PluginCall c) {
    final boolean on = Boolean.TRUE.equals(c.getBoolean("on"));
    getActivity().runOnUiThread(() -> { if (on) getActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE); else getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE); });
    c.resolve();
  }
  @PluginMethod public void scan(PluginCall c) {
    try { List<Object> l = c.getArray("paths").toList(); String[] p = new String[l.size()]; for (int i = 0; i < p.length; i++) p[i] = l.get(i).toString(); MediaScannerConnection.scanFile(getContext(), p, null, null); } catch (Exception e) {}
    c.resolve();
  }
  private boolean at(byte[] b, int o, String s) { if (b.length < o + s.length()) return false; for (int i = 0; i < s.length(); i++) if (b[o + i] != (byte) s.charAt(i)) return false; return true; }
  private String kind(byte[] b, int n) {
    if (n >= 12 && at(b, 4, "ftyp")) { String m = new String(b, 8, 4); if (m.equals("M4A ")) return "m4a"; if (m.equals("qt  ")) return "mov"; if (m.startsWith("3g")) return "3gp"; if (m.startsWith("hei") || m.equals("mif1")) return "heic"; return "mp4"; }
    if (n >= 4 && (b[0] & 255) == 0x1A && (b[1] & 255) == 0x45 && (b[2] & 255) == 0xDF && (b[3] & 255) == 0xA3) return new String(b, 0, Math.min(n, 64)).contains("webm") ? "webm" : "mkv";
    if (at(b, 0, "RIFF")) { if (at(b, 8, "AVI ")) return "avi"; if (at(b, 8, "WAVE")) return "wav"; if (at(b, 8, "WEBP")) return "webp"; }
    if (at(b, 0, "ID3")) return "mp3";
    if (n > 2 && (b[0] & 255) == 0xFF && (b[1] & 255) == 0xD8 && (b[2] & 255) == 0xFF) return "jpg";
    if (n > 1 && (b[0] & 255) == 0xFF && (b[1] & 0xE0) == 0xE0) return (b[1] & 0xF6) == 0xF0 ? "aac" : "mp3";
    if (at(b, 0, "OggS")) return "ogg";
    if (at(b, 0, "fLaC")) return "flac";
    if ((b[0] & 255) == 0x89 && at(b, 1, "PNG")) return "png";
    if (at(b, 0, "GIF8")) return "gif";
    if (at(b, 0, "%PDF")) return "pdf";
    if (at(b, 0, "PK")) return "zip";
    for (int i = 0; i < n; i++) { int v = b[i] & 255; if (v < 9 || (v > 13 && v < 32 && v != 27)) return ""; }
    return n > 0 ? "txt" : "";
  }
  @PluginMethod public void sniff(PluginCall c) {
    String k = "";
    try (InputStream i = new FileInputStream(c.getString("path"))) { byte[] b = new byte[512]; int n = i.read(b); if (n > 0) k = kind(b, n); } catch (Exception e) {}
    JSObject o = new JSObject(); o.put("kind", k); c.resolve(o);
  }
  @PluginMethod public void alias(PluginCall c) {
    try {
      File d = new File(getContext().getCacheDir(), "alias"); d.mkdirs(); String p = c.getString("path");
      File l = new File(d, Integer.toHexString(p.hashCode()) + "." + c.getString("ext"));
      if (!l.exists()) android.system.Os.symlink(p, l.getAbsolutePath());
      JSObject o = new JSObject(); o.put("path", l.getAbsolutePath()); c.resolve(o);
    } catch (Exception e) { c.reject("alias failed"); }
  }

  // ---- HTML files: browsers can't open content:// pages, so serve the file on loopback and open it by http ----
  private static java.net.ServerSocket webSrv; private static String webTok;
  private synchronized int webPort() throws IOException {
    if (webSrv == null || webSrv.isClosed()) {
      java.security.SecureRandom r = new java.security.SecureRandom();
      webTok = Long.toHexString(r.nextLong() & Long.MAX_VALUE) + Long.toHexString(r.nextLong() & Long.MAX_VALUE);
      final java.net.ServerSocket s = new java.net.ServerSocket(0, 20, java.net.InetAddress.getByName("127.0.0.1")); webSrv = s;
      new Thread(() -> { while (!s.isClosed()) { try { final java.net.Socket k = s.accept(); new Thread(() -> webServe(k)).start(); } catch (IOException e) { break; } } }).start();
    }
    return webSrv.getLocalPort();
  }
  private boolean webBlocked(File f) throws IOException {
    String p = f.getCanonicalPath();
    File d = getContext().getFilesDir().getParentFile();       // app-private data: includes the vault
    if (d != null && p.startsWith(d.getCanonicalPath())) return true;
    File x = getContext().getExternalFilesDir(null);
    return x != null && x.getParentFile() != null && p.startsWith(x.getParentFile().getCanonicalPath());
  }
  private void webServe(java.net.Socket k) {
    try (java.net.Socket s = k) {
      s.setSoTimeout(5000);
      BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "ISO-8859-1"));
      String line = r.readLine(), h; while ((h = r.readLine()) != null && h.length() > 0) {}
      String[] t = line == null ? new String[0] : line.split(" ");
      File f = null; boolean get = t.length >= 2 && t[0].equals("GET");
      if (t.length >= 2 && (get || t[0].equals("HEAD"))) {
        String path = Uri.decode(t[1].split("[?#]")[0]), pre = "/" + webTok + "/";
        if (path.startsWith(pre)) { File x = new File("/" + path.substring(pre.length())).getCanonicalFile(); if (x.isFile() && !webBlocked(x)) f = x; }
      }
      OutputStream o = new BufferedOutputStream(s.getOutputStream());
      if (f == null) o.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes("ISO-8859-1"));
      else {
        String m = mime(f.getPath()); if (m.equals("*/*")) m = "application/octet-stream";
        o.write(("HTTP/1.1 200 OK\r\nContent-Type: " + m + "\r\nContent-Length: " + f.length() + "\r\nConnection: close\r\n\r\n").getBytes("ISO-8859-1"));
        if (get) try (InputStream in = new FileInputStream(f)) { byte[] b = new byte[65536]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n); }
      }
      o.flush();
    } catch (Exception e) {}
  }
  private void openHtml(PluginCall c, String p) throws Exception {
    int port = webPort();
    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("http://127.0.0.1:" + port + "/" + webTok + Uri.encode(new File(p).getCanonicalPath(), "/")));
    i.addCategory(Intent.CATEGORY_BROWSABLE); i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    getContext().startActivity(i); done(c, true);
  }
  // the icon an .apk file uses once installed, as a PNG
  @PluginMethod public void apps(final PluginCall c) {
    new Thread(() -> {
      PackageManager pm = getContext().getPackageManager(); JSArray a = new JSArray();
      for (ApplicationInfo ai : pm.getInstalledApplications(0)) try {
        Bitmap b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        Drawable d = ai.loadIcon(pm); d.setBounds(0, 0, 96, 96); d.draw(new Canvas(b));
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(); b.compress(Bitmap.CompressFormat.PNG, 100, o);
        boolean user = (ai.flags & ApplicationInfo.FLAG_SYSTEM) == 0 || (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
        JSObject j = new JSObject(); j.put("name", ai.loadLabel(pm).toString()); j.put("pkg", ai.packageName); j.put("user", user);
        j.put("png", android.util.Base64.encodeToString(o.toByteArray(), android.util.Base64.NO_WRAP)); a.put(j);
      } catch (Exception e) {}
      JSObject r = new JSObject(); r.put("apps", a); c.resolve(r);
    }).start();
  }
  @PluginMethod public void appOpen(PluginCall c) {
    String p = c.getString("pkg");
    Intent i = Boolean.TRUE.equals(c.getBoolean("info")) ? null : getContext().getPackageManager().getLaunchIntentForPackage(p);
    if (i == null) i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.parse("package:" + p));
    try { getActivity().startActivity(i); c.resolve(); } catch (Exception e) { c.reject("Could not open app"); }
  }
  @PluginMethod public void appExport(final PluginCall c) {
    new Thread(() -> {
      try {
        PackageManager pm = getContext().getPackageManager(); String p = c.getString("pkg");
        ApplicationInfo ai = pm.getApplicationInfo(p, 0);
        String n = (ai.loadLabel(pm) + " " + pm.getPackageInfo(p, 0).versionName).replaceAll("[\\\\/:*?\"<>|]", "_");
        File dir = new File(c.getString("dir")); dir.mkdirs();
        String[] splits = ai.splitSourceDirs;
        boolean split = splits != null && splits.length > 0;
        File out = new File(dir, n + (split ? ".apks" : ".apk"));
        List<String> src = new ArrayList<>(); src.add(ai.sourceDir); if (split) Collections.addAll(src, splits);
        try (java.io.OutputStream o = new java.io.FileOutputStream(out)) {
          java.util.zip.ZipOutputStream z = split ? new java.util.zip.ZipOutputStream(o) : null;
          byte[] b = new byte[65536];
          for (String s : src) try (java.io.InputStream in = new java.io.FileInputStream(s)) {
            if (split) z.putNextEntry(new ZipEntry(new File(s).getName()));
            int k; while ((k = in.read(b)) > 0) { if (split) z.write(b, 0, k); else o.write(b, 0, k); }
          }
          if (split) z.finish();
        }
        JSObject r = new JSObject(); r.put("path", out.getAbsolutePath()); r.put("split", split); c.resolve(r);
      } catch (Exception e) { c.reject("Backup failed: " + e.getMessage()); }
    }).start();
  }
  @PluginMethod public void apkIcon(PluginCall c) {
    try {
      String p = c.getString("path"); PackageManager pm = getContext().getPackageManager();
      PackageInfo pi = pm.getPackageArchiveInfo(p, 0);
      if (pi == null || pi.applicationInfo == null) { c.reject("not an apk"); return; }
      ApplicationInfo ai = pi.applicationInfo; ai.sourceDir = p; ai.publicSourceDir = p;
      Drawable d = ai.loadIcon(pm); int n = 192;
      Bitmap b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888); Canvas cv = new Canvas(b);
      d.setBounds(0, 0, n, n); d.draw(cv);
      ByteArrayOutputStream o = new ByteArrayOutputStream(); b.compress(Bitmap.CompressFormat.PNG, 100, o);
      JSObject r = new JSObject(); r.put("png", Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)); c.resolve(r);
    } catch (Exception e) { c.reject("no icon"); }
  }
  // ---- USB drives the app can't read by path: go through the folder Android's picker granted ----
  private static final String[] COLS = {"_display_name", "mime_type", "_size", "last_modified"};
  private android.content.ContentResolver cr() { return getContext().getContentResolver(); }
  private JSObject item(String n, boolean dir, long size, long mtime) { JSObject o = new JSObject(); o.put("name", n); o.put("dir", dir); o.put("size", size); o.put("mtime", mtime); return o; }
  private Uri tree(String uuid) {
    if (uuid != null) for (android.content.UriPermission p : cr().getPersistedUriPermissions())
      if (DocumentsContract.getTreeDocumentId(p.getUri()).equals(uuid + ":")) return p.getUri();
    return null;
  }
  /** {tree, document} for a path on a granted drive, or null for ordinary file paths. */
  private Uri[] saf(String path) {
    for (android.os.storage.StorageVolume v : ((android.os.storage.StorageManager) getContext().getSystemService(android.content.Context.STORAGE_SERVICE)).getStorageVolumes()) {
      File d = Build.VERSION.SDK_INT >= 30 ? v.getDirectory() : null;
      if (v.isPrimary() || v.getUuid() == null) continue;
      String root = d != null ? d.getAbsolutePath() : "/storage/" + v.getUuid();
      if (!(path.equals(root) || path.startsWith(root + "/")) || new File(root).listFiles() != null) continue;
      Uri t = tree(v.getUuid()); if (t == null) return null;
      String rel = path.length() > root.length() ? path.substring(root.length() + 1) : "";
      return new Uri[]{t, DocumentsContract.buildDocumentUriUsingTree(t, v.getUuid() + ":" + rel)};
    }
    return null;
  }
  private String mimeOf(Uri u) { try (Cursor q = cr().query(u, COLS, null, null, null)) { return q != null && q.moveToFirst() ? q.getString(1) : null; } catch (Exception e) { return null; } }
  private boolean isDir(String p) { Uri[] s = saf(p); return s == null ? new File(p).isDirectory() : DocumentsContract.Document.MIME_TYPE_DIR.equals(mimeOf(s[1])); }
  private boolean mk(String p) {
    Uri[] s = saf(p); if (s == null) return new File(p).mkdirs() || new File(p).isDirectory();
    if (mimeOf(s[1]) != null) return true;
    File f = new File(p); if (!mk(f.getParent())) return false;
    try { return DocumentsContract.createDocument(cr(), saf(f.getParent())[1], DocumentsContract.Document.MIME_TYPE_DIR, f.getName()) != null; } catch (Exception e) { return false; }
  }
  private OutputStream out(String p) throws IOException {
    Uri[] s = saf(p); File f = new File(p);
    if (s == null) { f.getParentFile().mkdirs(); return new FileOutputStream(f); }
    if (mimeOf(s[1]) != null) return cr().openOutputStream(s[1], "wt");
    if (!mk(f.getParent())) throw new IOException("No folder");
    Uri n = DocumentsContract.createDocument(cr(), saf(f.getParent())[1], "application/octet-stream", f.getName());
    if (n == null) throw new IOException("Not created");
    return cr().openOutputStream(n, "wt");
  }
  private boolean rm(String p) {
    Uri[] s = saf(p); if (s == null) return del(new File(p));
    try { return DocumentsContract.deleteDocument(cr(), s[1]); } catch (Exception e) { return false; }
  }
  private void cpAny(String from, String to) throws IOException {
    Uri[] a = saf(from), b = saf(to);
    if (a == null && b == null) { cp(new File(from), new File(to)); return; }
    if (to.equals(from) || to.startsWith(from + "/")) throw new IOException("Can't copy into itself");
    if (isDir(from)) {
      if (!mk(to)) throw new IOException("No folder");
      List<String> names = new ArrayList<>();
      if (a == null) { String[] k = new File(from).list(); if (k == null) throw new IOException("Unreadable"); Collections.addAll(names, k); }
      else try (Cursor q = cr().query(DocumentsContract.buildChildDocumentsUriUsingTree(a[0], DocumentsContract.getDocumentId(a[1])), COLS, null, null, null)) {
        if (q == null) throw new IOException("Unreadable");
        while (q.moveToNext()) names.add(q.getString(0));
      }
      for (String n : names) cpAny(from + "/" + n, to + "/" + n);
      return;
    }
    try (InputStream i = a == null ? new FileInputStream(from) : cr().openInputStream(a[1]); OutputStream o = out(to)) {
      byte[] buf = new byte[65536]; int n; while ((n = i.read(buf)) > 0) o.write(buf, 0, n);
    }
  }
  private boolean mv(String from, String to) {
    Uri[] a = saf(from), b = saf(to);
    if (a == null && b == null && new File(from).renameTo(new File(to))) return true;
    try {
      if (a != null && b != null && new File(from).getParent().equals(new File(to).getParent()))
        return DocumentsContract.renameDocument(cr(), a[1], new File(to).getName()) != null;
      cpAny(from, to); return rm(from);
    } catch (Exception e) { return false; }
  }
  // ask for access to a drive with Android's folder picker
  @PluginMethod public void usbGrant(PluginCall c) {
    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
    if (Build.VERSION.SDK_INT >= 29) for (android.os.storage.StorageVolume v : ((android.os.storage.StorageManager) getContext().getSystemService(android.content.Context.STORAGE_SERVICE)).getStorageVolumes()) {
      File d = Build.VERSION.SDK_INT >= 30 ? v.getDirectory() : null;
      if (d != null && d.getAbsolutePath().equals(c.getString("path"))) i = v.createOpenDocumentTreeIntent();
    }
    startActivityForResult(c, i, "usbGranted");
  }
  @com.getcapacitor.annotation.ActivityCallback private void usbGranted(PluginCall c, androidx.activity.result.ActivityResult r) {
    if (c == null) return;
    Intent d = r.getData();
    if (r.getResultCode() != android.app.Activity.RESULT_OK || d == null || d.getData() == null) { done(c, false); return; }
    cr().takePersistableUriPermission(d.getData(), Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    done(c, true);
  }
  // only the system may eject or format, so open its storage screen
  @PluginMethod public void storageSettings(PluginCall c) {
    try { getActivity().startActivity(new Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)); }
    catch (Exception e) { getActivity().startActivity(new Intent(Settings.ACTION_SETTINGS)); }
    c.resolve();
  }
  private void done(PluginCall c, boolean ok) { JSObject o = new JSObject(); o.put("ok", ok); c.resolve(o); }
  private boolean del(File f) {
    if (f.isDirectory()) { File[] k = f.listFiles(); if (k != null) for (File x : k) del(x); }
    return f.delete();
  }
  private void cp(File s, File d) throws IOException {
    if (s.isDirectory()) { d.mkdirs(); File[] k = s.listFiles(); if (k != null) for (File x : k) cp(x, new File(d, x.getName())); return; }
    try (InputStream i = new FileInputStream(s); OutputStream o = new FileOutputStream(d)) {
      byte[] b = new byte[65536]; int n; while ((n = i.read(b)) > 0) o.write(b, 0, n);
    }
  }
}
