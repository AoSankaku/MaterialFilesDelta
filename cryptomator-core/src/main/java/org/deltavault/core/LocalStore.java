package org.deltavault.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** A scoped local store. The tree adapter exposes opaque IDs, never unrestricted filesystem paths. */
public final class LocalStore implements RemoteStore {
    private static final int MAX_LIST_ENTRIES = 10_000;
    private static final int MAX_CIPHERTEXT_BYTES = 17 * 1024 * 1024;
    private static final long MAX_STREAM_CIPHERTEXT_BYTES = 1L << 40;
    private static final int MAX_BASENAME_BYTES = 255;
    private static final int MAX_BACKUP_SOURCE_BYTES = 220;
    private static final int BACKUP_SUFFIX_BYTES = 24; // "." + 16 hex + ".backup"
    private static final int MAX_NAME_MAPPING_BYTES = 16 * 1024;
    private static final Pattern UPLOAD_NAME = Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.upload");
    private static final Pattern RECOVERY_NAME = Pattern.compile("(?:[A-Za-z0-9_-]+={0,}|contents)\\.c9[rs]\\.[0-9a-f]{16}\\.backup");
    private static final Pattern ETAG = Pattern.compile("\\\"sha256-[A-Za-z0-9_-]{43}\\\"");

    /** Immutable result returned by a document tree operation. */
    public static final class Document {
        public final String id;
        public final String name;
        public final boolean directory;
        /** File size observed during enumeration, or -1 if unavailable or a directory. */
        public final long size;
        /** Backing entry's last modification time in milliseconds since the epoch, when available. */
        public final Long lastModifiedMillis;

        public Document(String id, String name, boolean directory) {
            this(id, name, directory, -1);
        }

        public Document(String id, String name, boolean directory, long size) {
            this(id, name, directory, size, null);
        }

        public Document(String id, String name, boolean directory, long size, Long lastModifiedMillis) {
            this.id = id;
            this.name = name;
            this.directory = directory;
            this.size = directory ? -1 : size;
            this.lastModifiedMillis = lastModifiedMillis;
        }
    }

    /** Minimal, Android-free surface implemented by scoped local and document-provider adapters. */
    public interface DocumentTree extends AutoCloseable {
        String rootId();
        List<Document> children(String id) throws IOException;
        /** Returns the immediate child with exactly this name, or null if it is absent. */
        default Document findChild(String parentId, String name) throws IOException {
            validateBasenameFromProvider(name);
            return findByName(validatedChildren(children(parentId)), name);
        }
        InputStream read(String id) throws IOException;
        /** Consumes exactly size bytes and EOF into the existing staged document. */
        default void write(String id, ReadableByteChannel ciphertext, long size) throws IOException {
            throw new IOException("This folder provider does not support streamed writes");
        }
        /** Writes a staged file, preserving its modification time when one is supplied. */
        default void write(String id, ReadableByteChannel ciphertext, long size, Long lastModifiedMillis)
                throws IOException {
            if (lastModifiedMillis != null) {
                throw new IOException("This folder provider cannot preserve modification times");
            }
            write(id, ciphertext, size);
        }
        /** Whether streamed writes can preserve document modification times. */
        default boolean supportsLastModifiedTime() { return false; }
        default Reader openReader(String id) throws IOException {
            throw new IOException("This folder provider does not support seekable files");
        }
        void write(String id, byte[] ciphertext) throws IOException;
        Document create(String parentId, String name, boolean directory) throws IOException;
        Document rename(String id, String newName) throws IOException;
        void delete(String id) throws IOException;
        @Override void close();
    }

    private final DocumentTree tree;
    private final String rootId;
    private final Object stateGate = new Object();
    private final ReentrantLock mutationGate = new ReentrantLock();
    private final SecureRandom random = new SecureRandom();
    private volatile boolean closed;

    public LocalStore(DocumentTree tree) throws IOException {
        if (tree == null) throw new IllegalArgumentException("A document tree is required.");
        this.tree = tree;
        this.rootId = validId(tree.rootId());
    }

    @Override public Blob get(String path, int maxBytes) throws IOException {
        ensureOpen();
        validatePath(path, false);
        if (maxBytes < 0) throw new IllegalArgumentException("maxBytes must not be negative.");
        Document document = resolve(path, false);
        if (document.directory) throw new IOException("A folder cannot be read as a file.");
        byte[] bytes = readBounded(document.id, maxBytes);
        try {
            ensureOpen();
            return new Blob(bytes, etag(bytes));
        } catch (IOException | RuntimeException e) {
            Arrays.fill(bytes, (byte) 0);
            throw e;
        }
    }

    @Override public Reader openReader(String path) throws IOException {
        ensureOpen(); validatePath(path, false);
        Document document = resolve(path, false);
        if (document.directory) throw new IOException("A folder cannot be played as a movie");
        Reader reader = tree.openReader(document.id);
        try {
            ensureOpen();
            return new Reader() {
                @Override public long size() { return reader.size(); }
                @Override public void readFully(long position, byte[] destination, int offset, int length) throws IOException {
                    ensureOpen(); reader.readFully(position, destination, offset, length); ensureOpen();
                }
                @Override public void close() { reader.close(); }
            };
        } catch (IOException | RuntimeException e) { reader.close(); throw e; }
    }

    @Override public List<Entry> list(String path) throws IOException {
        ensureOpen();
        validatePath(path, true);
        Document parent = path.isEmpty() ? new Document(rootId, "", true) : resolve(path, true);
        if (!parent.directory) throw new IOException("The requested parent is not a folder.");
        List<Document> documents = children(parent.id);
        List<Entry> entries = new ArrayList<>(documents.size());
        for (Document document : documents) {
            ensureOpen();
            entries.add(new Entry(path.isEmpty() ? document.name : path + "/" + document.name,
                    document.directory, document.lastModifiedMillis));
        }
        ensureOpen();
        return Collections.unmodifiableList(entries);
    }

    @Override public void put(String path, byte[] bytes, String expectedEtag, boolean createOnly) throws IOException {
        ensureOpen();
        validatePath(path, false);
        if (bytes == null) throw new IllegalArgumentException("ciphertext is required.");
        mutationGate.lock();
        try {
            ensureOpen();
            String parentPath = parentPath(path);
            String basename = basename(path);
            Document parent = parentPath.isEmpty() ? new Document(rootId, "", true) : resolve(parentPath, true);
            if (!parent.directory) throw new IOException("The requested parent is not a folder.");
            List<Document> before = children(parent.id);
            Document original = findByName(before, basename);
            if (createOnly) {
                if (original != null) throw new IOException("An entry with this name already exists.");
                publishNew(parent, basename, bytes, before);
                return;
            }
            requireExpectedEtag(expectedEtag);
            if (original == null || original.directory) throw new IOException("The file to overwrite no longer exists.");
            if (utf8Length(basename) > MAX_BACKUP_SOURCE_BYTES) {
                throw new IOException("The encrypted filename is too long for a recoverable overwrite.");
            }
            replaceExisting(parent, basename, original, expectedEtag, MAX_CIPHERTEXT_BYTES, -1, false, stage -> {
                writeAndVerify(stage, bytes);
                return etag(bytes);
            });
        } finally {
            mutationGate.unlock();
        }
    }

