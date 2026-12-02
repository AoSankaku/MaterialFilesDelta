package me.zhanghai.android.files.cryptomator;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;

import org.deltavault.core.LocalStore;
import org.deltavault.core.RemoteStore;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import me.zhanghai.android.files.provider.common.ByteString;
import me.zhanghai.android.files.provider.linux.syscall.StructDirent;
import me.zhanghai.android.files.provider.linux.syscall.Syscall;
import me.zhanghai.android.files.provider.linux.syscall.SyscallException;

/** A local, descriptor-anchored view of one directory subtree. */
final class LocalDocumentTree implements LocalStore.DocumentTree {
    /** Previously anchored filesystem identities no longer describe the observed tree. */
    static final class IdentityChangedException extends IOException {
        private IdentityChangedException(String message) { super(message); }
        private IdentityChangedException(String message, IOException cause) { super(message, cause); }
    }

    private static final long MAX_FILE_SIZE = 1L << 40;
    private static final int MAX_CHILDREN = 10_000;
    private static final int MAX_DIRECTORY_DEPTH = 256;
    private static final int STREAM_BUFFER_BYTES = 64 * 1024;
    private static final int MODE_FILE = 0600;
    private static final int MODE_DIRECTORY = 0700;
    // Android's OsConstants omits Linux O_DIRECTORY, whose value varies by ABI.
    private static final int O_DIRECTORY = Syscall.INSTANCE.directoryFlag();
    // O_PATH lets us traverse search-only ancestor directories without requiring read access.
    private static final int O_PATH = 010000000;
    private static final int AT_REMOVEDIR = 0x200;
    private static final int AT_SYMLINK_NOFOLLOW = 0x100;

    private final FileDescriptor rootFd;
    private final String root;
    private final boolean writableRoot;
    private final Object gate = new Object();
    private final Map<String, Node> nodes = new HashMap<>();
    private final Map<Identity, Node> nodesByIdentity = new HashMap<>();
    private final Map<String, String> identitiesByPath = new HashMap<>();
    private final Set<Closeable> resources = new HashSet<>();
    private long nextGeneration = 1;
    private volatile boolean closed;

    LocalDocumentTree(String absoluteRootPath) throws IOException {
        this(absoluteRootPath, true);
    }

    LocalDocumentTree(String absoluteRootPath, boolean writableRoot) throws IOException {
        FileDescriptor fd = openAbsoluteDirectory(absoluteRootPath);
        try {
            android.system.StructStat stat = Os.fstat(fd);
            requireDirectory(stat);
            this.rootFd = fd;
            this.root = id(stat.st_dev, stat.st_ino);
            this.writableRoot = writableRoot;
            Node rootNode = new Node(root, "", null, true, stat.st_dev, stat.st_ino);
            nodes.put(root, rootNode);
            nodesByIdentity.put(new Identity(stat.st_dev, stat.st_ino), rootNode);
        } catch (ErrnoException | IOException e) {
            closeQuietly(fd);
            throw io("Unable to anchor the selected folder", e);
        }
    }

    private LocalDocumentTree(FileDescriptor rootFd, String rootId, boolean writableRoot,
                              long device, long inode) {
        this.rootFd = rootFd;
        this.root = rootId;
        this.writableRoot = writableRoot;
        Node rootNode = new Node(root, "", null, true, device, inode);
        nodes.put(root, rootNode);
        nodesByIdentity.put(new Identity(device, inode), rootNode);
    }

    @Override public String rootId() { return root; }

    /** Opens a previously enumerated directory as an independent subtree. */
    LocalDocumentTree scope(String knownDocumentId, boolean writable) throws IOException {
        ensureOpen();
        if (writable && !writableRoot) throw new IOException("A read-only folder cannot create a writable scope.");
        Node node = node(knownDocumentId);
        if (!node.directory) throw new IOException("A folder scope requires a directory.");
        FileDescriptor fd = openDirectory(node.id);
        try {
            Stat stat = checkedFstat(fd, node, true);
            return new LocalDocumentTree(fd, node.id, writable, stat.device, stat.inode);
        } catch (IOException e) {
            closeQuietly(fd);
            throw e;
        }
    }

    @Override public List<LocalStore.Document> children(String id) throws IOException {
        ensureOpen();
        Node parent = node(id);
        if (!parent.directory) throw new IOException("The requested parent is not a folder.");
        FileDescriptor parentFd = openDirectory(id);
        try {
            List<LocalStore.Document> result = enumerate(parent, parentFd);
            ensureOpen();
            return result;
        } finally { closeQuietly(parentFd); }
    }

