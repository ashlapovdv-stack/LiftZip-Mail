package ru.liftzip.mail;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;

/** Runs in the instrumentation APK's own UID. Only serves synthetic numbered bytes. */
public final class OrderFixtureProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        Uri root = Uri.parse("content://ru.liftzip.mail.test.orders/");
        int read = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if ("grant".equals(method)) {
            getContext().grantUriPermission("ru.liftzip.mail", root, read | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        } else {
            getContext().revokeUriPermission(root, read);
            for (int i=1; i<=6; i++) new File(getContext().getCacheDir(), "sample"+i).delete();
        }
        return Bundle.EMPTY;
    }
    @Override public Cursor query(Uri uri, String[] projection, String sel, String[] args, String order) {
        MatrixCursor c = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE});
        c.addRow(new Object[]{uri.getLastPathSegment(), null});
        return c;
    }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        int index = Integer.parseInt(uri.getPathSegments().get(0));
        if (index < 1 || (index > 4 && index != 6)) throw new FileNotFoundException();
        File file = new File(getContext().getCacheDir(), "sample"+index);
        if (index == 6) {
            android.graphics.Bitmap image = android.graphics.Bitmap.createBitmap(360, 640, android.graphics.Bitmap.Config.ARGB_8888);
            try (FileOutputStream stream = new FileOutputStream(file)) {
                android.graphics.Canvas canvas = new android.graphics.Canvas(image);
                canvas.drawColor(0xff91b7df);
                android.graphics.Paint ink = new android.graphics.Paint();
                ink.setColor(0xff213b63);
                canvas.drawRect(40, 100, 320, 540, ink);
                ink.setColor(0xffffcc5a);
                canvas.drawCircle(180, 320, 105, ink);
                image.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, stream);
            } catch (IOException e) { throw new FileNotFoundException(); }
            finally { image.recycle(); }
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        try (RandomAccessFile out = new RandomAccessFile(file, "rw")) {
            out.write(index);
            if (index == 4) out.setLength(20L*1024*1024+1);
        } catch (IOException e) { throw new FileNotFoundException(); }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public String getType(Uri uri) { return "application/octet-stream"; }
    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] args) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] args) { throw new UnsupportedOperationException(); }
}
