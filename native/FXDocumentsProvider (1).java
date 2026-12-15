package com.jeff.filex;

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
import java.util.Locale;

/** Lists this app as a storage location in Android's system file picker ("Browse files in other apps"). */
public class FXDocumentsProvider extends DocumentsProvider {
    private static final String[] ROOT_COLS = {
        Root.COLUMN_ROOT_ID, Root.COLUMN_ICON, Root.COLUMN_TITLE, Root.COLUMN_FLAGS,
        Root.COLUMN_DOCUMENT_ID, Root.COLUMN_AVAILABLE_BYTES, Root.COLUMN_SUMMARY, Root.COLUMN_MIME_TYPES
    };
    private static final String[] DOC_COLS = {
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_SIZE,
        Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
    };

    private static final boolean EXPOSE_ROOT = false;

    private File base() { return Environment.getExternalStorageDirectory(); }

    @Override public boolean onCreate() {
        try { getContext().getContentResolver().notifyChange(android.provider.DocumentsContract.buildRootsUri(getContext().getPackageName() + ".documents"), null); } catch (Exception e) { }
        return true;
    }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : ROOT_COLS);
        // No root on purpose: a root makes Android open its own browser on our storage. Without one, the system lists
        // the app's own picker screen (PickerActivity) in "Browse files in other apps" instead.
        if (!EXPOSE_ROOT) return c;
        MatrixCursor.RowBuilder r = c.newRow();
        r.add(Root.COLUMN_ROOT_ID, "files");
        r.add(Root.COLUMN_ICON, R.mipmap.ic_launcher);
        r.add(Root.COLUMN_TITLE, "kfiles");
        r.add(Root.COLUMN_SUMMARY, "Internal storage");
        r.add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE | Root.FLAG_SUPPORTS_IS_CHILD | Root.FLAG_LOCAL_ONLY);
        r.add(Root.COLUMN_MIME_TYPES, "*/*");
        r.add(Root.COLUMN_DOCUMENT_ID, base().getAbsolutePath());
        r.add(Root.COLUMN_AVAILABLE_BYTES, base().getFreeSpace());
        return c;
    }

    private File file(String id) throws FileNotFoundException {
        File f = new File(id);
        try {
            if (!f.getCanonicalPath().startsWith(base().getCanonicalPath())) throw new FileNotFoundException("Outside storage");
        } catch (IOException e) { throw new FileNotFoundException(e.getMessage()); }
        if (!f.exists()) throw new FileNotFoundException("Missing " + id);
        return f;
    }

    private String mime(File f) {
        if (f.isDirectory()) return Document.MIME_TYPE_DIR;
        String n = f.getName(), e = n.lastIndexOf('.') >= 0 ? n.substring(n.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT) : "";
        String m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(e);
        return m != null ? m : "application/octet-stream";
    }

    private void add(MatrixCursor c, File f) {
        int flags = Document.FLAG_SUPPORTS_DELETE | Document.FLAG_SUPPORTS_RENAME;
        flags |= f.isDirectory() ? Document.FLAG_DIR_SUPPORTS_CREATE : Document.FLAG_SUPPORTS_WRITE;
        MatrixCursor.RowBuilder r = c.newRow();
        r.add(Document.COLUMN_DOCUMENT_ID, f.getAbsolutePath());
        r.add(Document.COLUMN_DISPLAY_NAME, f.getName().isEmpty() ? "kfiles" : f.getName());
        r.add(Document.COLUMN_SIZE, f.length());
        r.add(Document.COLUMN_MIME_TYPE, mime(f));
        r.add(Document.COLUMN_LAST_MODIFIED, f.lastModified());
        r.add(Document.COLUMN_FLAGS, flags);
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DOC_COLS);
        add(c, file(id));
        return c;
    }

    @Override public Cursor queryChildDocuments(String parentId, String[] projection, String sortOrder) throws FileNotFoundException {
        MatrixCursor c = new MatrixCursor(projection != null ? projection : DOC_COLS);
        File[] kids = file(parentId).listFiles();
        if (kids != null) for (File k : kids) add(c, k);
        return c;
    }

    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        return ParcelFileDescriptor.open(file(id), ParcelFileDescriptor.parseMode(mode));
    }

    @Override public boolean isChildDocument(String parentId, String documentId) {
        return documentId.equals(parentId) || documentId.startsWith(parentId.endsWith("/") ? parentId : parentId + "/");
    }

    @Override public String getDocumentType(String id) throws FileNotFoundException { return mime(file(id)); }

    @Override public String createDocument(String parentId, String mimeType, String name) throws FileNotFoundException {
        File parent = file(parentId), f = new File(parent, name);
        int i = 1;
        while (f.exists()) {
            int d = name.lastIndexOf('.');
            f = new File(parent, d > 0 ? name.substring(0, d) + " (" + i + ")" + name.substring(d) : name + " (" + i + ")");
            i++;
        }
        try {
            if (Document.MIME_TYPE_DIR.equals(mimeType)) { if (!f.mkdir()) throw new IOException("mkdir"); }
            else if (!f.createNewFile()) throw new IOException("create");
        } catch (IOException e) { throw new FileNotFoundException("Could not create " + name); }
        return f.getAbsolutePath();
    }

    @Override public void deleteDocument(String id) throws FileNotFoundException {
        File f = file(id);
        if (!del(f)) throw new FileNotFoundException("Could not delete");
    }

    private boolean del(File f) {
        File[] k = f.isDirectory() ? f.listFiles() : null;
        if (k != null) for (File x : k) del(x);
        return f.delete();
    }

    @Override public String renameDocument(String id, String name) throws FileNotFoundException {
        File f = file(id), t = new File(f.getParentFile(), name);
        if (t.exists() || !f.renameTo(t)) throw new FileNotFoundException("Could not rename");
        return t.getAbsolutePath();
    }
}