    /** Creates a large ciphertext object through a verified, same-folder upload stage. */
    @Override public void putStream(String path, ReadableByteChannel ciphertext, long ciphertextSize) throws IOException {
        putStream(path, ciphertext, ciphertextSize, (Long) null);
    }

    /** Creates a ciphertext object and preserves its modification time when the tree supports it. */
    @Override public void putStream(
            String path, ReadableByteChannel ciphertext, long ciphertextSize, Long lastModifiedMillis
    ) throws IOException {
        ensureOpen();
        validatePath(path, false);
        if (ciphertext == null || ciphertextSize < 0 || ciphertextSize > MAX_STREAM_CIPHERTEXT_BYTES) {
            throw new IOException("Invalid or oversized ciphertext stream");
        }
        mutationGate.lock();
        try {
            ensureOpen();
            String parentPath = parentPath(path);
            String basename = basename(path);
            Document parent = parentPath.isEmpty() ? new Document(rootId, "", true) : resolve(parentPath, true);
            if (!parent.directory) throw new IOException("The requested parent is not a folder.");
            if (findExactChild(parent.id, basename) != null) throw new IOException("An entry with this name already exists.");

            String stageName = UUID.randomUUID().toString() + ".upload";
            Document stage = createOwned(parent.id, stageName, false, children(parent.id));
            boolean published = false;
            String sourceDigest = null;
            try {
                sourceDigest = writeStreamAndVerify(
                        stage.id, ciphertext, ciphertextSize,
                        tree.supportsLastModifiedTime() ? lastModifiedMillis : null
                );
                ensureOpen();
                ensureNotInterrupted();
                if (findExactChild(parent.id, basename) != null) {
                    throw new IOException("The destination already exists.");
                }
                String expectedEtag = etagForDigest(sourceDigest);
                ensureNotInterrupted();
                try {
                    stage = renameExact(parent.id, stage, basename);
                    published = true;
                } catch (RenameFailure renameFailure) {
                    Document completed = findPublishedCipher(parent.id, basename, expectedEtag, renameFailure, ciphertextSize);
                    if (completed == null) throw renameFailure;
                    stage = completed;
                    published = true;
                }
            } catch (IOException | RuntimeException failure) {
                if (!published && failure instanceof RenameFailure renameFailure
                        && renameFailure.actual != null && !renameFailure.actual.directory
                        && sourceDigest != null && etagForDigest(sourceDigest).equals(safeDigest(renameFailure.actual.id, failure, ciphertextSize))) {
                    stage = renameFailure.actual;
                }
                if (!published) deleteOwned(stage.id, failure);
                if (failure instanceof IOException io) throw io;
                throw new IOException("Local storage operation failed.", failure);
            }
        } finally {
            mutationGate.unlock();
        }
    }

    /** Streams a verified replacement while retaining the old ciphertext under its recovery name. */
    @Override public void putStream(String path, ReadableByteChannel ciphertext, long ciphertextSize, String expectedEtag) throws IOException {
        ensureOpen();
        validatePath(path, false);
        requireExpectedEtag(expectedEtag);
        if (ciphertext == null || ciphertextSize < 0 || ciphertextSize > MAX_STREAM_CIPHERTEXT_BYTES) {
            throw new IOException("Invalid or oversized ciphertext stream");
        }
        mutationGate.lock();
        try {
            ensureOpen();
            String parentPath = parentPath(path);
            String basename = basename(path);
            Document parent = parentPath.isEmpty() ? new Document(rootId, "", true) : resolve(parentPath, true);
            if (!parent.directory) throw new IOException("The requested parent is not a folder.");
            Document original = findByName(children(parent.id), basename);
            if (original == null || original.directory) throw new IOException("The file to overwrite no longer exists.");
            if (utf8Length(basename) > MAX_BACKUP_SOURCE_BYTES) {
                throw new IOException("The encrypted filename is too long for a recoverable overwrite.");
            }
            replaceExisting(parent, basename, original, expectedEtag, MAX_STREAM_CIPHERTEXT_BYTES, ciphertextSize, true,
                    stage -> etagForDigest(writeStreamAndVerify(stage.id, ciphertext, ciphertextSize, null)));
        } finally {
            mutationGate.unlock();
        }
    }

    @Override public void mkdir(String path) throws IOException {
        ensureOpen();
        validatePath(path, true);
        if (path.isEmpty()) return;
        mutationGate.lock();
        try {
            ensureOpen();
            String parentPath = parentPath(path);
            String name = basename(path);
            Document parent = parentPath.isEmpty() ? new Document(rootId, "", true) : resolve(parentPath, true);
            if (!parent.directory) throw new IOException("The requested parent is not a folder.");
            Document existing = findByName(children(parent.id), name);
            if (existing != null) {
                if (!existing.directory) throw new IOException("A file already exists with this name.");
                return;
            }
            createOwned(parent.id, name, true, children(parent.id));
        } finally {
            mutationGate.unlock();
        }
    }

    /** Only same-parent UUID upload folders can be published through this operation. */
    @Override public void move(String sourcePath, String destinationPath) throws IOException {
        ensureOpen();
        validatePath(sourcePath, false);
        validatePath(destinationPath, false);
        String sourceParentPath = parentPath(sourcePath);
        String destinationParentPath = parentPath(destinationPath);
        if (!sourceParentPath.equals(destinationParentPath)) throw new IOException("Only same-folder publication is supported.");
        if (!UPLOAD_NAME.matcher(basename(sourcePath)).matches()) throw new IOException("Only staged upload folders can be published.");
        mutationGate.lock();
        try {
            ensureOpen();
            Document parent = sourceParentPath.isEmpty() ? new Document(rootId, "", true) : resolve(sourceParentPath, true);
            if (!parent.directory) throw new IOException("The requested parent is not a folder.");
            List<Document> siblings = children(parent.id);
            Document source = findByName(siblings, basename(sourcePath));
            if (source == null || !source.directory) throw new IOException("The staged folder no longer exists.");
            if (findByName(siblings, basename(destinationPath)) != null) throw new IOException("The destination already exists.");
            try {
                source = renameExact(parent.id, source, basename(destinationPath));
            } catch (IOException | RuntimeException failure) {
                if (failure instanceof RenameFailure renameFailure && renameFailure.actual != null && renameFailure.actual.directory) {
                    source = renameFailure.actual;
                }
                restoreSourceIfSafe(parent.id, source, basename(sourcePath), failure);
                if (failure instanceof IOException io) throw io;
                throw new IOException("Local storage operation failed.", failure);
            }
        } finally {
            mutationGate.unlock();
        }
    }

