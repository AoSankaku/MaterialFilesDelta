package me.zhanghai.android.files.cryptomator;

import android.os.ParcelFileDescriptor;
import me.zhanghai.android.files.cryptomator.IPreviewCallback;

oneway interface IPreviewRenderer {
    void open(long token, in ParcelFileDescriptor source, String kind, IPreviewCallback callback);
    void renderPage(long token, int pageIndex);
    void close(long token);
}
