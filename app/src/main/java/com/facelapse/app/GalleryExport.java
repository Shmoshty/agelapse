package com.facelapse.app;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;

final class GalleryExport {
    private static final String FOLDER = Environment.DIRECTORY_PICTURES + "/Facelapse/";

    record Format(String extension, String mime) {}

    static Format resolveFormat(File original, String decodedMime) {
        String mime = decodedMime;
        String extension = "image/jpeg".equals(mime) ? "jpg"
                : mime == null ? null : extensionForMime(mime);
        if (extension == null) {
            String sniffed = ProjectBackup.sniffExtensionOrNull(original);
            if (sniffed != null && !sniffed.isEmpty()) {
                extension = sniffed.startsWith(".") ? sniffed.substring(1) : sniffed;
                mime = mimeForExtension(extension);
            }
        }
        if (extension == null || mime == null) return null;
        return new Format(extension, mime);
    }

    private static String extensionForMime(String mime) {
        return switch (mime) {
            case "image/jpeg" -> "jpg";
            case "image/png" -> "png";
            case "image/webp" -> "webp";
            case "image/heic", "image/heif" -> "heic";
            case "image/avif" -> "avif";
            case "image/bmp" -> "bmp";
            default -> {
                MimeTypeMap map = MimeTypeMap.getSingleton();
                yield map == null ? null : map.getExtensionFromMimeType(mime);
            }
        };
    }

    private static String mimeForExtension(String extension) {
        return switch (extension) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            case "heic", "heif" -> "image/heic";
            case "avif" -> "image/avif";
            case "bmp" -> "image/bmp";
            default -> {
                MimeTypeMap map = MimeTypeMap.getSingleton();
                String resolved = map == null ? null : map.getMimeTypeFromExtension(extension);
                yield resolved != null ? resolved : "image/jpeg";
            }
        };
    }

    static boolean save(ContentResolver resolver, File original, ProjectStore.Frame frame) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(original.getAbsolutePath(), options);
        Format format = resolveFormat(original, options.outMimeType);
        if (format == null) throw new IOException("The original photo format couldn’t be read.");
        String extension = format.extension();
        String mime = format.mime();

        String date = ProjectDay.isOrdered(frame.day()) ? "archive" : frame.day().toString();
        String name = "Facelapse-" + date + "-" + frame.id() + "." + extension;
        Uri collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        try (Cursor existing = resolver.query(collection, new String[]{MediaStore.Images.Media._ID},
                MediaStore.Images.Media.RELATIVE_PATH + "=? AND " + MediaStore.Images.Media.DISPLAY_NAME
                        + " LIKE ? AND " + MediaStore.Images.Media.IS_PENDING + "=0",
                new String[]{FOLDER, "Facelapse-%-" + frame.id() + "." + extension}, null)) {
            if (existing != null && existing.moveToFirst()) return false;
        }

        ContentValues values = new ContentValues();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        values.put(MediaStore.Images.Media.MIME_TYPE, mime);
        values.put(MediaStore.Images.Media.RELATIVE_PATH, FOLDER);
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri item = resolver.insert(collection, values);
        if (item == null) throw new IOException("Couldn’t create the gallery photo.");

        boolean published = false;
        try {
            try (OutputStream output = resolver.openOutputStream(item)) {
                if (output == null) throw new IOException("Couldn’t open the gallery photo.");
                Files.copy(original.toPath(), output);
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(item, ready, null, null) != 1) {
                throw new IOException("Couldn’t publish the gallery photo.");
            }
            published = true;
            return true;
        } finally {
            if (!published) resolver.delete(item, null, null);
        }
    }
}