    /** Renames one existing entry to an absent sibling without replacing another entry. */
    @Override public void renameEntry(String sourcePath, String destinationPath) throws IOException {
        ensureOpen();
        validatePath(sourcePath, false);
        validatePath(destinationPath, false);
        String parentPath = parentPath(sourcePath);
        if (!parentPath.equals(parentPath(destinationPath))
                || basename(sourcePath).equals(basename(destinationPath))) {
            throw new IOException("An entry rename must target a different name in the same folder.");
        }
        mutationGate.lock();
        try {
            ensureOpen();
            Document parent = parentPath.isEmpty()
                    ? new Document(rootId, "", true) : resolve(parentPath, true);
            if (!parent.directory) throw new IOException("The requested parent is not a folder.");
            List<Document> siblings = children(parent.id);
            Document source = findByName(siblings, basename(sourcePath));
            if (source == null) throw new IOException("The entry to rename no longer exists.");
            if (findByName(siblings, basename(destinationPath)) != null) {
                throw new FileAlreadyExistsException(destinationPath);
            }
            try {
                renameExact(parent.id, source, basename(destinationPath));
            } catch (RenameFailure failure) {
                Document moved = failure.actual;
                boolean ownedUnexpectedName = moved != null &&
                        (failure.reportedByRename || source.id.equals(moved.id));
                if (ownedUnexpectedName && !basename(destinationPath).equals(moved.name)) {
                    restoreRenamedSourceIfSafe(parent.id, source, moved, basename(sourcePath), failure);
                }
                if (moved != null && (source.id.equals(moved.id) || failure.reportedByRename)
                        && basename(destinationPath).equals(moved.name)
                        && source.directory == moved.directory) {
                    Document current = findExactChild(parent.id, basename(destinationPath));
                    if (current != null && moved.id.equals(current.id) && source.directory == current.directory) {
                        return; // The provider completed the rename before reporting an I/O error.
                    }
                }
                throw failure;
            }
        } finally {
            mutationGate.unlock();
        }
    }

    /** Publishes a verified staged entry, then retires and removes the original by identity. */
    @Override public void publishRenamedEntry(
            String sourcePath, String stagePath, String destinationPath, byte[] expectedNameMapping
    ) throws IOException {
        ensureOpen();
        validatePath(sourcePath, false);
        validatePath(stagePath, false);
        validatePath(destinationPath, false);
        String parentPath = parentPath(sourcePath);
        if (!parentPath.equals(parentPath(stagePath)) || !parentPath.equals(parentPath(destinationPath))
                || basename(sourcePath).equals(basename(destinationPath))
                || !UPLOAD_NAME.matcher(basename(stagePath)).matches()) {
            throw new IOException("A staged rename requires distinct entries in the same folder.");
        }
        if (destinationPath.endsWith(".c9s") != (expectedNameMapping != null)) {
            throw new IOException("The shortened filename mapping does not match the destination format.");
        }
        mutationGate.lock();
        try {
            ensureOpen();
            Document parent = parentPath.isEmpty()
                    ? new Document(rootId, "", true) : resolve(parentPath, true);
            if (!parent.directory) throw new IOException("The requested parent is not a folder.");
            List<Document> siblings = children(parent.id);
            Document source = findByName(siblings, basename(sourcePath));
            Document stage = findByName(siblings, basename(stagePath));
            if (source == null) throw new IOException("The entry to rename no longer exists.");
            if (stage == null) throw new IOException("The staged replacement no longer exists.");
            if (findByName(siblings, basename(destinationPath)) != null) {
                throw new FileAlreadyExistsException(destinationPath);
            }

            EntryFingerprint sourceFingerprint = entryFingerprint(source);
            EntryFingerprint stageFingerprint = null;
            Document published = null;
            boolean stagePublished = false;
            try {
                stageFingerprint = entryFingerprint(stage);
                if (!sourceFingerprint.samePayload(stageFingerprint)
                        || !Arrays.equals(stageFingerprint.nameMapping, expectedNameMapping)) {
                    throw new IOException("The staged replacement does not match the current source.");
                }
                if (findByName(children(parent.id), basename(destinationPath)) != null) {
                    throw new FileAlreadyExistsException(destinationPath);
                }
                try {
                    published = renameExact(parent.id, stage, basename(destinationPath));
                    stagePublished = true;
                } catch (RenameFailure failure) {
                    Document candidate = failure.actual;
                    boolean stageWasMoved = findByName(children(parent.id), basename(stagePath)) == null;
                    if (failure.reportedByRename && candidate != null
                            && basename(destinationPath).equals(candidate.name) && stageWasMoved) {
                        published = candidate;
                        stagePublished = true;
                    } else if (candidate != null && stage.id.equals(candidate.id)
                            && basename(destinationPath).equals(candidate.name) && stageWasMoved) {
                        published = candidate;
                        stagePublished = true;
                    } else {
                        if (candidate != null && (stage.id.equals(candidate.id) || failure.reportedByRename)
                                && !basename(destinationPath).equals(candidate.name)) {
                            restoreRenamedSourceIfSafe(parent.id, stage, candidate, basename(stagePath), failure);
                        }
                        cleanupOwnedStage(parent.id, basename(stagePath), stage, failure);
                        throw failure;
                    }
                }

                try {
                    verifyPublishedEntry(parent.id, basename(destinationPath), published,
                            stageFingerprint, expectedNameMapping);
                } catch (IOException | RuntimeException failure) {
                    quarantinePublishedStage(parent.id, basename(destinationPath), published, failure);
                    throw failure;
                }

                // Recheck the source and publication immediately before retiring the source.
                try {
                    verifyEntryStillCurrent(parent.id, source, basename(sourcePath), sourceFingerprint);
                } catch (IOException | RuntimeException failure) {
                    quarantinePublishedStage(parent.id, basename(destinationPath), published, failure);
                    throw failure;
                }
                verifyEntryIdentity(parent.id, basename(destinationPath), published);

                String retiredName = newUploadName(parent.id);
                Document retired;
                try {
                    retired = renameExact(parent.id, source, retiredName);
                } catch (RenameFailure failure) {
                    Document candidate = failure.actual;
                    boolean owned = candidate != null && retiredName.equals(candidate.name)
                            && (failure.reportedByRename || source.id.equals(candidate.id));
                    if (!owned || findByName(children(parent.id), basename(sourcePath)) != null) {
                        restoreRenamedSourceIfSafe(parent.id, source, candidate, basename(sourcePath), failure);
                        throw failure;
                    }
                    retired = candidate;
                }
                try {
                    verifyEntry(retired, retiredName, sourceFingerprint);
                    if (findByName(children(parent.id), basename(sourcePath)) != null) {
                        throw new IOException("The original entry could not be safely retired.");
                    }
                    verifyPublishedEntry(parent.id, basename(destinationPath), published,
                            stageFingerprint, expectedNameMapping);
                } catch (IOException | RuntimeException failure) {
                    quarantinePublishedStage(parent.id, basename(destinationPath), published, failure);
                    restoreRetiredEntryIfSafe(parent.id, retired, basename(sourcePath), retiredName, failure);
                    throw failure;
                }

                if (!sourceFingerprint.hasRecovery) {
                    try {
                        tree.delete(retired.id);
                        ensureOpen();
                    } catch (IOException | RuntimeException failure) {
                        try {
                            Document remaining = findByName(children(parent.id), retiredName);
                            if (remaining == null || !retired.id.equals(remaining.id)) {
                                verifyEntryIdentity(parent.id, basename(destinationPath), published);
                                return;
                            }
                        } catch (IOException | RuntimeException lookupFailure) {
                            failure.addSuppressed(lookupFailure);
                        }
                        failure.addSuppressed(new IOException("The retired source remains hidden and was kept for recovery."));
                        if (failure instanceof IOException io) throw io;
                        throw new IOException("The retired source remains hidden and was kept for recovery.", failure);
                    }
                    Document remainingRetired = findByName(children(parent.id), retiredName);
                    if (remainingRetired != null && retired.id.equals(remainingRetired.id)) {
                        throw new IOException("The retired source remains hidden and was kept for recovery.");
                    }
                }
                verifyEntryIdentity(parent.id, basename(destinationPath), published);
            } catch (IOException | RuntimeException failure) {
                if (!stagePublished) cleanupOwnedStage(parent.id, basename(stagePath), stage, failure);
                throw failure;
            } finally {
                sourceFingerprint.wipe();
                if (stageFingerprint != null) stageFingerprint.wipe();
            }
        } finally {
            mutationGate.unlock();
        }
    }

