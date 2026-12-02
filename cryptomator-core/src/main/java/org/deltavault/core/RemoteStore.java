package org.deltavault.core;

import java.io.IOException;
import java.nio.channels.ReadableByteChannel;
import java.util.List;

/** Paths are relative to the selected vault root, never URLs or absolute paths. */
public interface RemoteStore extends AutoCloseable {
    /** Ciphertext-only, fixed-length random access. Close cancels outstanding reads. */
    interface Reader extends AutoCloseable {
        long size();
        void readFully(long position, byte[] destination, int offset, int length) throws IOException;
        @Override void close();
    }
    int MAX_RANGE_BYTES = 256 * 1024;
    static void checkRange(long size, long position, byte[] destination, int offset, int length) throws IOException {
        if (destination == null || offset < 0 || length < 0 || length > destination.length - offset
                || length > MAX_RANGE_BYTES || position < 0 || position > size || length > size - position) {
            throw new IOException("Invalid or oversized ciphertext range");
        }
    }
    default Reader openReader(String path) throws IOException {
        throw new IOException("This storage provider does not support seekable video playback");
    }
    final class Blob implements AutoCloseable {
        public final byte[] bytes;
        public final String etag;
        public Blob(byte[] bytes, String etag) { this.bytes = bytes; this.etag = etag; }
        @Override public void close() { java.util.Arrays.fill(bytes, (byte) 0); }
    }
    final class Entry {
        public final String path;
        public final boolean directory;
        public final Long lastModifiedMillis;
        public Entry(String path, boolean directory) { this(path, directory, null); }
        public Entry(String path, boolean directory, Long lastModifiedMillis) {
            this.path = path;
            this.directory = directory;
            this.lastModifiedMillis = lastModifiedMillis;
        }
    }
    Blob get(String path, int maxBytes) throws IOException;
    List<Entry> list(String path) throws IOException;
    /** createOnly uses If-None-Match: *, updates require a strong expected ETag. */
    void put(String path, byte[] bytes, String expectedEtag, boolean createOnly) throws IOException;
    /**
     * Creates a new object from exactly {@code ciphertextSize} streamed bytes. Implementations
     * must not overwrite an existing object and must consume through EOF before returning.
     * The caller owns and closes the channel. Providers that cannot guarantee bounded streaming
     * and create-only publication must leave the default unsupported implementation in place.
     */
    default void putStream(String path, ReadableByteChannel ciphertext, long ciphertextSize) throws IOException {
        throw new IOException("This storage provider does not support streamed create-only writes");
    }
    /** Creates a streamed ciphertext object and preserves its modification time when supported. */
    default void putStream(
            String path, ReadableByteChannel ciphertext, long ciphertextSize, Long lastModifiedMillis
    ) throws IOException {
        putStream(path, ciphertext, ciphertextSize);
    }
    /**
     * Replaces an existing object from exactly {@code ciphertextSize} streamed bytes if its
     * current strong ETag still matches. Implementations must stage and verify the complete
     * stream before publication, and must leave the existing object intact on write failure.
     * Providers that cannot guarantee conditional, bounded streaming must keep this unsupported.
     */
    default void putStream(String path, ReadableByteChannel ciphertext, long ciphertextSize, String expectedEtag) throws IOException {
        throw new IOException("This storage provider does not support conditional streamed overwrites");
    }
    void mkdir(String path) throws IOException;
    /** Publish a completed staged object atomically; never replace a destination. */
    void move(String sourcePath, String destinationPath) throws IOException;
    /** Rename one existing entry to an absent sibling without replacing it. */
    default void renameEntry(String sourcePath, String destinationPath) throws IOException {
        throw new IOException("This storage provider does not support entry renames");
    }
    /**
     * Replaces a logical name using a completed same-folder upload stage. The original must
     * remain visible until the staged entry has been published and verified. Implementations
     * must retire the original through a hidden name before recursively deleting it.
     */
    default void publishRenamedEntry(
            String sourcePath, String stagePath, String destinationPath, byte[] expectedNameMapping
    ) throws IOException {
        throw new IOException("This storage provider does not support staged entry renames");
    }
    @Override void close();
}
