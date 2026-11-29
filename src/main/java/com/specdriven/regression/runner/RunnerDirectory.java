package com.specdriven.regression.runner;

import com.sun.jna.Platform;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;

/** Confined runner I/O. The Java provider uses the controller-owned path for mkdir and link count. */
interface RunnerDirectory extends Closeable {
    byte[] read(Path name, long maximum, String ref) throws IOException;
    void writeNew(Path name, byte[] bytes) throws IOException;
    void mkdir(Path name) throws IOException;
    RunnerDirectory child(Path name) throws IOException;
    void removeDirectory(Path name) throws IOException;
    void force() throws IOException;
    void forceFile(Path name) throws IOException;
    void deleteFile(Path name) throws IOException;

    static RunnerDirectory open(Path path) throws IOException {
        Path absolute = path.toAbsolutePath();
        RunnerFiles.require(absolute.normalize().equals(absolute), "unnormalized_root");
        if (Platform.isMac() && absolute.getFileSystem() == FileSystems.getDefault()) {
            try {
                return MacRunnerDirectory.open(absolute);
            } catch (LinkageError unavailable) {
                throw new IOException("secure_directory_operations_unavailable", unavailable);
            }
        }
        DirectoryStream<Path> opened = Files.newDirectoryStream(absolute.getRoot());
        if (!(opened instanceof SecureDirectoryStream<Path> directory)) {
            opened.close();
            throw new IllegalArgumentException("secure_directory_operations_unavailable");
        }
        try {
            for (Path part : absolute) {
                SecureDirectoryStream<Path> next = directory.newDirectoryStream(part, LinkOption.NOFOLLOW_LINKS);
                directory.close();
                directory = next;
            }
            return new Nio(absolute, directory);
        } catch (IOException | RuntimeException e) {
            directory.close();
            throw e;
        }
    }

    static void checkRegular(BasicFileAttributes attrs, long maximum, String ref) {
        RunnerFiles.require(attrs.isRegularFile() && !attrs.isSymbolicLink() && attrs.fileKey() != null
                && attrs.size() <= maximum, "unsafe_or_oversized_file: " + ref);
    }

    static void checkUnchanged(BasicFileAttributes before, BasicFileAttributes after, int count, String ref) {
        RunnerFiles.require(before.fileKey().equals(after.fileKey()) && before.size() == after.size()
                && before.lastModifiedTime().equals(after.lastModifiedTime()) && count == before.size(),
                "file_changed_during_read: " + ref);
    }

    static byte[] readBounded(SeekableByteChannel channel, long maximum, String ref) throws IOException {
        var out = new ByteArrayOutputStream();
        ByteBuffer buffer = ByteBuffer.allocate(8192);
        int n;
        while ((n = channel.read(buffer)) >= 0) {
            RunnerFiles.require((long) out.size() + n <= maximum, "stream_byte_limit: " + ref);
            out.write(buffer.array(), 0, n);
            buffer.clear();
        }
        return out.toByteArray();
    }

    record Nio(Path path, SecureDirectoryStream<Path> directory) implements RunnerDirectory {
        public byte[] read(Path name, long maximum, String ref) throws IOException {
            var view = directory.getFileAttributeView(name, BasicFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            var before = view.readAttributes();
            checkRegular(before, maximum, ref);
            var links = (Number) Files.getAttribute(path.resolve(name), "unix:nlink", LinkOption.NOFOLLOW_LINKS);
            RunnerFiles.require(links.longValue() == 1, "hardlink_forbidden: " + ref);
            try (var channel = directory.newByteChannel(name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                byte[] result = readBounded(channel, maximum, ref);
                checkUnchanged(before, view.readAttributes(), result.length, ref);
                return result;
            }
        }
        public void writeNew(Path name, byte[] bytes) throws IOException {
            try (var channel = directory.newByteChannel(name,
                    Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
            }
        }
        public void mkdir(Path name) throws IOException {
            Files.createDirectory(path.resolve(name), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        }
        public RunnerDirectory child(Path name) throws IOException {
            return new Nio(path.resolve(name), directory.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS));
        }
        public void removeDirectory(Path name) throws IOException { directory.deleteDirectory(name); }
        public void force() throws IOException { forceFile(Path.of(".")); }
        public void forceFile(Path name) throws IOException {
            try (var channel = directory.newByteChannel(name, Set.of(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS))) {
                RunnerFiles.require(channel instanceof FileChannel, "durable_file_channel_unavailable");
                ((FileChannel) channel).force(true);
            }
        }
        public void deleteFile(Path name) throws IOException { directory.deleteFile(name); }
        public void close() throws IOException { directory.close(); }
    }
}