    private EntryFingerprint entryFingerprint(Document entry) throws IOException {
        if (!entry.directory) {
            return new EntryFingerprint(false, false,
                    digest(entry.id, MAX_STREAM_CIPHERTEXT_BYTES, false, true), null, false);
        }
        List<Document> children = validatedChildren(tree.children(entry.id));
        Document name = findByName(children, "name.c9s");
        Document contents = findByName(children, "contents.c9r");
        Document marker = findByName(children, "dir.c9r");
        boolean hasRecovery = false;
        for (Document child : children) {
            if (child == name || child == contents || child == marker) continue;
            if (RECOVERY_NAME.matcher(child.name).matches() || UPLOAD_NAME.matcher(child.name).matches()) {
                hasRecovery = true;
                continue;
            }
            throw new IOException("The encrypted entry wrapper has unknown or malformed children.");
        }
        if (findByName(children, "symlink.c9r") != null || (contents != null && marker != null)
                || (contents == null && marker == null) || (name != null && name.directory)) {
            throw new IOException("The encrypted entry wrapper has unknown or malformed children.");
        }
        byte[] nameMapping = name == null ? null : readBounded(name.id, MAX_NAME_MAPPING_BYTES);
        Document payload = contents != null ? contents : marker;
        if (payload.directory) {
            if (nameMapping != null) Arrays.fill(nameMapping, (byte) 0);
            throw new IOException("The encrypted entry wrapper contains a folder payload.");
        }
        try {
            return new EntryFingerprint(true, marker != null,
                    digest(payload.id, MAX_STREAM_CIPHERTEXT_BYTES, false, true), nameMapping, hasRecovery);
        } catch (IOException | RuntimeException failure) {
            if (nameMapping != null) Arrays.fill(nameMapping, (byte) 0);
            throw failure;
        }
    }

    private void verifyEntryStillCurrent(
            String parentId, Document expected, String name, EntryFingerprint fingerprint
    ) throws IOException {
        Document current = findByName(children(parentId), name);
        if (current == null || !expected.id.equals(current.id) || current.directory != expected.directory) {
            throw new IOException("The source changed during rename. The new entry was kept.");
        }
        verifyEntry(current, name, fingerprint);
    }

    private void verifyEntry(Document entry, String expectedName, EntryFingerprint fingerprint) throws IOException {
        if (!expectedName.equals(entry.name) || entry.directory != fingerprint.physicalDirectory) {
            throw new IOException("The encrypted entry no longer matches its verified contents.");
        }
        EntryFingerprint actual = entryFingerprint(entry);
        try {
            if (!fingerprint.samePayload(actual) || !Arrays.equals(fingerprint.nameMapping, actual.nameMapping)
                    || fingerprint.hasRecovery != actual.hasRecovery) {
                throw new IOException("The encrypted entry no longer matches its verified contents.");
            }
        } finally {
            actual.wipe();
        }
    }

    private void verifyPublishedEntry(
            String parentId, String destinationName, Document expected, EntryFingerprint fingerprint,
            byte[] expectedNameMapping
    ) throws IOException {
        if (expected == null) throw new IOException("The renamed entry could not be confirmed.");
        Document current = findByName(children(parentId), destinationName);
        if (current == null || !expected.id.equals(current.id) || current.directory != expected.directory
                || !destinationName.equals(current.name)) {
            throw new IOException("The published entry changed during rename.");
        }
        EntryFingerprint actual = entryFingerprint(current);
        try {
            if (!fingerprint.samePayload(actual) || !Arrays.equals(actual.nameMapping, expectedNameMapping)
                    || fingerprint.hasRecovery != actual.hasRecovery) {
                throw new IOException("The published encrypted entry did not match the verified stage.");
            }
        } finally {
            actual.wipe();
        }
    }

    private void verifyEntryIdentity(String parentId, String name, Document expected) throws IOException {
        Document current = findByName(children(parentId), name);
        if (current == null || expected == null || !expected.id.equals(current.id)
                || expected.directory != current.directory || !name.equals(current.name)) {
            throw new IOException("The published entry changed during rename.");
        }
    }

    private String newUploadName(String parentId) throws IOException {
        for (int attempt = 0; attempt < 8; attempt++) {
            String candidate = UUID.randomUUID() + ".upload";
            if (findByName(children(parentId), candidate) == null) return candidate;
        }
        throw new IOException("Unable to allocate a unique hidden rename name.");
    }

