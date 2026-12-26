package dev.peanuts.app;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.Arrays;
import java.util.Comparator;

/** The run logs (<external files>/logs/*.log) and their digests (*.digest.txt, ExitWatch), read-only, for the Share log button: content://<application ID>.logs/<file name> */
public final class LogProvider extends ContentProvider {
    static final String AUTHORITY = BuildConfig.APPLICATION_ID + ".logs";
    /** The suffix of a run log's digest (<log name without .log>.digest.txt) */
    static final String DIGEST = ".digest.txt";

    static File dir(Context c) {
        File d = new File(c.getExternalFilesDir(null), "logs");
        d.mkdirs();
        return d;
    }

    /** The newest run log, or null */
    static File newest(Context c) { return newest(c, null); }

    /** The newest run log of one game (<title ID>-<time>.log), or of any run when titleId is null; null when there is none */
    static File newest(Context c, String titleId) {
        File[] f = dir(c).listFiles((d, n) -> n.endsWith(".log") && (titleId == null || n.startsWith(titleId + "-")));
        if (f == null || f.length == 0) return null;
        return Arrays.stream(f).max(Comparator.comparingLong(File::lastModified)).get();
    }

    static Uri uri(File log) { return Uri.parse("content://" + AUTHORITY + "/" + Uri.encode(log.getName())); }

    private boolean allowedName(String n) {
        return n != null && !n.isEmpty() && !n.startsWith(".") && !n.contains("/")
                && (n.endsWith(".log") || n.endsWith(DIGEST) || n.endsWith(".json"));
    }

    private File file(Uri uri) throws FileNotFoundException {
        if (uri.getPathSegments().size() != 1) throw new FileNotFoundException(String.valueOf(uri));
        String n = uri.getLastPathSegment();
        if (!allowedName(n)) throw new FileNotFoundException(String.valueOf(uri));
        File f = new File(dir(getContext()), n);
        if (!f.isFile()) throw new FileNotFoundException(f.getPath());
        return f;
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("logs are read-only");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        File f;
        try { f = file(uri); } catch (FileNotFoundException e) { return null; }
        String[] cols = (projection == null || projection.length == 0)
                ? new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}
                : projection;
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) {
            if (OpenableColumns.DISPLAY_NAME.equals(cols[i])) row[i] = f.getName();
            else if (OpenableColumns.SIZE.equals(cols[i])) row[i] = f.length();
            else if ("mime_type".equals(cols[i])) row[i] = getType(uri);
            else row[i] = null;
        }
        MatrixCursor c = new MatrixCursor(cols, 1);
        c.addRow(row);
        return c;
    }

    @Override public String getType(Uri uri) {
        if (uri == null || uri.getPathSegments().size() != 1) return null;
        String n = uri.getLastPathSegment();
        if (!allowedName(n)) return null;
        return n.endsWith(".json") ? "application/json" : "text/plain";
    }
    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