    @Override public LocalStore.Document findChild(String parentId, String name) throws IOException {
        validateName(name);
        Node parent = node(parentId);
        if (!parent.directory) throw new IOException("The requested parent is not a folder.");
        FileDescriptor parentFd = openDirectory(parentId);
        try {
            me.zhanghai.android.files.provider.linux.syscall.StructStat stat;
            try {
                stat = statAt(parentFd, name);
            } catch (IOException e) {
                if (entryIsAbsent(e)) {
                    checkIo();
                    throwIfObservedRegularChildMissing(parentId, name, null, e);
                    return null;
                }
                throw e;
            }
            // A stat on case-folded storage can succeed for a differently spelled entry.
            // Check the directory name bytes without statting its unrelated siblings.
            if (!hasExactName(parentFd, name)) {
                throwIfObservedRegularChildMissing(parentId, name, null,
                        new IOException("The exact local entry name was not found."));
                return null;
            }
            Node child = register(parent, name, stat);
            return child.document(stat);
        } finally { closeQuietly(parentFd); }
    }

    private boolean hasExactName(FileDescriptor parentFd, String name) throws IOException {
        ByteString expected = byteName(name);
        long directory = 0;
        try {
            directory = Syscall.INSTANCE.opendirAt(parentFd);
            int count = 0;
            while (true) {
                checkIo();
                StructDirent dirent = Syscall.INSTANCE.readdir(directory);
                if (dirent == null) return false;
                if (++count > MAX_CHILDREN + 2) throw new IOException("The local folder contains too many entries.");
                if (expected.equals(dirent.getD_name())) return true;
            }
        } catch (SyscallException e) {
            throw io("Unable to find the exact local entry name", e);
        } finally {
            if (directory != 0) try { Syscall.INSTANCE.closedir(directory); } catch (SyscallException ignored) { }
        }
    }

    @Override public InputStream read(String id) throws IOException {
        OpenFile file = openFile(id, false);
        LocalInputStream input = new LocalInputStream(file);
        track(input);
        return input;
    }

    @Override public RemoteStore.Reader openReader(String id) throws IOException {
        OpenFile file = openFile(id, false);
        LocalReader reader = new LocalReader(file);
        track(reader);
        return reader;
    }

    @Override public void write(String id, byte[] ciphertext) throws IOException {
        if (ciphertext == null) throw new IllegalArgumentException("ciphertext is required.");
        try (ReadableByteChannel channel = Channels.newChannel(new ByteArrayInputStream(ciphertext))) {
            write(id, channel, ciphertext.length);
        }
    }

    @Override public void write(String id, ReadableByteChannel ciphertext, long expectedSize) throws IOException {
        write(id, ciphertext, expectedSize, null);
    }

    @Override public void write(String id, ReadableByteChannel ciphertext, long expectedSize, Long lastModifiedMillis)
            throws IOException {
        requireWritable();
        if (ciphertext == null || expectedSize < 0 || expectedSize > MAX_FILE_SIZE) {
            throw new IOException("Invalid or oversized ciphertext stream.");
        }
        OpenFile file = openFile(id, true);
        Writer writer = new Writer(file);
        track(writer);
        byte[] bytes = new byte[(int) Math.min(Math.max(1, expectedSize), STREAM_BUFFER_BYTES)];
        try {
            ensureNameStillMatches(file);
            Os.ftruncate(file.fd, 0);
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            long written = 0;
            int zeroReads = 0;
            while (true) {
                checkIo();
                buffer.clear();
                int count = ciphertext.read(buffer);
                checkIo();
                if (count < 0) break;
                if (count == 0) {
                    if (++zeroReads > 64) throw new IOException("Ciphertext stream made no progress.");
                    continue;
                }
                zeroReads = 0;
                if (count > expectedSize - written) throw new IOException("Ciphertext exceeds its declared size.");
                int offset = 0;
                while (offset < count) {
                    checkIo();
                    ensureFileIdentity(file, false);
                    int amount = Os.write(file.fd, bytes, offset, count - offset);
                    if (amount <= 0) throw new IOException("Ciphertext write made no progress.");
                    offset += amount;
                }
                written += count;
                Arrays.fill(bytes, 0, count, (byte) 0);
            }
            if (written != expectedSize) throw new IOException("Ciphertext stream is truncated.");
            ensureFileIdentity(file, false);
            if (Os.fstat(file.fd).st_size != expectedSize) throw new IOException("Ciphertext write has an unexpected length.");
            if (lastModifiedMillis != null) {
                synchronized (writer) {
                    checkIo();
                    try {
                        Syscall.INSTANCE.setLastModifiedMillis(file.fd, lastModifiedMillis);
                    } catch (SyscallException e) {
                        int errno = e.getErrno();
                        // Timestamp support varies by filesystem even when writing file data is allowed.
                        if (errno != OsConstants.EOPNOTSUPP && errno != OsConstants.ENOSYS &&
                                errno != OsConstants.EPERM && errno != OsConstants.EACCES &&
                                errno != OsConstants.EOVERFLOW) throw e;
                    }
                }
            }
        } catch (ErrnoException | SyscallException e) {
            throw io("Unable to write the local file", e);
        } finally {
            Arrays.fill(bytes, (byte) 0);
            writer.close();
            untrack(writer);
        }
    }

