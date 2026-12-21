package com.lightcable.receiver;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** 把还原出的字节写到「下载/LightCable/」。 */
final class FileSaver {

    static final class Saved {
        Uri uri;          // 可分享/打开的 content uri（Android 10+）
        String path;      // 展示给用户的路径
    }

    static Saved save(Activity activity, String name, String mime, byte[] data) throws IOException {
        String type = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return saveViaMediaStore(activity, name, type, data);
        }
        return saveLegacy(activity, name, data);
    }

    private static Saved saveViaMediaStore(Activity activity, String name, String mime, byte[] data)
            throws IOException {
        ContentResolver resolver = activity.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/LightCable");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);

        Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("无法在下载目录创建文件");
        OutputStream os = null;
        try {
            os = resolver.openOutputStream(uri);
            if (os == null) throw new IOException("无法写入下载目录");
            os.write(data);
            os.flush();
            os.close();
            os = null;
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, done, null, null);
        } catch (IOException e) {
            try { resolver.delete(uri, null, null); } catch (Exception ignored) { }
            throw e;
        } finally {
            if (os != null) {
                try { os.close(); } catch (Exception ignored) { }
            }
        }
        Saved s = new Saved();
        s.uri = uri;
        s.path = "下载/LightCable/" + name;
        return s;
    }

    private static Saved saveLegacy(Activity activity, String name, byte[] data) throws IOException {
        File dir = null;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            try {
                File pub = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                File sub = new File(pub, "LightCable");
                if (sub.exists() || sub.mkdirs()) dir = sub;
            } catch (Exception ignored) { }
        }
        if (dir == null) dir = activity.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) dir = activity.getFilesDir();
        if (!dir.exists() && !dir.mkdirs()) throw new IOException("无法创建保存目录");

        File target = new File(dir, name);
        int i = 1;
        while (target.exists()) {
            int dot = name.lastIndexOf('.');
            String base = dot > 0 ? name.substring(0, dot) : name;
            String ext = dot > 0 ? name.substring(dot) : "";
            target = new File(dir, base + "(" + i + ")" + ext);
            i++;
        }
        FileOutputStream fos = new FileOutputStream(target);
        try {
            fos.write(data);
            fos.flush();
        } finally {
            fos.close();
        }
        Saved s = new Saved();
        s.path = target.getAbsolutePath();
        return s;
    }
}
