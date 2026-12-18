package com.zhuyifeimeng.xiaozhimcp;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;

/** 只读文件提供者：把下载好的安装包交给系统安装器。 */
public class ApkProv extends ContentProvider {

    static Uri uriFor(File f) {
        return Uri.parse("content://com.zhuyifeimeng.xiaozhimcp.apk/" + Uri.encode(f.getName()));
    }

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws java.io.FileNotFoundException {
        Context c = getContext();
        if (c == null) throw new java.io.FileNotFoundException("no ctx");
        String name = uri.getLastPathSegment();
        if (name == null) throw new java.io.FileNotFoundException("bad uri");
        File f = new File(new File(c.getCacheDir(), "apk"), name.replace("/", ""));
        if (!f.exists()) throw new java.io.FileNotFoundException(f.getAbsolutePath());
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public String getType(Uri uri) {
        return "application/vnd.android.package-archive";
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] args) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] args) {
        return 0;
    }
}