    private void cleanupOwnedStage(String parentId, String stageName, Document stage, Throwable failure) {
        try {
            Document current = findByName(children(parentId), stageName);
            if (current != null && stage.id.equals(current.id)) {
                EntryFingerprint fingerprint = entryFingerprint(current);
                try {
                    if (!fingerprint.hasRecovery) deleteOwned(stage.id, failure);
                } finally {
                    fingerprint.wipe();
                }
            }
        } catch (IOException | RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
        }
    }

    private void quarantinePublishedStage(String parentId, String destinationName, Document expected,
            Throwable failure) {
        try {
            Document current = findByName(children(parentId), destinationName);
            if (current == null || expected == null || !expected.id.equals(current.id)
                    || current.directory != expected.directory) return;
            String hiddenName = newUploadName(parentId);
            try {
                Document hidden = renameExact(parentId, current, hiddenName);
                if (!hidden.id.equals(current.id)) throw new IOException("The quarantine rename changed stage identity.");
            } catch (RenameFailure renameFailure) {
                Document moved = renameFailure.actual;
                if (moved == null || !hiddenName.equals(moved.name)
                        || !(current.id.equals(moved.id) || renameFailure.reportedByRename)) {
                    restoreRenamedSourceIfSafe(parentId, current, moved, destinationName, renameFailure);
                    throw renameFailure;
                }
            }
        } catch (IOException | RuntimeException quarantineFailure) {
            failure.addSuppressed(quarantineFailure);
        }
    }

    private void restoreRetiredEntryIfSafe(String parentId, Document retired, String sourceName,
            String hiddenName, Throwable failure) {
        try {
            if (retired == null || findByName(children(parentId), sourceName) != null) return;
            Document current = findByName(children(parentId), hiddenName);
            if (current == null || !retired.id.equals(current.id)) return;
            renameExact(parentId, current, sourceName);
        } catch (IOException | RuntimeException restoreFailure) {
            failure.addSuppressed(restoreFailure);
        }
    }

    private void restoreRenamedSourceIfSafe(
            String parentId, Document source, Document moved, String sourceName, Throwable failure
    ) {
        try {
            if (moved == null || !(source.id.equals(moved.id) || failure instanceof RenameFailure renameFailure
                    && renameFailure.reportedByRename) || findByName(children(parentId), sourceName) != null) return;
            renameExact(parentId, moved, sourceName);
        } catch (IOException | RuntimeException restoreFailure) {
            failure.addSuppressed(restoreFailure);
        }
    }

    /** Returns true for retained overwrite copies that VaultSession should hide from normal listings. */
    public static boolean isRecoveryName(String basename) {
        return basename != null && RECOVERY_NAME.matcher(basename).matches();
    }

    @Override public void close() {
        synchronized (stateGate) {
            if (closed) return;
            closed = true;
        }
        // Do not wait for a mutation lock: adapters use close to cancel active I/O.
        try { tree.close(); } catch (RuntimeException ignored) { /* close remains idempotent */ }
    }

    private void publishNew(Document parent, String name, byte[] bytes, List<Document> knownSiblings) throws IOException {
        if (findByName(knownSiblings, name) != null) throw new IOException("An entry with this name already exists.");
        String stageName = UUID.randomUUID().toString() + ".upload";
        Document stage = createOwned(parent.id, stageName, false, children(parent.id));
        boolean published = false;
        try {
            writeAndVerify(stage, bytes);
            ensureOpen();
            if (findByName(children(parent.id), name) != null) throw new IOException("The destination already exists.");
            try {
                stage = renameExact(parent.id, stage, name);
                published = true;
            } catch (RenameFailure renameFailure) {
                Document completed = findPublishedCipher(parent.id, name, etag(bytes), renameFailure);
                if (completed == null) throw renameFailure;
                stage = completed;
                published = true;
            }
        } catch (IOException | RuntimeException failure) {
            if (!published) {
                if (failure instanceof RenameFailure renameFailure && renameFailure.actual != null
                        && !renameFailure.actual.directory && etag(bytes).equals(safeDigest(renameFailure.actual.id, failure))) {
                    stage = renameFailure.actual;
                }
                deleteOwned(stage.id, failure);
            }
            if (failure instanceof IOException io) throw io;
            throw new IOException("Local storage operation failed.", failure);
        }
    }

    private void writeAndVerify(Document stage, byte[] ciphertext) throws IOException {
        ensureOpen();
        byte[] copy = ciphertext.clone();
        try { tree.write(stage.id, copy); }
        finally { Arrays.fill(copy, (byte) 0); }
        ensureOpen();
        if (!digest(stage.id).equals(digest(ciphertext))) throw new IOException("The staged encrypted file did not match the bytes written.");
    }

    private String writeStreamAndVerify(
            String id, ReadableByteChannel ciphertext, long ciphertextSize, Long lastModifiedMillis
    ) throws IOException {
        ensureOpen();
        ensureNotInterrupted();
        DigestingChannel input = new DigestingChannel(ciphertext, ciphertextSize);
        try {
            tree.write(id, input, ciphertextSize, lastModifiedMillis);
            input.requireComplete();
            ensureOpen();
            ensureNotInterrupted();
            String sourceDigest = input.digest();
            String stagedDigest = digest(id, ciphertextSize, true, true);
            if (!sourceDigest.equals(stagedDigest)) {
                throw new IOException("The staged encrypted file did not match the streamed bytes.");
            }
            ensureNotInterrupted();
            return sourceDigest;
        } finally {
            input.close();
        }
    }

