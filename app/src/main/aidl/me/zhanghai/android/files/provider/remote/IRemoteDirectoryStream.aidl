package me.zhanghai.android.files.provider.remote;

import me.zhanghai.android.files.provider.remote.ParcelableDirectoryStream;
import me.zhanghai.android.files.provider.remote.ParcelableException;

interface IRemoteDirectoryStream {
    ParcelableDirectoryStream nextBatch(int maxEntries, out ParcelableException exception);

    void close(out ParcelableException exception);
}