    @Override public boolean supportsLastModifiedTime() { return true; }

    @Override public LocalStore.Document create(String parentId, String name, boolean directory) throws IOException {
        requireWritable();
        validateName(name);
        Node parent = node(parentId);
        if (!parent.directory) throw new IOException("The requested parent is not a folder.");
        requireUnseenPath(parentId, name);
        FileDescriptor parentFd = openDirectory(parentId);
        FileDescriptor createdFd = null;
        try {
            checkIo();
            if (directory) {
                Syscall.INSTANCE.mkdirAt(parentFd, byteName(name), MODE_DIRECTORY);
            }
            createdFd = Syscall.INSTANCE.openAt(parentFd, byteName(name),
                    (directory ? OsConstants.O_RDONLY | O_DIRECTORY :
                            OsConstants.O_WRONLY | OsConstants.O_CREAT | OsConstants.O_EXCL) |
                            OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                    MODE_FILE);
            android.system.StructStat opened = Os.fstat(createdFd);
            if (directory) requireDirectory(opened);
            else requireRegular(opened.st_mode, opened.st_nlink, opened.st_size);
            // Record the new entry before observing cancellation so callers can roll it back.
            me.zhanghai.android.files.provider.linux.syscall.StructStat stat = inspectAt(parentFd, name);
            if (opened.st_dev != stat.getSt_dev() || opened.st_ino != stat.getSt_ino()) {
                throw new IdentityChangedException("The created local entry was replaced before it could be recorded.");
            }
            Node child = register(parent, name, stat);
            if (child.directory != directory) throw new IOException("Created entry has an unexpected type.");
            return child.document();
        } catch (ErrnoException e) {
            throw io("Unable to inspect the created local entry", e);
        } catch (SyscallException e) {
            throw io("Unable to create the local entry", e);
        } finally { closeQuietly(createdFd); closeQuietly(parentFd); }
    }

    @Override public LocalStore.Document rename(String id, String newName) throws IOException {
        requireWritable();
        validateName(newName);
        Node source = node(id);
        if (source.id.equals(root)) throw new IOException("The selected folder cannot be renamed.");
        FileDescriptor parentFd = openDirectory(source.parentId);
        try {
            verifyAt(parentFd, source);
            if (newName.equals(source.name)) return source.document();
            synchronized (gate) {
                ensureOpen();
                String oldKey = pathKey(source.parentId, source.name);
                String newKey = pathKey(source.parentId, newName);
                String oldIdentity = identitiesByPath.get(oldKey);
                if (oldIdentity != null && !oldIdentity.equals(source.id)) {
                    throw new IdentityChangedException("The local entry identity changed before its rename was recorded.");
                }
                if (identitiesByPath.containsKey(newKey)) {
                    throw new IOException("The destination name has a previously observed local identity.");
                }
                checkIo();
                Syscall.INSTANCE.renameAtNoReplace(parentFd, byteName(source.name), parentFd, byteName(newName));
                identitiesByPath.remove(oldKey);
                identitiesByPath.put(newKey, source.id);
                source.name = newName;
            }
            return source.document();
        } catch (SyscallException e) {
            throw io("Unable to rename the local entry", e);
        } finally { closeQuietly(parentFd); }
    }

    @Override public void delete(String id) throws IOException {
        requireWritable();
        Node target = node(id);
        if (target.id.equals(root)) throw new IOException("The selected folder cannot be deleted.");
        FileDescriptor parentFd = openDirectory(target.parentId);
        try {
            deleteEntry(target, parentFd);
        } finally { closeQuietly(parentFd); }
    }

