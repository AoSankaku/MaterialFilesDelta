package me.zhanghai.android.files.cryptomator;

/** UI-owned lifetime of an isolated image or PDF preview. */
interface DocumentViewer extends AutoCloseable {
    void setForeground(boolean foreground);
    @Override void close();
}