    /** Performs the recoverable rename transaction shared by byte-array and streamed overwrites. */
    private void replaceExisting(Document parent, String basename, Document initialOriginal, String expectedEtag,
            long maxOriginalBytes, long exactReplacementSize, boolean interruptible, StageWriter writeStage) throws IOException {
        Document original = initialOriginal;
        if (!expectedEtag.equals(etagForDigest(digest(original.id, maxOriginalBytes, false, interruptible)))) throw versionConflict();

        String stageName = UUID.randomUUID() + ".upload";
        Document stage = createOwned(parent.id, stageName, false, children(parent.id));
        boolean stagePublished = false;
        boolean originalMoved = false;
        boolean originalRenameInFlight = false;
        boolean stageRenameInFlight = false;
        String replacementEtag = null;
        try {
            replacementEtag = writeStage.write(stage);
            ensureOpen();
            if (interruptible) ensureNotInterrupted();
            if (!expectedEtag.equals(etagForDigest(digest(original.id, maxOriginalBytes, false, interruptible)))) throw versionConflict();

            String backupName = newBackupName(basename, parent.id);
            if (interruptible) ensureNotInterrupted();
            // A provider may complete a rename and then report an I/O failure.
            originalMoved = true;
            originalRenameInFlight = true;
            try {
                original = renameExact(parent.id, original, backupName);
            } catch (RenameFailure renameFailure) {
                Document observed = renameFailure.actual;
                if (observed != null && !observed.directory
                        && expectedEtag.equals(safeDigestBounded(observed.id, renameFailure, maxOriginalBytes))) {
                    original = observed;
                }
                throw renameFailure;
            }
            originalRenameInFlight = false;
            if (!expectedEtag.equals(etagForDigest(digest(original.id, maxOriginalBytes, false, interruptible)))) {
                throw new IOException("The original encrypted file changed while it was being moved to recovery storage.");
            }

            if (interruptible) ensureNotInterrupted();
            if (findByName(children(parent.id), basename) != null) throw versionConflict();
            if (interruptible) ensureNotInterrupted();
            stageRenameInFlight = true;
            try {
                stage = renameExact(parent.id, stage, basename);
                stagePublished = true;
            } catch (RenameFailure renameFailure) {
                Document completed = exactReplacementSize >= 0
                        ? findPublishedCipher(parent.id, basename, replacementEtag, renameFailure, exactReplacementSize)
                        : findPublishedCipher(parent.id, basename, replacementEtag, renameFailure);
                if (completed == null) throw renameFailure;
                stage = completed;
                stagePublished = true;
            }
            stageRenameInFlight = false;
        } catch (IOException | RuntimeException failure) {
            if (originalRenameInFlight && failure instanceof RenameFailure renameFailure
                    && renameFailure.actual != null && !renameFailure.actual.directory
                    && expectedEtag.equals(safeDigestBounded(renameFailure.actual.id, failure, maxOriginalBytes))) {
                original = renameFailure.actual;
            }
            if (!stagePublished) {
                if (stageRenameInFlight && failure instanceof RenameFailure renameFailure && renameFailure.actual != null
                        && !renameFailure.actual.directory && replacementMatches(renameFailure.actual.id, failure,
                                replacementEtag, exactReplacementSize)) {
                    stage = renameFailure.actual;
                }
                deleteOwned(stage.id, failure);
            }
            if (originalMoved) restoreOriginalIfSafe(parent.id, original, basename, expectedEtag, maxOriginalBytes, failure);
            if (failure instanceof IOException io) throw io;
            throw new IOException("Local storage operation failed.", failure);
        }
        // The old ciphertext intentionally remains under its recoverable backup name.
    }

    private boolean replacementMatches(String id, Throwable failure, String expectedEtag, long exactSize) {
        if (expectedEtag == null) return false;
        String actual = exactSize >= 0 ? safeDigest(id, failure, exactSize) : safeDigest(id, failure);
        return expectedEtag.equals(actual);
    }

    private Document createOwned(String parentId, String requestedName, boolean directory, List<Document> before) throws IOException {
        ensureOpen();
        if (findByName(before, requestedName) != null) throw new IOException("The destination already exists.");
        Set<String> previousIds = new HashSet<>();
        for (Document child : before) previousIds.add(child.id);
        Document created = tree.create(parentId, requestedName, directory);
        ensureOpen();
        if (created == null || !requestedName.equals(created.name) || created.directory != directory
                || !validIdForIo(created.id) || previousIds.contains(created.id)) {
            if (created != null && validIdForIo(created.id) && !previousIds.contains(created.id)) deleteOwned(created.id, null);
            throw new IOException("The document provider did not create the requested new document.");
        }
        try {
            return verifyChild(parentId, requestedName, created.id, directory);
        } catch (IOException e) {
            deleteOwned(created.id, e);
            throw e;
        }
    }

    private Document renameExact(String parentId, Document source, String destinationName) throws IOException {
        ensureOpen();
        if (findExactChild(parentId, destinationName) != null) throw new FileAlreadyExistsException(destinationName);
        Document renamed = null;
        try {
            renamed = tree.rename(source.id, destinationName);
            ensureOpen();
            if (renamed == null || !validIdForIo(renamed.id) || !destinationName.equals(renamed.name)
                    || source.directory != renamed.directory) {
                throw new RenameFailure("The document provider did not rename the document to the exact requested name.", renamed, null, true);
            }
            return verifyChild(parentId, destinationName, renamed.id, source.directory);
        } catch (RenameFailure e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            Document observed = renamed;
            if (observed == null && !closed) {
                try { observed = findByName(children(parentId), destinationName); }
                catch (IOException lookupFailure) { e.addSuppressed(lookupFailure); }
            }
            throw new RenameFailure("The document provider could not confirm the requested rename.", observed, e,
                    renamed != null);
        }
    }

    private String newBackupName(String originalName, String parentId) throws IOException {
        for (int attempt = 0; attempt < 8; attempt++) {
            byte[] suffix = new byte[8];
            random.nextBytes(suffix);
            StringBuilder hex = new StringBuilder(16);
            for (byte b : suffix) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
            Arrays.fill(suffix, (byte) 0);
            String candidate = originalName + "." + hex + ".backup";
            if (utf8Length(candidate) > MAX_BASENAME_BYTES) throw new IOException("The recovery filename exceeds the provider limit.");
            if (findByName(children(parentId), candidate) == null) return candidate;
        }
        throw new IOException("Unable to allocate a unique recovery filename.");
    }

    private void restoreOriginalIfSafe(String parentId, Document original, String originalName, String expectedEtag, Throwable failure) {
        restoreOriginalIfSafe(parentId, original, originalName, expectedEtag, MAX_CIPHERTEXT_BYTES, failure);
    }

    private void restoreOriginalIfSafe(String parentId, Document original, String originalName, String expectedEtag,
            long maxBytes, Throwable failure) {
        try {
            ensureOpen();
            Document currentOriginalName = findByName(children(parentId), originalName);
            if (currentOriginalName != null) return;
            if (!expectedEtag.equals(etagForDigest(digest(original.id, maxBytes, false)))) {
                throw new IOException("The retained recovery copy changed and was left untouched.");
            }
            renameExact(parentId, original, originalName);
        } catch (IOException | RuntimeException restoreFailure) {
            failure.addSuppressed(restoreFailure);
        }
    }

    private void restoreSourceIfSafe(String parentId, Document source, String sourceName, Throwable failure) {
        try {
            ensureOpen();
            Document currentSourceName = findByName(children(parentId), sourceName);
            if (currentSourceName != null) return;
            renameExact(parentId, source, sourceName);
        } catch (IOException | RuntimeException restoreFailure) {
            failure.addSuppressed(restoreFailure);
        }
    }