    /** Deletes a directory only when it is empty; never recursively removes unowned children. */
    void deleteEmptyDirectory(String id) throws IOException {
        requireWritable();
        Node target = node(id);
        if (target.id.equals(root) || !target.directory) {
            throw new IOException("The requested entry is not a deletable folder.");
        }
        FileDescriptor parentFd = openDirectory(target.parentId);
        try {
            verifyAt(parentFd, target);
            FileDescriptor directoryFd = openChildDirectory(parentFd, target);
            try {
                if (!enumerateNodes(target, directoryFd).isEmpty()) {
                    throw new IOException("The folder contains entries that this operation did not create.");
                }
                verifyAt(parentFd, target);
                checkIo();
                try {
                    Syscall.INSTANCE.unlinkAt(parentFd, byteName(target.name), AT_REMOVEDIR);
                    forget(target);
                } catch (SyscallException e) {
                    throw io("Unable to delete the empty local folder", e);
                }
            } finally { closeQuietly(directoryFd); }
        } finally { closeQuietly(parentFd); }
    }

    private void deleteEntry(Node entry, FileDescriptor parentFd) throws IOException {
        deleteEntry(entry, parentFd, 0);
    }

    private void deleteEntry(Node entry, FileDescriptor parentFd, int depth) throws IOException {
        if (depth > MAX_DIRECTORY_DEPTH) throw new IOException("The local folder tree is nested too deeply to delete safely.");
        checkIo();
        verifyAt(parentFd, entry);
        if (entry.directory) {
            FileDescriptor directoryFd = openChildDirectory(parentFd, entry);
            try {
                // Register identities while walking so bind-mounted/repeated directories fail
                // conservatively instead of turning recursive cleanup into an alias traversal.
                for (EnumeratedNode child : enumerateNodes(entry, directoryFd)) {
                    deleteEntry(child.node, directoryFd, depth + 1);
                }
                verifyAt(parentFd, entry);
                checkIo();
                Syscall.INSTANCE.unlinkAt(parentFd, byteName(entry.name), AT_REMOVEDIR);
                forget(entry);
            } catch (SyscallException e) {
                throw io("Unable to delete the local folder", e);
            } finally { closeQuietly(directoryFd); }
        } else {
            synchronized (gate) {
                verifyAt(parentFd, entry);
                checkIo();
                try { Syscall.INSTANCE.unlinkAt(parentFd, byteName(entry.name), 0); }
                catch (SyscallException e) { throw io("Unable to delete the local file", e); }
                forget(entry);
            }
        }
    }

    private List<LocalStore.Document> enumerate(Node parent, FileDescriptor parentFd) throws IOException {
        List<EnumeratedNode> nodes = enumerateNodes(parent, parentFd);
        List<LocalStore.Document> documents = new ArrayList<>(nodes.size());
        for (EnumeratedNode node : nodes) documents.add(node.document);
        return documents;
    }

    private List<EnumeratedNode> enumerateNodes(Node parent, FileDescriptor parentFd) throws IOException {
        checkIo();
        long directory = 0;
        List<EnumeratedNode> result = new ArrayList<>();
        Set<String> names = new HashSet<>();
        try {
            directory = Syscall.INSTANCE.opendirAt(parentFd);
            while (true) {
                checkIo();
                StructDirent dirent = Syscall.INSTANCE.readdir(directory);
                if (dirent == null) break;
                String name = decodeName(dirent.getD_name());
                if (".".equals(name) || "..".equals(name)) continue;
                validateName(name);
                if (!names.add(name)) throw new IOException("The local folder returned a duplicate name.");
                if (result.size() >= MAX_CHILDREN) throw new IOException("The local folder contains too many entries.");
                me.zhanghai.android.files.provider.linux.syscall.StructStat stat = statAt(parentFd, name);
                Node child = register(parent, name, stat);
                result.add(new EnumeratedNode(child, child.document(stat)));
            }
            return result;
        } catch (SyscallException e) {
            throw io("Unable to list the local folder", e);
        } finally {
            if (directory != 0) try { Syscall.INSTANCE.closedir(directory); } catch (SyscallException ignored) { }
        }
    }

