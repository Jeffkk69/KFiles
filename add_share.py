#!/usr/bin/env python3
"""Lists the app in Android's Share menu. Run from the repo root after the other build scripts
and before gradle. Safe to run more than once."""
import os, re

MAIN = 'android/app/src/main/'
JDIR = MAIN + 'java/com/jeff/filex/'

JAVA = r'''package com.jeff.filex;

import android.content.Intent;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/** Holds what another app shared until the user picks a folder for it. */
@CapacitorPlugin(name = "ShareIn")
public class ShareInPlugin extends Plugin {
    private List<Uri> files = new ArrayList<>();
    private String text;

    @Override public void load() { take(getActivity().getIntent()); }

    @Override protected void handleOnNewIntent(Intent i) {
        super.handleOnNewIntent(i);
        if (take(i)) notifyListeners("shared", new JSObject(), true);
    }

    @SuppressWarnings("deprecation")
    private synchronized boolean take(Intent i) {
        if (i == null || (i.getFlags() & Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return false;
        String a = i.getAction();
        List<Uri> got = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(a)) {
            Uri u = i.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) got.add(u);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(a)) {
            ArrayList<Uri> l = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (l != null) for (Uri u : l) if (u != null) got.add(u);
        } else return false;
        got.removeIf(u -> !allowed(u));
        CharSequence t = i.getCharSequenceExtra(Intent.EXTRA_TEXT);
        i.setAction(Intent.ACTION_MAIN);   // handle each share once
        if (got.isEmpty() && t == null) return false;
        files = got;
        text = got.isEmpty() ? t.toString() : null;
        return true;
    }

    /** Another app must not be able to make us copy out our own private files. */
    private boolean allowed(Uri u) {
        if ("content".equals(u.getScheme()))
            return u.getAuthority() != null && !u.getAuthority().startsWith(getContext().getPackageName());
        if (!"file".equals(u.getScheme()) || u.getPath() == null) return false;
        try {
            String p = new File(u.getPath()).getCanonicalPath();
            return !p.startsWith("/data/") && !p.contains("/Android/data/" + getContext().getPackageName());
        } catch (Exception e) { return false; }
    }

    private String nameOf(Uri u) {
        String n = null;
        if ("content".equals(u.getScheme())) {
            try (Cursor c = getContext().getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst()) n = c.getString(0);
            } catch (Exception ignored) { }
        }
        if (n == null) n = u.getLastPathSegment();
        if (n == null) n = "shared file";
        n = n.substring(n.lastIndexOf('/') + 1).replace("\\", "_");
        if (n.isEmpty() || n.equals(".") || n.equals("..")) n = "shared file";
        if (n.indexOf('.') < 0) {
            String type = getContext().getContentResolver().getType(u);
            String e = type == null ? null : MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
            if (e != null) n += "." + e;
        }
        return n;
    }

    private static File unused(File dir, String name) {
        File f = new File(dir, name);
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot) : "";
        for (int n = 1; f.exists(); n++) f = new File(dir, base + " (" + n + ")" + ext);
        return f;
    }

    @PluginMethod public synchronized void get(PluginCall call) {
        JSArray names = new JSArray();
        for (Uri u : files) names.put(nameOf(u));
        if (text != null) names.put("Shared text.txt");
        call.resolve(new JSObject().put("names", names));
    }

    @PluginMethod public synchronized void clear(PluginCall call) {
        files = new ArrayList<>();
        text = null;
        call.resolve();
    }

    @PluginMethod public void save(PluginCall call) {
        String path = call.getString("dir");
        if (path == null || !new File(path).isDirectory()) { call.reject("Open a folder first"); return; }
        final List<Uri> list;
        final String note;
        synchronized (this) { list = new ArrayList<>(files); note = text; }
        new Thread(() -> {
            File dir = new File(path);
            List<String> done = new ArrayList<>();
            int failed = 0;
            for (Uri u : list) {
                File out = unused(dir, nameOf(u));
                try (InputStream in = getContext().getContentResolver().openInputStream(u);
                     OutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[1 << 16];
                    for (int n; (n = in.read(buf)) > 0; ) os.write(buf, 0, n);
                    done.add(out.getAbsolutePath());
                } catch (Exception e) { out.delete(); failed++; }
            }
            if (note != null) {
                File out = unused(dir, "Shared text.txt");
                try (OutputStream os = new FileOutputStream(out)) {
                    os.write(note.getBytes("UTF-8"));
                    done.add(out.getAbsolutePath());
                } catch (Exception e) { out.delete(); failed++; }
            }
            if (!done.isEmpty()) MediaScannerConnection.scanFile(getContext(), done.toArray(new String[0]), null, null);
            call.resolve(new JSObject().put("saved", done.size()).put("failed", failed));
        }).start();
    }
}
'''

os.makedirs(JDIR, exist_ok=True)
open(JDIR + 'ShareInPlugin.java', 'w').write(JAVA)

p = JDIR + 'MainActivity.java'
s = open(p).read()
if 'ShareInPlugin' not in s:
    s, n = re.subn(r'super\.onCreate\(', 'registerPlugin(ShareInPlugin.class); super.onCreate(', s, count=1)
    assert n, 'onCreate not found in MainActivity'
    open(p, 'w').write(s)

p = MAIN + 'AndroidManifest.xml'
s = open(p).read()
if 'android.intent.action.SEND' not in s:
    f = ''.join('<intent-filter><action android:name="android.intent.action.%s"/>'
                '<category android:name="android.intent.category.DEFAULT"/>'
                '<data android:mimeType="*/*"/></intent-filter>' % a for a in ('SEND', 'SEND_MULTIPLE'))
    s, n = re.subn(r'(<activity\b[^>]*MainActivity.*?)(</activity>)', lambda m: m[1] + f + m[2], s, count=1, flags=re.S)
    assert n, 'MainActivity not found in the manifest'
    open(p, 'w').write(s)
print('Share menu entry added')