    private void deleteOwned(String id, Throwable failure) {
        try {
            ensureOpen();
            tree.delete(id);
            ensureOpen();
        } catch (IOException | RuntimeException cleanupFailure) {
            if (failure != null) failure.addSuppressed(cleanupFailure);
        }
    }

    private Document verifyChild(String parentId, String name, String expectedId, boolean directory) throws IOException {
        Document actual = findExactChild(parentId, name);
        if (actual == null || !expectedId.equals(actual.id) || actual.directory != directory) {
            throw new IOException("The document provider returned an unexpected destination.");
        }
        return actual;
    }

    private Document resolve(String path, boolean finalMustBeDirectory) throws IOException {
        validatePath(path, false);
        String currentId = rootId;
        String[] segments = path.split("/", -1);
        Document current = null;
        for (int i = 0; i < segments.length; i++) {
            current = findExactChild(currentId, segments[i]);
            if (current == null) throw new java.io.FileNotFoundException("The requested local file was not found.");
            if (i < segments.length - 1 && !current.directory) throw new IOException("A path component is not a folder.");
            currentId = current.id;
        }
        if (finalMustBeDirectory && current != null && !current.directory) throw new IOException("The requested path is not a folder.");
        ensureOpen();
        return current;
    }

    private Document findExactChild(String parentId, String name) throws IOException {
        ensureOpen();
        Document child = tree.findChild(parentId, name);
        ensureOpen();
        if (child != null) {
            if (!name.equals(child.name)) throw new IOException("The document provider returned a different name.");
            validId(child.id);
        }
        return child;
    }

    private List<Document> children(String parentId) throws IOException {
        ensureOpen();
        List<Document> listed = validatedChildren(tree.children(parentId));
        ensureOpen();
        return listed;
    }

    private static List<Document> validatedChildren(List<Document> listed) throws IOException {
        if (listed == null || listed.size() > MAX_LIST_ENTRIES) throw new IOException("The local folder contains too many entries or could not be listed.");
        List<Document> copy = new ArrayList<>(listed.size());
        Set<String> names = new HashSet<>();
        Set<String> ids = new HashSet<>();
        for (Document child : listed) {
            if (child == null || child.name == null || child.id == null || child.directory && child.name.isEmpty()) {
                throw new IOException("The document provider returned an invalid child.");
            }
            validateBasenameFromProvider(child.name);
            validId(child.id);
            if (!names.add(child.name) || !ids.add(child.id)) throw new IOException("The document provider returned duplicate names or document IDs.");
            copy.add(child);
        }
        return copy;
    }

    private byte[] readBounded(String id, int maxBytes) throws IOException {
        ensureOpen();
        InputStream stream = tree.read(id);
        if (stream == null) throw new IOException("The document provider returned no file stream.");
        WipingOutput output = new WipingOutput(Math.min(maxBytes, 8192));
        byte[] buffer = new byte[8192];
        try (InputStream input = stream) {
            ensureOpen();
            int count;
            while ((count = input.read(buffer)) != -1) {
                ensureOpen();
                if (count > maxBytes - output.size()) throw new IOException("The encrypted file exceeds the memory limit.");
                output.write(buffer, 0, count);
            }
            ensureOpen();
            return output.copyBytes();
        } catch (IOException | RuntimeException e) {
            output.wipe();
            throw e;
        } finally {
            Arrays.fill(buffer, (byte) 0);
            output.wipe();
        }
    }

    private String digest(String id) throws IOException {
        return digest(id, MAX_CIPHERTEXT_BYTES, false);
    }

    private String digest(String id, long maxBytes, boolean requireExactSize) throws IOException {
        return digest(id, maxBytes, requireExactSize, false);
    }

    private String digest(String id, long maxBytes, boolean requireExactSize, boolean interruptible) throws IOException {
        ensureOpen();
        if (interruptible) ensureNotInterrupted();
        MessageDigest digest = sha256();
        InputStream stream = tree.read(id);
        if (stream == null) throw new IOException("The document provider returned no file stream.");
        byte[] buffer = new byte[8192];
        long total = 0;
        try (InputStream input = stream) {
            ensureOpen();
            int count;
            while (true) {
                if (interruptible) ensureNotInterrupted();
                count = input.read(buffer);
                if (count == -1) break;
                ensureOpen();
                if (interruptible) ensureNotInterrupted();
                if (count > maxBytes - total) throw new IOException("The encrypted file exceeds the supported size limit.");
                if (count > 0) {
                    digest.update(buffer, 0, count);
                    total += count;
                }
            }
            ensureOpen();
            if (interruptible) ensureNotInterrupted();
            if (requireExactSize && total != maxBytes) throw new IOException("The staged encrypted file has an unexpected size.");
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
        } finally {
            Arrays.fill(buffer, (byte) 0);
        }
    }

    private static String digest(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(sha256().digest(bytes));
    }

    private String safeDigest(String id, Throwable failure) {
        try { return etagForDigest(digest(id)); }
        catch (IOException | RuntimeException e) { failure.addSuppressed(e); return null; }
    }

    private String safeDigestBounded(String id, Throwable failure, long maxBytes) {
        try { return etagForDigest(digest(id, maxBytes, false)); }
        catch (IOException | RuntimeException e) { failure.addSuppressed(e); return null; }
    }

    private String safeDigest(String id, Throwable failure, long exactSize) {
        try { return etagForDigest(digest(id, exactSize, true)); }
        catch (IOException | RuntimeException e) { failure.addSuppressed(e); return null; }
    }

    private Document findPublishedCipher(String parentId, String name, String expectedEtag, RenameFailure failure) {
        Document candidate = failure.actual;
        try {
            if (candidate == null || !name.equals(candidate.name)) candidate = findByName(children(parentId), name);
            if (candidate != null && !candidate.directory && name.equals(candidate.name)
                    && expectedEtag.equals(safeDigest(candidate.id, failure))) return candidate;
        } catch (IOException | RuntimeException lookupFailure) {
            failure.addSuppressed(lookupFailure);
        }
        return null;
    }

    private Document findPublishedCipher(String parentId, String name, String expectedEtag, RenameFailure failure, long exactSize) {
        Document candidate = failure.actual;
        try {
            if (candidate == null || !name.equals(candidate.name)) candidate = findByName(children(parentId), name);
            if (candidate != null && !candidate.directory && name.equals(candidate.name)
                    && expectedEtag.equals(safeDigest(candidate.id, failure, exactSize))) return candidate;
        } catch (IOException | RuntimeException lookupFailure) {
            failure.addSuppressed(lookupFailure);
        }
        return null;
    }