    private Node register(Node parent, String name,
                          me.zhanghai.android.files.provider.linux.syscall.StructStat stat) throws IOException {
        boolean directory = OsConstants.S_ISDIR(stat.getSt_mode());
        String pathKey = pathKey(parent.id, name);
        synchronized (gate) {
            ensureOpen();
            String pathIdentity = identitiesByPath.get(pathKey);
            Identity physicalIdentity = new Identity(stat.getSt_dev(), stat.getSt_ino());
            Node existing = nodesByIdentity.get(physicalIdentity);
            if (pathIdentity != null && (existing == null || !pathIdentity.equals(existing.id))) {
                throw new IdentityChangedException("A local entry was replaced after it was enumerated.");
            }
            validateStat(stat, directory);
            if (existing != null) {
                if (existing.directory != directory || existing.device != stat.getSt_dev() || existing.inode != stat.getSt_ino()
                        || existing.parentId == null || !existing.parentId.equals(parent.id)
                        || !existing.name.equals(name)) {
                    throw new IdentityChangedException("The same local identity appeared at inconsistent locations.");
                }
                return existing;
            }
            if (nextGeneration <= 0) throw new IOException("Local document identity generations are exhausted.");
            String childId = generatedId(stat.getSt_dev(), stat.getSt_ino(), nextGeneration++);
            if (nodes.containsKey(childId)) throw new IOException("A local document identity generation was reused.");
            Node child = new Node(childId, name, parent.id, directory, stat.getSt_dev(), stat.getSt_ino());
            nodes.put(childId, child);
            nodesByIdentity.put(physicalIdentity, child);
            identitiesByPath.put(pathKey, childId);
            return child;
        }
    }

    private void requireUnseenPath(String parentId, String name) throws IOException {
        synchronized (gate) {
            ensureOpen();
            if (identitiesByPath.containsKey(pathKey(parentId, name))) {
                throw new IOException("This name has a previously observed local identity.");
            }
        }
    }

    private void forget(Node node) {
        synchronized (gate) {
            String key = pathKey(node.parentId, node.name);
            if (node.id.equals(identitiesByPath.get(key))) identitiesByPath.remove(key);
            if (nodes.get(node.id) == node) nodes.remove(node.id);
            Identity physicalIdentity = new Identity(node.device, node.inode);
            if (nodesByIdentity.get(physicalIdentity) == node) nodesByIdentity.remove(physicalIdentity);
        }
    }

    private static String pathKey(String parentId, String name) { return parentId + '\0' + name; }

    private Node node(String id) throws IOException {
        synchronized (gate) {
            ensureOpen();
            Node node = nodes.get(id);
            if (node == null) throw new IOException("Unknown local document identity.");
            return node;
        }
    }

    private FileDescriptor openDirectory(String id) throws IOException {
        return openDirectory(id, 0);
    }

    private FileDescriptor openDirectory(String id, int depth) throws IOException {
        if (depth > MAX_DIRECTORY_DEPTH) throw new IOException("The local folder tree is nested too deeply to open safely.");
        Node directory = node(id);
        if (!directory.directory) throw new IOException("The requested entry is not a folder.");
        if (directory.id.equals(root)) {
            try {
                FileDescriptor fd = Os.dup(rootFd);
                try { checkedFstat(fd, directory, true); return fd; }
                catch (IOException e) { closeQuietly(fd); throw e; }
            } catch (ErrnoException e) { throw io("Unable to duplicate the selected folder", e); }
        }
        Node parent = node(directory.parentId);
        FileDescriptor parentFd = openDirectory(parent.id, depth + 1);
        try { return openChildDirectory(parentFd, directory); }
        finally { closeQuietly(parentFd); }
    }

    private FileDescriptor openChildDirectory(FileDescriptor parentFd, Node child) throws IOException {
        try {
            verifyAt(parentFd, child);
            FileDescriptor fd = Syscall.INSTANCE.openAt(parentFd, byteName(child.name),
                    OsConstants.O_RDONLY | O_DIRECTORY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC,
                    0);
            try { checkedFstat(fd, child, true); return fd; }
            catch (IOException e) { closeQuietly(fd); throw e; }
        } catch (SyscallException e) { throw io("Unable to open the local folder", e); }
    }

    private OpenFile openFile(String id, boolean writable) throws IOException {
        ensureOpen();
        Node file = node(id);
        if (file.directory) throw new IOException("A folder cannot be opened as a regular file.");
        if (writable) requireWritable();
        Node parent = node(file.parentId);
        FileDescriptor parentFd = openDirectory(parent.id);
        FileDescriptor fd = null;
        try {
            verifyAt(parentFd, file);
            int flags = (writable ? OsConstants.O_WRONLY : OsConstants.O_RDONLY) |
                    OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK;
            fd = Syscall.INSTANCE.openAt(parentFd, byteName(file.name), flags, 0);
            Stat stat = checkedFstat(fd, file, false);
            verifyAt(parentFd, file);
            return new OpenFile(file, parentFd, fd, stat.size);
        } catch (SyscallException e) {
            closeQuietly(fd); closeQuietly(parentFd);
            throw io("Unable to open the local file", e);
        } catch (IOException e) {
            closeQuietly(fd); closeQuietly(parentFd);
            throw e;
        }
    }

