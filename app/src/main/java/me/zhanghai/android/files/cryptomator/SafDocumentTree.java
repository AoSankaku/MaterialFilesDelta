package me.zhanghai.android.files.cryptomator;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Build;
import android.content.res.AssetFileDescriptor;
import android.provider.DocumentsContract;
import android.system.Os;
import android.system.OsConstants;
import android.system.ErrnoException;
import android.system.StructStat;

import org.deltavault.core.LocalStore;
import org.deltavault.core.RemoteStore;

import java.io.Closeable;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.FileDescriptor;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java8.nio.file.Path;
import java.util.Set;

/** Accesses only ciphertext and format metadata through the selected SAF tree grant. */
final class SafDocumentTree implements LocalStore.DocumentTree {
    private static final int STREAM_BUFFER_BYTES = 64 * 1024;
    private static final String[] COLUMNS = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
    };
    private final ContentResolver resolver;
    private final Uri tree;
    private final String root;
    private final String grantRoot;
    private final boolean writableRoot;
    private final Map<String, Path> sourcePaths;
    private final CancellationSignal cancellation = new CancellationSignal();
    private final Object gate = new Object();
    private final Set<Closeable> streams = new HashSet<>();
    private volatile boolean closed;

    SafDocumentTree(ContentResolver resolver, Uri tree, String vaultRoot) throws IOException {
        this(resolver, tree, vaultRoot, true, null);
    }

    /** Source scopes reject aliases using separately supplied paths, never interpreted document IDs. */
    SafDocumentTree(ContentResolver resolver, Uri tree, String vaultRoot,
                    boolean writableRoot, Path sourceRootPath) throws IOException {
        this.writableRoot = writableRoot;
        this.sourcePaths = sourceRootPath == null ? null : new HashMap<>();
        if (tree == null || !"content".equals(tree.getScheme()) || !DocumentsContract.isTreeUri(tree)
                || tree.getAuthority() == null || tree.getQuery() != null || tree.getFragment() != null) {
            throw new IOException("有効な保管庫フォルダーを選択してください。");
        }
        this.resolver = resolver; this.tree = tree; grantRoot = DocumentsContract.getTreeDocumentId(tree);
        if (vaultRoot == null || vaultRoot.isEmpty()) throw new IOException("Invalid vault folder.");
        root = vaultRoot;
        if (sourceRootPath != null) {
            if (writableRoot) throw new IOException("Plaintext source scopes must be read-only.");
            SourcePathChecks.requireDocument(sourceRootPath, true);
            sourcePaths.put(root, sourceRootPath.toAbsolutePath().normalize());
        }
        // A vault may be nested in a granted tree; prove that it is inside the grant where the API supports it.
        if (Build.VERSION.SDK_INT < 29 && !root.equals(grantRoot)) {
            throw new IOException("On this Android version, select the vault itself as the granted folder.");
        }
        if (Build.VERSION.SDK_INT >= 29 && !root.equals(grantRoot)) {
            try {
                Uri grantedRoot = DocumentsContract.buildDocumentUriUsingTree(tree, grantRoot);
                Uri selectedRoot = DocumentsContract.buildDocumentUriUsingTree(tree, root);
                if (!root.equals(grantRoot) && !DocumentsContract.isChildDocument(resolver, grantedRoot, selectedRoot)) {
                    throw new IOException("The selected vault folder is outside the granted tree.");
                }
            } catch (RuntimeException e) { throw providerFailure(e); }
        }
    }

    @Override public String rootId() { return root; }

    @Override public List<LocalStore.Document> children(String id) throws IOException {
        if (root.equals(id)) {
            // Query only after MainActivity has registered this cancellable connection.
            Record rootRecord = record(root);
            if (!rootRecord.document.directory) throw new IOException("保管庫のフォルダーを選択してください。");
            if (writableRoot) requireFlag(rootRecord, DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE);
        }
        documentUri(id);
        List<LocalStore.Document> result = new ArrayList<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id);
        try (Cursor cursor = resolver.query(children, COLUMNS, null, cancellation)) {
            if (cursor == null) throw new IOException("フォルダーを読み取れません。");
            while (cursor.moveToNext()) {
                ensureOpen();
                if (result.size() >= 10000) throw new IOException("フォルダーの項目が多すぎます。");
                Record record = fromCursor(cursor);
                if ((record.flags & DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0) {
                    throw new IOException("Virtual documents are not supported in a Cryptomator vault.");
                }
                registerSourceChild(id, record.document);
                result.add(record.document);
            }
            return result;
        } catch (RuntimeException e) { throw providerFailure(e); }
    }

    @Override public InputStream read(String id) throws IOException {
        Record record = record(id);
        if (record.document.directory || (record.flags & DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0) {
            throw new IOException("保管庫のファイルを通常のファイルとして開けません。");
        }
        AssetFileDescriptor descriptor = null;
        try {
            descriptor = resolver.openAssetFileDescriptor(documentUri(id), "r", cancellation);
            if (descriptor == null) throw new IOException("ファイルを開けません。");
            InputStream input = descriptor.createInputStream();
            track(input);
            AssetFileDescriptor owned = descriptor;
            return new FilterInputStream(input) {
                @Override public int read() throws IOException { ensureOpen(); int value = super.read(); ensureOpen(); return value; }
                @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                    ensureOpen(); int count = in.read(bytes, offset, length); ensureOpen(); return count;
                }
                @Override public void close() throws IOException {
                    try { super.close(); } finally { untrack(input); owned.close(); }
                }
            };
        } catch (IOException | RuntimeException e) {
            if (descriptor != null) try { descriptor.close(); } catch (IOException ignored) { }
            if (e instanceof IOException) throw (IOException) e;
            throw providerFailure((RuntimeException) e);
        }
    }

    @Override public RemoteStore.Reader openReader(String id) throws IOException {
        Record record = record(id);
        if (record.document.directory || (record.flags & DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0) {
            throw new IOException("動画を通常のファイルとして開けません。");
        }
        AssetFileDescriptor asset = null;
        try {
            asset = resolver.openAssetFileDescriptor(documentUri(id), "r", cancellation);
            if (asset == null) throw new IOException("動画を開けません。");
            FileDescriptor fd = asset.getFileDescriptor();
            Os.lseek(fd, 0, OsConstants.SEEK_CUR); // Refuse pipes and nonseekable providers.
            StructStat stat = Os.fstat(fd);
            long start = asset.getStartOffset();
            long size = asset.getDeclaredLength() < 0 ? stat.st_size - start : asset.getDeclaredLength();
            if (!OsConstants.S_ISREG(stat.st_mode) || start < 0 || size < 0 || size > (1L << 40)
                    || start > stat.st_size || size > stat.st_size - start) {
                throw new IOException("このフォルダー提供元は動画のシークに対応していません。");
            }
            LocalReader reader = new LocalReader(asset, start, size, stat.st_size);
            track(reader); return reader;
        } catch (IOException | ErrnoException | RuntimeException e) {
            if (asset != null) try { asset.close(); } catch (IOException ignored) { }
            throw new IOException("動画にはシーク可能なローカルファイルが必要です。", e);
        }
    }

    private final class LocalReader implements RemoteStore.Reader, Closeable {
        private final AssetFileDescriptor asset;
        private final long start, size, containerSize;
        private volatile boolean ended;
        LocalReader(AssetFileDescriptor asset, long start, long size, long containerSize) {
            this.asset = asset; this.start = start; this.size = size; this.containerSize = containerSize;
        }
        @Override public long size() { return size; }
        @Override public void readFully(long position, byte[] destination, int offset, int length) throws IOException {
            RemoteStore.checkRange(size, position, destination, offset, length);
            try {
                check();
                if (Os.fstat(asset.getFileDescriptor()).st_size != containerSize) throw new IOException("再生中に動画が変更されました。");
                int used = 0;
                while (used < length) {
                    check();
                    int count = Os.pread(asset.getFileDescriptor(), destination, offset + used, length - used, start + position + used);
                    if (count <= 0) throw new IOException("動画が途中で切れています。");
                    used += count;
                }
                check();
            } catch (ErrnoException e) { throw new IOException("動画の読み込みが中断されました。", e); }
        }
        private void check() throws IOException { ensureOpen(); if (ended) throw new IOException("動画の読み込みは終了しました。"); }
        @Override public void close() {
            ended = true; untrack(this);
            try { asset.close(); } catch (IOException ignored) { }
        }
    }

    @Override public void write(String id, byte[] ciphertext) throws IOException {
        requireWritableScope();
        Record record = record(id);
        if (record.document.directory || (record.flags & DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0) {
            throw new IOException("ファイルの保存先が不正です。");
        }
        requireFlag(record, DocumentsContract.Document.FLAG_SUPPORTS_WRITE);
        try (AssetFileDescriptor descriptor = resolver.openAssetFileDescriptor(documentUri(id), "wt", cancellation)) {
            if (descriptor == null) throw new IOException("ファイルを書き込めません。");
            try (OutputStream output = descriptor.createOutputStream()) {
                track(output);
                try {
                    for (int offset = 0; offset < ciphertext.length; offset += STREAM_BUFFER_BYTES) {
                        ensureOpen();
                        output.write(ciphertext, offset, Math.min(STREAM_BUFFER_BYTES, ciphertext.length - offset));
                    }
                    ensureOpen(); output.flush();
                } finally { untrack(output); }
            }
            ensureOpen();
        } catch (RuntimeException e) { throw providerFailure(e); }
    }

    /** Writes only LocalStore's owned staging document, with bounded ciphertext memory. */
    @Override public void write(String id, ReadableByteChannel ciphertext, long expectedSize) throws IOException {
        requireWritableScope();
        if (expectedSize < 0) throw new IOException("Invalid ciphertext size.");
        Record record = record(id);
        if (record.document.directory || (record.flags & DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0) {
            throw new IOException("ファイルの保存先が不正です。");
        }
        requireFlag(record, DocumentsContract.Document.FLAG_SUPPORTS_WRITE);
        byte[] bytes = new byte[(int) Math.min(Math.max(1, expectedSize), STREAM_BUFFER_BYTES)];
        try (AssetFileDescriptor descriptor = resolver.openAssetFileDescriptor(documentUri(id), "wt", cancellation)) {
            if (descriptor == null) throw new IOException("ファイルを書き込めません。");
            try (OutputStream output = descriptor.createOutputStream()) {
                track(output);
                try {
                    ByteBuffer buffer = ByteBuffer.wrap(bytes);
                    long written = 0;
                    int idleReads = 0;
                    while (true) {
                        ensureOpen();
                        buffer.clear();
                        int count = ciphertext.read(buffer);
                        ensureOpen();
                        if (count < 0) break;
                        if (count == 0) {
                            if (++idleReads > 64) throw new IOException("Ciphertext stream made no progress.");
                            continue;
                        }
                        idleReads = 0;
                        if (count > expectedSize - written) throw new IOException("Ciphertext exceeds its declared size.");
                        output.write(bytes, 0, count);
                        written += count;
                        Arrays.fill(bytes, 0, count, (byte) 0);
                    }
                    if (written != expectedSize) throw new IOException("Ciphertext stream is truncated.");
                    ensureOpen();
                    output.flush();
                } finally { untrack(output); }
            }
            ensureOpen();
        } catch (RuntimeException e) { throw providerFailure(e); }
        finally { Arrays.fill(bytes, (byte) 0); }
    }

    @Override public LocalStore.Document create(String parentId, String name, boolean directory) throws IOException {
        requireWritableScope();
        Record parent = record(parentId);
        if (!parent.document.directory) throw new IOException("保存先がフォルダーではありません。");
        requireFlag(parent, DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE);
        try {
            ensureOpen();
            Uri created = DocumentsContract.createDocument(resolver, documentUri(parentId),
                    directory ? DocumentsContract.Document.MIME_TYPE_DIR : "application/octet-stream", name);
            return returnedDocument(created);
        } catch (RuntimeException e) { throw providerFailure(e); }
    }

    @Override public LocalStore.Document rename(String id, String name) throws IOException {
        requireWritableScope();
        requireFlag(record(id), DocumentsContract.Document.FLAG_SUPPORTS_RENAME);
        try {
            ensureOpen();
            return returnedDocument(DocumentsContract.renameDocument(resolver, documentUri(id), name));
        } catch (RuntimeException e) { throw providerFailure(e); }
    }

    @Override public void delete(String id) throws IOException {
        requireWritableScope();
        if (root.equals(id)) throw new IOException("保管庫ルートは削除できません。");
        requireFlag(record(id), DocumentsContract.Document.FLAG_SUPPORTS_DELETE);
        try {
            ensureOpen();
            if (!DocumentsContract.deleteDocument(resolver, documentUri(id))) throw new IOException("作業ファイルを削除できません。");
        } catch (RuntimeException e) { throw providerFailure(e); }
    }

    private LocalStore.Document returnedDocument(Uri uri) throws IOException {
        if (uri == null || !"content".equals(uri.getScheme()) || !tree.getAuthority().equals(uri.getAuthority())) {
            throw new IOException("フォルダー提供元が無効な結果を返しました。");
        }
        return record(DocumentsContract.getDocumentId(uri)).document;
    }
    private void requireWritableScope() throws IOException {
        if (!writableRoot) throw new IOException("Plaintext source access is read-only.");
    }

    private void registerSourceChild(String parentId, LocalStore.Document document) throws IOException {
        if (sourcePaths == null) return;
        String name = document.name;
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            throw new IOException("The source provider returned an unsafe filename.");
        }
        for (int i = 0; i < name.length(); i++) {
            if (Character.isISOControl(name.charAt(i))) throw new IOException("The source provider returned an unsafe filename.");
        }
        Path parent;
        synchronized (gate) {
            ensureOpen();
            parent = sourcePaths.get(parentId);
        }
        if (parent == null) throw new IOException("Unknown source folder identity.");
        Path child = parent.resolve(name).toAbsolutePath().normalize();
        if (!parent.equals(child.getParent())) throw new IOException("Source folder escape rejected.");
        SourcePathChecks.requireDocument(child, document.directory);
        synchronized (gate) {
            ensureOpen();
            Path previous = sourcePaths.get(document.id);
            if (previous != null && !previous.equals(child)) throw new IOException("Repeated source document identity.");
            sourcePaths.put(document.id, child);
        }
    }

    private void checkSourcePath(String id) throws IOException {
        if (sourcePaths == null) return;
        Path path;
        synchronized (gate) {
            ensureOpen();
            path = sourcePaths.get(id);
        }
        if (path == null) throw new IOException("Unknown source document identity.");
        SourcePathChecks.requireUnaliased(path);
        ensureOpen();
    }

    private Uri documentUri(String id) throws IOException {
        ensureOpen();
        checkSourcePath(id);
        Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, id);
        // Document IDs are opaque: never turn them into filesystem paths or concatenate URLs.
        // Before API 29 the framework enforces the tree grant when these URIs are opened.
        // All IDs come from traversing this tree or from its create/rename operations.
        if (!root.equals(id) && Build.VERSION.SDK_INT >= 29) {
            try {
                Uri rootUri = DocumentsContract.buildDocumentUriUsingTree(tree, root);
                if (!DocumentsContract.isChildDocument(resolver, rootUri, uri)) {
                    throw new IOException("選択した保管庫の外へのアクセスを拒否しました。");
                }
            } catch (RuntimeException e) { throw providerFailure(e); }
        }
        return uri;
    }
    private Record record(String id) throws IOException {
        try (Cursor cursor = resolver.query(documentUri(id), COLUMNS, null, cancellation)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException("保管庫のファイルが見つかりません。");
            Record record = fromCursor(cursor);
            if (!id.equals(record.document.id) || cursor.moveToNext()) throw new IOException("フォルダーの応答が不正です。");
            ensureOpen(); return record;
        } catch (RuntimeException e) { throw providerFailure(e); }
    }
    private static Record fromCursor(Cursor cursor) throws IOException {
        String id = cursor.getString(cursor.getColumnIndexOrThrow(COLUMNS[0]));
        String name = cursor.getString(cursor.getColumnIndexOrThrow(COLUMNS[1]));
        String mime = cursor.getString(cursor.getColumnIndexOrThrow(COLUMNS[2]));
        if (id == null || name == null || mime == null) throw new IOException("フォルダーの応答が不正です。");
        int modifiedColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
        Long lastModifiedMillis = modifiedColumn >= 0 && !cursor.isNull(modifiedColumn)
                ? cursor.getLong(modifiedColumn) : null;
        return new Record(new LocalStore.Document(id, name, DocumentsContract.Document.MIME_TYPE_DIR.equals(mime),
                        -1, lastModifiedMillis),
                cursor.getInt(cursor.getColumnIndexOrThrow(COLUMNS[3])));
    }
    private static final class Record {
        final LocalStore.Document document;
        final int flags;
        Record(LocalStore.Document document, int flags) { this.document = document; this.flags = flags; }
    }
    private static void requireFlag(Record record, int flag) throws IOException {
        if ((record.flags & flag) == 0) throw new IOException("このフォルダー提供元は必要な書き込み操作に対応していません。");
    }
    private static IOException providerFailure(RuntimeException cause) {
        return new IOException("フォルダーへのアクセス権または提供元の対応機能を確認してください。", cause);
    }
    private void ensureOpen() throws IOException { if (closed) throw new IOException("保管庫はロックされています。"); }
    private void track(Closeable stream) throws IOException {
        synchronized (gate) {
            if (closed) { stream.close(); throw new IOException("保管庫はロックされています。"); }
            streams.add(stream);
        }
    }
    private void untrack(Closeable stream) { synchronized (gate) { streams.remove(stream); } }
    @Override public void close() {
        List<Closeable> owned;
        synchronized (gate) { closed = true; owned = new ArrayList<>(streams); streams.clear(); if (sourcePaths != null) sourcePaths.clear(); }
        try { cancellation.cancel(); } catch (RuntimeException ignored) { /* Still close every owned descriptor. */ }
        for (Closeable stream : owned) try { stream.close(); } catch (IOException | RuntimeException ignored) { }
    }
}
