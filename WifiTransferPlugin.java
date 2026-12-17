package APP_PACKAGE;

import android.view.WindowManager;
import com.getcapacitor.*;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;

/** Small PIN-protected HTTP file server for the local network. */
@CapacitorPlugin(name = "WifiTransfer")
public class WifiTransferPlugin extends Plugin {
    private ServerSocket server;
    private ExecutorService pool;
    private File root;
    private final List<String> exclude = new ArrayList<>();
    private String pin, token;
    private int fails;

    @PluginMethod
    public synchronized void start(PluginCall call) {
        try {
            shutdown();
            root = new File(call.getString("root")).getCanonicalFile();
            exclude.clear();
            JSArray ex = call.getArray("exclude");
            for (int i = 0; ex != null && i < ex.length(); i++)
                exclude.add(new File(ex.getString(i)).getCanonicalPath());
            String ip = lanAddress();
            if (ip == null) { call.reject("Connect to Wi-Fi first"); return; }
            SecureRandom r = new SecureRandom();
            pin = String.format(Locale.US, "%06d", r.nextInt(1000000));
            token = Long.toHexString(r.nextLong()) + Long.toHexString(r.nextLong());
            fails = 0;
            server = new ServerSocket(8765, 20, InetAddress.getByName(ip));
            pool = Executors.newFixedThreadPool(6);
            final ServerSocket s = server;
            final ExecutorService p = pool;
            new Thread(() -> {
                while (!s.isClosed()) {
                    try { Socket c = s.accept(); p.execute(() -> handle(c)); }
                    catch (Exception e) { break; }
                }
            }).start();
            keepAwake(true);
            JSObject o = new JSObject();
            o.put("url", "http://" + ip + ":8765");
            o.put("pin", pin);
            call.resolve(o);
        } catch (Exception e) {
            call.reject("Could not start: " + e.getMessage());
        }
    }

    @PluginMethod
    public void stop(PluginCall call) { shutdown(); keepAwake(false); call.resolve(); }

    @Override
    protected void handleOnDestroy() { shutdown(); }

    private synchronized void shutdown() {
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        if (pool != null) pool.shutdownNow();
        server = null; pool = null; token = null;
    }

    private void keepAwake(boolean on) {
        getActivity().runOnUiThread(() -> {
            if (on) getActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    private static String lanAddress() throws SocketException {
        for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            String name = n.getName();
            if (!n.isUp() || !(name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("eth"))) continue;
            for (InetAddress a : Collections.list(n.getInetAddresses()))
                if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
        }
        return null;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1 && c != '\n') {
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("Line too long");
        }
        return b.toString("ISO-8859-1");
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = new BufferedOutputStream(s.getOutputStream());
            String[] first = readLine(in).split(" ");
            if (first.length < 2) return;
            Map<String, String> head = new HashMap<>();
            for (String l; !(l = readLine(in)).isEmpty() && head.size() < 64; ) {
                int i = l.indexOf(':');
                if (i > 0) head.put(l.substring(0, i).toLowerCase(Locale.US), l.substring(i + 1).trim());
            }
            String method = first[0], target = first[1];
            int q = target.indexOf('?');
            String route = q < 0 ? target : target.substring(0, q);
            Map<String, String> args = new HashMap<>();
            if (q >= 0) for (String kv : target.substring(q + 1).split("&")) {
                int i = kv.indexOf('=');
                if (i > 0) args.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
            }
            if (route.equals("/")) { text(out, 200, "text/html", PAGE); return; }
            if (route.equals("/login")) { login(out, args.get("pin")); return; }
            String cookie = head.get("cookie");
            if (token == null || cookie == null || !cookie.contains("t=" + token)) { text(out, 401, "text/plain", "PIN needed"); return; }

            File f = resolve(args.get("p"));
            if (f == null) { text(out, 404, "text/plain", "Not found"); return; }
            if (route.equals("/list") && f.isDirectory()) list(out, f);
            else if (route.equals("/get") && f.isFile()) download(out, f);
            else if (route.equals("/put") && method.equals("PUT") && f.isDirectory()) upload(in, out, f, args.get("n"), head.get("content-length"));
            else text(out, 404, "text/plain", "Not found");
        } catch (Exception ignored) {
        }
    }

    private synchronized void login(OutputStream out, String given) throws IOException {
        if (fails >= 5) { text(out, 403, "text/plain", "Too many tries. Reopen Wi-Fi transfer on the phone."); return; }
        if (token == null || given == null || !given.equals(pin)) { fails++; text(out, 401, "text/plain", "Wrong PIN"); return; }
        send(out, 200, "text/plain", 2, "Set-Cookie: t=" + token + "; HttpOnly; SameSite=Strict\r\n");
        out.write("ok".getBytes()); out.flush();
    }