    private void verifyAt(FileDescriptor parentFd, Node node) throws IOException {
        String name = node.name;
        me.zhanghai.android.files.provider.linux.syscall.StructStat stat;
        try {
            stat = statAt(parentFd, name);
        } catch (IOException e) {
            if (entryIsAbsent(e) && !node.directory) {
                throwIfObservedRegularChildMissing(node.parentId, name, node, e);
            }
            throw e;
        }
        if (stat.getSt_dev() != node.device || stat.getSt_ino() != node.inode) {
            throw new IdentityChangedException("A local entry was replaced after it was enumerated.");
        }
        validateStat(stat, node.directory);
    }

    private static boolean entryIsAbsent(IOException error) {
        return error.getCause() instanceof SyscallException &&
                ((SyscallException) error.getCause()).getErrno() == OsConstants.ENOENT;
    }

    private void throwIfObservedRegularChildMissing(String parentId, String name, Node expected,
                                                     IOException cause) throws IdentityChangedException {
        synchronized (gate) {
            String id = identitiesByPath.get(pathKey(parentId, name));
            Node observed = nodes.get(id);
            if (observed != null && !observed.directory && (expected == null || observed == expected)) {
                throw new IdentityChangedException("A local entry disappeared after it was enumerated.", cause);
            }
        }
    }

    private me.zhanghai.android.files.provider.linux.syscall.StructStat statAt(FileDescriptor parentFd, String name)
            throws IOException {
        checkIo();
        return inspectAt(parentFd, name);
    }

    private me.zhanghai.android.files.provider.linux.syscall.StructStat inspectAt(FileDescriptor parentFd, String name)
            throws IOException {
        try {
            // Compare the no-follow pathname identity before checking its type at the caller.
            return Syscall.INSTANCE.fstatat(parentFd, byteName(name), AT_SYMLINK_NOFOLLOW);
        } catch (SyscallException e) { throw io("Unable to inspect a local entry", e); }
    }

    private Stat checkedFstat(FileDescriptor fd, Node node, boolean directory) throws IOException {
        try {
            checkIo();
            android.system.StructStat stat = Os.fstat(fd);
            if (stat.st_dev != node.device || stat.st_ino != node.inode) {
                throw new IdentityChangedException("A local entry was replaced after it was opened.");
            }
            if (!directory && stat.st_nlink == 0) {
                synchronized (gate) {
                    if (nodes.get(node.id) == node) {
                        throw new IdentityChangedException("An open local file was unlinked.");
                    }
                }
            }
            if (directory) requireDirectory(stat); else requireRegular(stat.st_mode, stat.st_nlink, stat.st_size);
            return new Stat(stat.st_dev, stat.st_ino, stat.st_size);
        } catch (ErrnoException e) { throw io("Unable to inspect the opened local entry", e); }
    }

    private void ensureFileIdentity(OpenFile file, boolean requireOriginalSize) throws IOException {
        checkIo();
        checkedFstat(file.fd, file.node, false);
        verifyAt(file.parentFd, file.node);
        if (requireOriginalSize) {
            try {
                if (Os.fstat(file.fd).st_size != file.size) throw new IOException("The local file changed while being read.");
            } catch (ErrnoException e) { throw io("Unable to recheck the local file", e); }
        }
    }

    private void ensureNameStillMatches(OpenFile file) throws IOException {
        ensureFileIdentity(file, true);
    }

    private void validateStat(me.zhanghai.android.files.provider.linux.syscall.StructStat stat,
                              boolean expectedDirectory) throws IOException {
        if (expectedDirectory) {
            if (!OsConstants.S_ISDIR(stat.getSt_mode())) throw new IOException("A local folder was replaced by another file type.");
        } else {
            requireRegular(stat.getSt_mode(), stat.getSt_nlink(), stat.getSt_size());
        }
    }

    private static void requireDirectory(android.system.StructStat stat) throws IOException {
        if (!OsConstants.S_ISDIR(stat.st_mode)) throw new IOException("The selected local folder is not a directory.");
    }

    private static void requireRegular(int mode, long links, long size) throws IOException {
        if (!OsConstants.S_ISREG(mode) || links != 1) {
            throw new IOException("Symbolic links, hard links, and special files are not supported.");
        }
        if (size < 0 || size > MAX_FILE_SIZE) throw new IOException("The local file exceeds the supported size limit.");
    }

