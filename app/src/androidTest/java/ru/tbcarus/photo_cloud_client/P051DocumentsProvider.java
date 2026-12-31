package ru.tbcarus.photo_cloud_client;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.util.Arrays;

/** Настоящий SAF другого UID: вложенные и пустые каталоги только в тестовом APK. */
public class P051DocumentsProvider extends DocumentsProvider {
    private static final String AUTHORITY = "ru.tbcarus.photo_cloud_client.test.p051";
    private static final String[] COLUMNS = {"document_id", "_display_name", "mime_type", "flags", "_size", "last_modified"};
    @Override public boolean onCreate() { return true; }
    @Override public Cursor queryRoots(String[] projection) {
        return new MatrixCursor(new String[]{"root_id", "document_id", "title", "flags"});
    }
    @Override public boolean isChildDocument(String parent, String document) { return document.startsWith(parent + "/"); }
    @Override public Cursor queryDocument(String id, String[] projection) {
        MatrixCursor cursor = new MatrixCursor(projection == null ? COLUMNS : projection);
        add(cursor, id);
        return cursor;
    }
    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sortOrder) throws FileNotFoundException {
        MatrixCursor cursor = new MatrixCursor(projection == null ? COLUMNS : projection);
        File[] children = new File(getContext().getFilesDir(), parent).listFiles();
        if (children == null) throw new FileNotFoundException(parent);
        Arrays.sort(children, (left, right) -> right.getName().compareTo(left.getName()));
        for (File child : children) add(cursor, parent + "/" + child.getName());
        return cursor;
    }
    private void add(MatrixCursor cursor, String id) {
        File file = new File(getContext().getFilesDir(), id);
        if (!file.exists()) return;
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : cursor.getColumnNames()) {
            switch (column) {
                case "document_id": row.add(id); break;
                case "_display_name": row.add(file.getName()); break;
                case "mime_type": row.add(file.isDirectory() ? DocumentsContract.Document.MIME_TYPE_DIR : "image/jpeg"); break;
                case "flags": row.add(0); break;
                case "_size": row.add(file.isDirectory() ? 0L : file.length()); break;
                case "last_modified": row.add(file.lastModified()); break;
                default: row.add(null);
            }
        }
    }
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        return ParcelFileDescriptor.open(new File(getContext().getFilesDir(), id), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    /** Выдаёт сохраняемое разрешение приложению, как системный выбор дерева. */
    public static class GrantReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {
            new File(context.getFilesDir(), "p051/nested/empty").mkdirs();
            new File(context.getFilesDir(), "p051/empty").mkdirs();
            try {
                for (String name : new String[]{"p051/one.jpg", "p051/nested/two.jpg", "ready.jpg"}) {
                    try (FileOutputStream stream = new FileOutputStream(new File(context.getFilesDir(), name))) {
                        stream.write(new byte[]{1, 2, 3});
                    }
                }
            } catch (Exception error) { throw new IllegalStateException(error); }
            Uri tree = DocumentsContract.buildTreeDocumentUri(AUTHORITY, "p051");
            Uri ready = DocumentsContract.buildDocumentUri(AUTHORITY, "ready.jpg");
            for (Uri uri : new Uri[]{tree, ready}) context.grantUriPermission("ru.tbcarus.photo_cloud_client", uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
            Bundle extras = new Bundle();
            extras.putString("tree", tree.toString());
            extras.putString("ready", ready.toString());
            setResultExtras(extras);
        }
    }
}
