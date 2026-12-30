package ru.tbcarus.photo_cloud_client;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsProvider;
import java.io.File;
import java.io.FileNotFoundException;

/** Изолированные документы тестового APK. Java не требует библиотек из APK приложения в отдельном UID. */
public class P034DocumentsProvider extends DocumentsProvider {
    private static final String[] COLUMNS = {"document_id", "_display_name", "mime_type", "flags", "_size", "last_modified"};
    @Override public boolean onCreate() { return true; }
    @Override public Cursor queryRoots(String[] projection) {
        return new MatrixCursor(new String[]{"root_id", "document_id", "title", "flags"});
    }
    @Override public boolean isChildDocument(String parent, String document) { return document.startsWith(parent + "/"); }
    @Override public Cursor queryDocument(String id, String[] projection) { return row(id, projection); }
    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sortOrder) {
        return row(parent + "/p034-" + parent + ".mp4", projection);
    }
    private Cursor row(String id, String[] projection) {
        MatrixCursor cursor = new MatrixCursor(projection == null ? COLUMNS : projection);
        File file = new File(getContext().getFilesDir(), id);
        boolean directory = !id.contains("/");
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String column : cursor.getColumnNames()) {
            switch (column) {
                case "document_id": row.add(id); break;
                case "_display_name": row.add(file.getName()); break;
                case "mime_type": row.add(directory ? DocumentsContract.Document.MIME_TYPE_DIR : "video/mp4"); break;
                case "flags": row.add(0); break;
                case "_size": row.add(directory ? 0L : file.length()); break;
                case "last_modified": row.add(file.lastModified()); break;
                default: row.add(null);
            }
        }
        return cursor;
    }
    @Override public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal) throws FileNotFoundException {
        return ParcelFileDescriptor.open(new File(getContext().getFilesDir(), id), ParcelFileDescriptor.MODE_READ_ONLY);
    }
}