    /** Maps a request path to a file inside the root, or null if it is outside or excluded. */
    private File resolve(String p) throws IOException {
        File f = new File(root, p == null ? "" : p).getCanonicalFile();
        String path = f.getPath();
        if (!path.equals(root.getPath()) && !path.startsWith(root.getPath() + "/")) return null;
        for (String x : exclude) if (path.equals(x) || path.startsWith(x + "/")) return null;
        return f;
    }

    private void list(OutputStream out, File dir) throws Exception {
        JSArray a = new JSArray();
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) {
            if (f.getName().startsWith(".") || resolve(f.getPath().substring(root.getPath().length())) == null) continue;
            JSObject o = new JSObject();
            o.put("name", f.getName());
            o.put("dir", f.isDirectory());
            o.put("size", f.length());
            a.put(o);
        }
        text(out, 200, "application/json", a.toString());
    }

    private void download(OutputStream out, File f) throws IOException {
        String name = URLEncoder.encode(f.getName(), "UTF-8").replace("+", "%20");
        send(out, 200, "application/octet-stream", f.length(), "Content-Disposition: attachment; filename*=UTF-8''" + name + "\r\n");
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[65536];
            for (int n; (n = in.read(b)) > 0; ) out.write(b, 0, n);
        }
        out.flush();
    }

    /** Never overwrites: a clashing name gets a number. Partial uploads are removed. */
    private void upload(InputStream in, OutputStream out, File dir, String name, String length) throws IOException {
        if (name == null || length == null || name.contains("/") || name.startsWith(".")) { text(out, 400, "text/plain", "Bad name"); return; }
        File dest = new File(dir, name);
        int dot = name.lastIndexOf('.');
        for (int i = 1; dest.exists(); i++)
            dest = new File(dir, dot > 0 ? name.substring(0, dot) + " (" + i + ")" + name.substring(dot) : name + " (" + i + ")");
        File part = File.createTempFile(".upload", ".part", dir);
        long left = Long.parseLong(length);
        try (OutputStream file = new FileOutputStream(part)) {
            byte[] b = new byte[65536];
            while (left > 0) {
                int n = in.read(b, 0, (int) Math.min(b.length, left));
                if (n < 0) break;
                file.write(b, 0, n);
                left -= n;
            }
        } finally {
            if (left != 0 || !part.renameTo(dest)) part.delete();
        }
        text(out, dest.exists() && left == 0 ? 200 : 500, "text/plain", left == 0 ? "ok" : "Upload failed");
    }

    private static void send(OutputStream out, int code, String type, long length, String extra) throws IOException {
        out.write(("HTTP/1.1 " + code + " X\r\nContent-Type: " + type + "; charset=utf-8\r\nContent-Length: " + length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n" + extra + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void text(OutputStream out, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        send(out, code, type, b.length, "");
        out.write(b);
        out.flush();
    }

    private static final String PAGE = "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'><title>Phone files</title>"
        + "<style>body{font:16px system-ui;max-width:700px;margin:20px auto;padding:0 12px}li{padding:5px 0}a{cursor:pointer;color:#06c}</style>"
        + "<h2>Phone files</h2><div id=login>PIN <input id=pin inputmode=numeric> <button id=go>Open</button></div>"
        + "<div id=app hidden><p><a id=up>Up one folder</a> <b id=where></b></p><p>Upload here: <input type=file id=file multiple> <span id=msg></span></p><ul id=ls></ul></div>"
        + "<script>let p='';const $=i=>document.getElementById(i),q=encodeURIComponent;"
        + "async function show(d){const r=await fetch('/list?p='+q(d));if(!r.ok)return;p=d;$('login').hidden=true;$('app').hidden=false;$('where').textContent=p||'/';"
        + "const a=await r.json();a.sort((x,y)=>y.dir-x.dir||x.name.localeCompare(y.name));$('ls').textContent='';"
        + "for(const f of a){const li=document.createElement('li'),l=document.createElement('a'),path=p+'/'+f.name;l.textContent=(f.dir?'📁 ':'')+f.name;"
        + "if(f.dir)l.onclick=()=>show(path);else l.href='/get?p='+q(path);li.append(l);if(!f.dir)li.append(' ('+(f.size/1048576).toFixed(1)+' MB)');$('ls').append(li)}}"
        + "$('go').onclick=async()=>{const r=await fetch('/login?pin='+q($('pin').value));r.ok?show(''):alert(await r.text())};"
        + "$('up').onclick=()=>show(p.slice(0,p.lastIndexOf('/')));"
        + "$('file').onchange=async e=>{const d=p;for(const f of e.target.files){$('msg').textContent='Uploading '+f.name;"
        + "const r=await fetch('/put?p='+q(d)+'&n='+q(f.name),{method:'PUT',body:f}).catch(()=>0);if(!r||!r.ok){$('msg').textContent='Failed: '+f.name;return}}"
        + "$('msg').textContent='Done';e.target.value='';show(d)}</script>";
}