    private static Document findByName(List<Document> documents, String name) throws IOException {
        Document found = null;
        for (Document document : documents) {
            if (document == null) throw new IOException("The document provider returned an invalid child.");
            if (name.equals(document.name)) {
                if (found != null) throw new IOException("The document provider returned a duplicate name.");
                found = document;
            }
        }
        return found;
    }

    private void ensureOpen() throws IOException {
        if (closed) throw new IOException("Local storage is closed.");
    }

    private static void ensureNotInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Local storage stream was cancelled.");
    }

    private static void validatePath(String path, boolean allowRoot) {
        if (path == null || (!allowRoot && path.isEmpty()) || path.startsWith("/") || path.endsWith("/")
                || path.indexOf('\\') >= 0) throw new IllegalArgumentException("Invalid relative storage path.");
        if (!path.isEmpty()) for (String segment : path.split("/", -1)) validateBasename(segment);
    }

    private static void validateBasename(String name) {
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || utf8Length(name) > MAX_BASENAME_BYTES) {
            throw new IllegalArgumentException("Invalid storage filename.");
        }
        for (int i = 0; i < name.length(); i++) if (Character.isISOControl(name.charAt(i))) throw new IllegalArgumentException("Invalid storage filename.");
    }

    private static void validateBasenameFromProvider(String name) throws IOException {
        try { validateBasename(name); }
        catch (IllegalArgumentException e) { throw new IOException("The document provider returned an unsafe filename.", e); }
    }

    private static String validId(String id) throws IOException {
        if (!validIdForIo(id)) throw new IOException("The document provider returned an invalid document ID.");
        return id;
    }

    private static boolean validIdForIo(String id) {
        if (id == null || id.isEmpty()) return false;
        for (int i = 0; i < id.length(); i++) if (Character.isISOControl(id.charAt(i))) return false;
        return true;
    }

    private static String parentPath(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? "" : path.substring(0, slash);
    }
    private static String basename(String path) { return path.substring(path.lastIndexOf('/') + 1); }

    private static int utf8Length(String value) { return value.getBytes(StandardCharsets.UTF_8).length; }

    private static String etag(byte[] bytes) { return etagForDigest(Base64.getUrlEncoder().withoutPadding().encodeToString(sha256().digest(bytes))); }
    private static String etagForDigest(String digest) { return "\"sha256-" + digest + "\""; }
    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException("SHA-256 is unavailable.", e); }
    }

    private static void requireExpectedEtag(String etag) throws IOException {
        if (etag == null || !ETAG.matcher(etag).matches()) throw new IOException("A local ciphertext SHA-256 ETag is required for overwrite.");
    }

    private static IOException versionConflict() { return new IOException("The encrypted file changed. Reload it before saving."); }

    @FunctionalInterface
    private interface StageWriter {
        String write(Document stage) throws IOException;
    }

    private static final class WipingOutput extends ByteArrayOutputStream {
        WipingOutput(int capacity) { super(Math.max(0, capacity)); }
        byte[] copyBytes() { return Arrays.copyOf(buf, count); }
        void wipe() { Arrays.fill(buf, (byte) 0); reset(); }
    }

    /** Bounded adapter that hashes bytes as a provider consumes them and validates exact EOF. */
    private final class DigestingChannel implements ReadableByteChannel {
        private final ReadableByteChannel source;
        private final long expectedSize;
        private final byte[] buffer = new byte[8192];
        private final MessageDigest digest = sha256();
        private long total;
        private int zeroReads;
        private boolean eof;
        private boolean closed;

        DigestingChannel(ReadableByteChannel source, long expectedSize) {
            this.source = source;
            this.expectedSize = expectedSize;
        }

        @Override public int read(ByteBuffer destination) throws IOException {
            ensureOpen();
            ensureNotInterrupted();
            if (closed) throw new IOException("Stream is closed.");
            if (!destination.hasRemaining()) return 0;
            if (eof) return -1;
            ByteBuffer scratch = ByteBuffer.wrap(buffer);
            scratch.clear();
            if (total == expectedSize) {
                scratch.limit(1);
                int count = source.read(scratch);
                if (count < 0) {
                    eof = true;
                    zeroReads = 0;
                    return -1;
                }
                ensureOpen();
                ensureNotInterrupted();
                if (count == 0) {
                    if (++zeroReads > 64) throw new IOException("Ciphertext stream made no progress.");
                    return 0;
                }
                throw new IOException("Ciphertext stream exceeded its declared size.");
            }
            int allowed = (int) Math.min((long) Math.min(destination.remaining(), buffer.length), expectedSize - total);
            scratch.limit(allowed);
            int count = source.read(scratch);
            if (count < 0) {
                eof = true;
                zeroReads = 0;
                return -1;
            }
            ensureOpen();
            ensureNotInterrupted();
            if (count == 0) {
                if (++zeroReads > 64) throw new IOException("Ciphertext stream made no progress.");
                return 0;
            }
            zeroReads = 0;
            digest.update(buffer, 0, count);
            destination.put(buffer, 0, count);
            total += count;
            ensureOpen();
            return count;
        }

        void requireComplete() throws IOException {
            if (closed || total != expectedSize || !eof) throw new IOException("Ciphertext stream was not consumed exactly.");
        }

        String digest() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest());
        }

        @Override public boolean isOpen() { return !closed; }

        @Override public void close() {
            if (closed) return;
            closed = true;
            Arrays.fill(buffer, (byte) 0);
        }
    }

    private static final class RenameFailure extends IOException {
        final Document actual;
        final boolean reportedByRename;
        RenameFailure(String message, Document actual, Throwable cause) {
            this(message, actual, cause, false);
        }
        RenameFailure(String message, Document actual, Throwable cause, boolean reportedByRename) {
            super(message, cause);
            this.actual = actual;
            this.reportedByRename = reportedByRename;
        }
    }

    private static final class EntryFingerprint {
        final boolean physicalDirectory;
        final boolean logicalDirectory;
        final String payloadDigest;
        final byte[] nameMapping;
        final boolean hasRecovery;

        EntryFingerprint(boolean physicalDirectory, boolean logicalDirectory, String payloadDigest,
                byte[] nameMapping, boolean hasRecovery) {
            this.physicalDirectory = physicalDirectory;
            this.logicalDirectory = logicalDirectory;
            this.payloadDigest = payloadDigest;
            this.nameMapping = nameMapping;
            this.hasRecovery = hasRecovery;
        }

        boolean samePayload(EntryFingerprint other) {
            return logicalDirectory == other.logicalDirectory && payloadDigest.equals(other.payloadDigest);
        }

        void wipe() {
            if (nameMapping != null) Arrays.fill(nameMapping, (byte) 0);
        }
    }
}
