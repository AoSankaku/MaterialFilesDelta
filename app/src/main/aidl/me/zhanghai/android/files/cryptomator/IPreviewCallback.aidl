package me.zhanghai.android.files.cryptomator;

import android.graphics.Bitmap;

interface IPreviewCallback {
    void onLoaded(long token, int pageCount, int pageIndex, in Bitmap bitmap);
    oneway void onFailure(long token);
}
