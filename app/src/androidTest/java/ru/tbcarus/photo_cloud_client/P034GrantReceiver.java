package ru.tbcarus.photo_cloud_client;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** UID тестового APK создаёт фикстуры и выдаёт приложению обычный сохраняемый URI grant. */
public class P034GrantReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String folder = intent.getStringExtra("file");
        if (!Arrays.asList("saf1", "saf2", "library1", "library2").contains(folder)) return;
        File file = new File(context.getFilesDir(), folder + "/p034-" + folder + ".mp4");
        file.getParentFile().mkdirs();
        int size = folder.equals("library1") ? 51 * 1024 * 1024 + 17 : 4096;
        try (FileOutputStream stream = new FileOutputStream(file)) {
            byte[] bytes = new byte[size];
            for (int i = 0; i < size; i++) bytes[i] = (byte) (i % 239);
            System.arraycopy(new byte[]{0, 0, 0, 24}, 0, bytes, 0, 4);
            System.arraycopy("ftypisom".getBytes(StandardCharsets.US_ASCII), 0, bytes, 4, 8);
            System.arraycopy(new byte[4], 0, bytes, 12, 4);
            System.arraycopy("isomiso2".getBytes(StandardCharsets.US_ASCII), 0, bytes, 16, 8);
            bytes[size - 1] = (byte) folder.hashCode();
            stream.write(bytes);
        } catch (Exception error) { throw new IllegalStateException(error); }
        String authority = "ru.tbcarus.photo_cloud_client.test.p034";
        Uri uri = folder.startsWith("library") ? DocumentsContract.buildDocumentUri(authority, folder + "/p034-" + folder + ".mp4")
            : DocumentsContract.buildTreeDocumentUri(authority, folder);
        context.grantUriPermission("ru.tbcarus.photo_cloud_client", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        Bundle result = new Bundle();
        result.putString("uri", uri.toString());
        setResultExtras(result);
    }
}
