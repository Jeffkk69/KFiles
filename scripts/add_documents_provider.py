#!/usr/bin/env python3
"""Adds a DocumentsProvider to the generated Capacitor Android project so the app
shows up in Android's system file picker ("Browse files in other apps"), like Cx File Explorer.

Run it from the repo root AFTER `npx cap add android` / `npx cap sync android`
and BEFORE the gradle build. Safe to run more than once."""
import os, re, sys

ROOT = sys.argv[1] if len(sys.argv) > 1 else 'android'
gradle = None
for g in ('app/build.gradle', 'app/build.gradle.kts'):
    if os.path.exists(os.path.join(ROOT, g)):
        gradle = open(os.path.join(ROOT, g)).read(); break
if gradle is None: sys.exit('android/app/build.gradle not found - run this after cap add android')
m = re.search(r'namespace\s*=?\s*["\']([\w.]+)["\']', gradle) or re.search(r'applicationId\s*=?\s*["\']([\w.]+)["\']', gradle)
if not m: sys.exit('could not find the package name in build.gradle')
pkg = m.group(1)

JAVA = r'''package __PKG__;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;

/** Exposes shared storage to the system file picker. */
public class FxDocumentsProvider extends DocumentsProvider {
    private static final String[] ROOT_COLS = {Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE,
            Root.COLUMN_DOCUMENT_ID, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES, Root.COLUMN_MIME_TYPES};
    private static final String[] DOC_COLS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_SIZE, Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS};
    private File base;

    @Override public boolean onCreate() { base = Environment.getExternalStorageDirectory(); return true; }

    /** Never expose the app's own private folders (e.g. a hidden vault). */
    private boolean hidden(File f) {
        try {
            String p = f.getCanonicalPath();
            File own = getContext().getExternalFilesDir(null);
            if (own != null && p.startsWith(own.getParentFile().getCanonicalPath())) return true;
            return p.startsWith(getContext().getFilesDir().getCanonicalPath());
        } catch (IOException e) { return true; }
    }

    private File file(String id) throws FileNotFoundException {
        File f = new File(id);
        try {
            if (!f.getCanonicalPath().startsWith(base.getCanonicalPath()) || hidden(f)) throw new FileNotFoundException(id);
        } catch (IOException e) { throw new FileNotFoundException(id); }
        if (!f.exists()) throw new FileNotFoundException(id);
        return f;
    }

    private String mime(File f) {
        if (f.isDirectory()) return Document.MIME_TYPE_DIR;
        String n = f.getName(), e = n.lastIndexOf('.') > 0 ? n.substring(n.lastIndexOf('.') + 1).toLowerCase() : "";
        String t = MimeTypeMap.getSingleton().getMimeTypeFromExtension(e);
        return t != null ? t : "application/octet-stream";
    }

    private void row(MatrixCursor c, File f) {
        int flags = f.isDirectory() ? (Document.FLAG_DIR_SUPPORTS_CREATE | Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME)
                : (Document.FLAG_SUPPORTS_WRITE | Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME);
        c.newRow().add(Document.COLUMN_DOCUMENT_ID, f.getAbsolutePath()).add(Document.COLUMN_DISPLAY_NAME, f.equals(base) ? "Internal storage" : f.getName())
                .add(Document.COLUMN_SIZE, f.length()).add(Document.COLUMN_MIME_TYPE, mime(f))
                .add(Document.COLUMN_LAST_MODIFIED, f.lastModified()).add(Document.COLUMN_FLAGS, flags);
    }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : ROOT_COLS);
        CharSequence label = getContext().getApplicationInfo().loadLabel(getContext().getPackageManager());
        c.newRow().add(Root.COLUMN_ROOT_ID, "storage").add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD | Root.FLAG_LOCAL_ONLY)
                .add(Root.COLUMN_TITLE, label.toString()).add(Root.COLUMN_DOCUMENT_ID, base.getAbsolutePath())
                .add(Root.COLUMN_ICON, getContext().getApplicationInfo().icon).add(Root.COLUMN_AVAILABLE_BYTES, base.getFreeSpace())
                .add(Root.COLUMN_MIME_TYPES, "*/*");
        return c;
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DOC_COLS);
        row(c, file(id)); return c;
    }

    @Override public Cursor queryChildDocuments(String parentId, String[] projection, String sortOrder) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DOC_COLS);
        File[] kids = file(parentId).listFiles();
        if (kids != null) for (File k : kids) if (!hidden(k)) row(c, k);
        return c;
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal s) throws FileNotFoundException {
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode));
    }

    @Override public boolean isChildDocument(String parentId, String documentId) {
        return documentId.startsWith(parentId);
    }

    @Override public String createDocument(String parentId, String mimeType, String name) throws FileNotFoundException {
        File f = new File(file(parentId), name);
        try {
            if (Document.MIME_TYPE_DIR.equals(mimeType) ? !f.mkdir() : !f.createNewFile()) throw new IOException();
        } catch (IOException e) { throw new FileNotFoundException("Could not create " + name); }
        return f.getAbsolutePath();
    }

    @Override public void deleteDocument(String id) throws FileNotFoundException {
        File f = file(id);
        if (!del(f)) throw new FileNotFoundException("Could not delete");
    }
    private boolean del(File f) {
        File[] k = f.listFiles();
        if (k != null) for (File x : k) del(x);
        return f.delete();
    }

    @Override public String renameDocument(String id, String name) throws FileNotFoundException {
        File f = file(id), n = new File(f.getParentFile(), name);
        if (!f.renameTo(n)) throw new FileNotFoundException("Could not rename");
        return n.getAbsolutePath();
    }
}
'''.replace('__PKG__', pkg)

jdir = os.path.join(ROOT, 'app/src/main/java', *pkg.split('.'))
os.makedirs(jdir, exist_ok=True)
open(os.path.join(jdir, 'FxDocumentsProvider.java'), 'w').write(JAVA)

mp = os.path.join(ROOT, 'app/src/main/AndroidManifest.xml')
x = open(mp).read()
if 'FxDocumentsProvider' not in x:
    prov = '''
        <provider
            android:name="%s.FxDocumentsProvider"
            android:authorities="${applicationId}.documents"
            android:exported="true"
            android:grantUriPermissions="true"
            android:permission="android.permission.MANAGE_DOCUMENTS">
            <intent-filter>
                <action android:name="android.content.action.DOCUMENTS_PROVIDER" />
            </intent-filter>
        </provider>
''' % pkg
    x = x.replace('</application>', prov + '    </application>', 1)
    open(mp, 'w').write(x)
print('DocumentsProvider added for package', pkg)