    private void requireWritable() throws IOException {
        ensureOpen();
        if (!writableRoot) throw new IOException("This local folder scope is read-only.");
    }

    private void checkIo() throws IOException {
        ensureOpen();
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Local file operation was cancelled.");
    }

    private void ensureOpen() throws IOException {
        if (closed) throw new IOException("Local folder scope is closed.");
    }

    private void track(Closeable resource) throws IOException {
        synchronized (gate) {
            if (closed) {
                try { resource.close(); } catch (IOException ignored) { }
                throw new IOException("Local folder scope is closed.");
            }
            resources.add(resource);
        }
    }

    private void untrack(Closeable resource) { synchronized (gate) { resources.remove(resource); } }

    @Override public void close() {
        List<Closeable> owned;
        synchronized (gate) {
            if (closed) return;
            closed = true;
            owned = new ArrayList<>(resources);
            resources.clear();
            nodes.clear();
            nodesByIdentity.clear();
            identitiesByPath.clear();
        }
        for (Closeable resource : owned) try { resource.close(); } catch (IOException | RuntimeException ignored) { }
        closeQuietly(rootFd);
    }

    private final class LocalInputStream extends InputStream {
        private final OpenFile file;
        private long position;
        private volatile boolean ended;
        LocalInputStream(OpenFile file) { this.file = file; }
        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xff;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (bytes == null) throw new NullPointerException();
            if (offset < 0 || length < 0 || length > bytes.length - offset) throw new IndexOutOfBoundsException();
            if (length == 0) return 0;
            checkStream();
            if (position == file.size) return -1;
            ensureFileIdentity(file, true);
            try {
                int count = Os.read(file.fd, bytes, offset, (int) Math.min((long) length, file.size - position));
                checkStream();
                if (count <= 0) throw new IOException("The local file was truncated while being read.");
                position += count;
                return count;
            } catch (ErrnoException e) { throw io("Unable to read the local file", e); }
        }
        private void checkStream() throws IOException {
            checkIo();
            if (ended) throw new IOException("The local file stream is closed.");
        }
        @Override public synchronized void close() {
            if (ended) return;
            ended = true;
            untrack(this);
            file.close();
        }
    }

    private final class LocalReader implements RemoteStore.Reader, Closeable {
        private final OpenFile file;
        private boolean ended;
        LocalReader(OpenFile file) { this.file = file; }
        @Override public long size() { return file.size; }
        // Keep the descriptors alive across identity checks and the bounded read. Playback can
        // close this reader on another thread while a proxy descriptor callback is still running.
        @Override public synchronized void readFully(long position, byte[] destination, int offset, int length) throws IOException {
            RemoteStore.checkRange(file.size, position, destination, offset, length);
            checkReader();
            if (length == 0) {
                ensureFileIdentity(file, true);
                return;
            }
            int used = 0;
            try {
                while (used < length) {
                    checkReader();
                    ensureFileIdentity(file, true);
                    int count = Os.pread(file.fd, destination, offset + used, length - used, position + used);
                    checkReader();
                    if (count <= 0) throw new IOException("The local file was truncated while being read.");
                    used += count;
                }
                checkReader();
            } catch (ErrnoException e) { throw io("Unable to seek in the local file", e); }
        }
        private void checkReader() throws IOException {
            checkIo();
            if (ended) throw new IOException("The local reader is closed.");
        }
        @Override public synchronized void close() {
            if (ended) return;
            ended = true;
            untrack(this);
            file.close();
        }
    }

    private final class Writer implements Closeable {
        private final OpenFile file;
        private boolean ended;
        Writer(OpenFile file) { this.file = file; }
        @Override public synchronized void close() { if (!ended) { ended = true; file.close(); } }
    }

    private static final class OpenFile implements Closeable {
        final Node node;
        final FileDescriptor parentFd;
        final FileDescriptor fd;
        final long size;
        private boolean ended;
        OpenFile(Node node, FileDescriptor parentFd, FileDescriptor fd, long size) {
            this.node = node; this.parentFd = parentFd; this.fd = fd; this.size = size;
        }
        @Override public synchronized void close() {
            if (ended) return;
            ended = true;
            closeQuietly(fd);
            closeQuietly(parentFd);
        }
    }

    private static final class EnumeratedNode {
        final Node node;
        final LocalStore.Document document;
        EnumeratedNode(Node node, LocalStore.Document document) {
            this.node = node;
            this.document = document;
        }
    }

    private static final class Node {
        final String id;
        volatile String name;
        final String parentId;
        final boolean directory;
        final long device;
        final long inode;
        Node(String id, String name, String parentId, boolean directory, long device, long inode) {
            this.id = id; this.name = name; this.parentId = parentId; this.directory = directory;
            this.device = device; this.inode = inode;
        }
        LocalStore.Document document() { return new LocalStore.Document(id, name, directory); }

        LocalStore.Document document(me.zhanghai.android.files.provider.linux.syscall.StructStat stat) {
            long lastModifiedMillis = stat.getSt_mtime() * 1000 + stat.getSt_mtim().getTv_nsec() / 1_000_000;
            return new LocalStore.Document(id, name, directory, stat.getSt_size(), lastModifiedMillis);
        }
    }

    private static final class Stat {
        final long device, inode, size;
        Stat(long device, long inode, long size) { this.device = device; this.inode = inode; this.size = size; }
    }

    private static final class Identity {
        final long device;
        final long inode;
        Identity(long device, long inode) { this.device = device; this.inode = inode; }
        @Override public boolean equals(Object object) {
            if (this == object) return true;
            if (!(object instanceof Identity)) return false;
            Identity identity = (Identity) object;
            return device == identity.device && inode == identity.inode;
        }
        @Override public int hashCode() {
            int deviceHash = (int) (device ^ (device >>> 32));
            int inodeHash = (int) (inode ^ (inode >>> 32));
            return 31 * deviceHash + inodeHash;
        }
    }

    private static FileDescriptor openAbsoluteDirectory(String path) throws IOException {
        if (path == null || !path.startsWith("/") || path.indexOf('\0') >= 0) {
            throw new IOException("The selected folder path must be absolute.");
        }
        FileDescriptor current = null;
        try {
            current = Os.open("/", O_PATH | O_DIRECTORY | OsConstants.O_CLOEXEC, 0);
            String[] components = path.split("/+");
            List<String> names = new ArrayList<>();
            for (String component : components) if (!component.isEmpty()) names.add(component);
            if (names.isEmpty()) {
                FileDescriptor readableRoot = Syscall.INSTANCE.openAt(current, byteName("."),
                        OsConstants.O_RDONLY | O_DIRECTORY | OsConstants.O_CLOEXEC, 0);
                closeQuietly(current);
                return readableRoot;
            }
            for (int i = 0; i < names.size(); ++i) {
                String component = names.get(i);
                validateName(component);
                int flags = (i == names.size() - 1 ? OsConstants.O_RDONLY : O_PATH) |
                        O_DIRECTORY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC;
                FileDescriptor next = Syscall.INSTANCE.openAt(current, byteName(component),
                        flags, 0);
                closeQuietly(current);
                current = next;
            }
            return current;
        } catch (ErrnoException | SyscallException | IllegalArgumentException | IOException e) {
            closeQuietly(current);
            throw io("Unable to open the selected local folder without following links", e);
        }
    }

    private static String id(long device, long inode) {
        return Long.toString(device) + ":" + Long.toString(inode);
    }

    private static String generatedId(long device, long inode, long generation) {
        return id(device, inode) + ":g" + generation;
    }

    private static ByteString byteName(String name) throws IOException {
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(java.nio.CharBuffer.wrap(name));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            for (byte value : bytes) if (value == 0) throw new IOException("A local filename contains a null byte.");
            return ByteString.Companion.fromBytes(bytes, 0, bytes.length);
        } catch (CharacterCodingException e) { throw new IOException("A local filename is not valid UTF-8.", e); }
    }

    private static String decodeName(ByteString name) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(name.borrowBytes())).toString();
        } catch (CharacterCodingException e) { throw new IOException("A local filename is not valid UTF-8.", e); }
    }

    private static void validateName(String name) throws IOException {
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            throw new IOException("The local filename is not a safe single path component.");
        }
        ByteString encoded = byteName(name);
        if (encoded.getLength() > 255) throw new IOException("The local filename is too long.");
        for (int i = 0; i < name.length(); ++i) {
            if (Character.isISOControl(name.charAt(i))) throw new IOException("Control characters are not supported in local filenames.");
        }
    }

    private static void closeQuietly(FileDescriptor fd) {
        if (fd == null) return;
        try { Os.close(fd); } catch (ErrnoException ignored) { }
    }

    private static IOException io(String message, Exception cause) { return new IOException(message, cause); }
}
