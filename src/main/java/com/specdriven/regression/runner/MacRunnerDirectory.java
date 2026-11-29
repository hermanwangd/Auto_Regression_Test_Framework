package com.specdriven.regression.runner;

import com.specdriven.regression.io.PosixFiles;
import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;

/** Darwin's descriptor-relative operations for the default Mac filesystem on Java 17. */
final class MacRunnerDirectory implements RunnerDirectory {
    // Darwin sys/fcntl.h. O_NONBLOCK also keeps admission of a non-regular input bounded.
    private static final int READ = 0x0004 | 0x0100 | 0x01000000; // O_NONBLOCK | O_NOFOLLOW | O_CLOEXEC
    private static final int CREATE = 0x0001 | 0x0200 | 0x0800 | 0x0100 | 0x01000000; // WRONLY, CREAT, EXCL, NOFOLLOW, CLOEXEC
    private static final int O_DIRECTORY = 0x00100000;
    private static final int AT_REMOVEDIR = 0x0080;
    private static final int EINTR = 4;
    private static final int ENOENT = 2;
    private static final int EEXIST = 17;

    private interface SystemCalls extends Library {
        int openat(int directory, byte[] name, int flags, Object... mode);
        int mkdirat(int directory, byte[] name, int mode);
        int unlinkat(int directory, byte[] name, int flags);
        long write(int fd, Pointer buffer, long length);
        int fsync(int fd);
        int close(int fd);
    }

    private static final SystemCalls OS = Native.load("/usr/lib/libSystem.B.dylib", SystemCalls.class);
    private final int directory;

    private MacRunnerDirectory(int directory) { this.directory = directory; }

    static MacRunnerDirectory open(Path absolute) throws IOException {
        return new MacRunnerDirectory(PosixFiles.openDirectory(absolute));
    }

    private static int checked(int result, String operation) throws IOException {
        if (result >= 0) return result;
        int errno = Native.getLastError();
        if (errno == ENOENT) throw new NoSuchFileException(operation);
        if (errno == EEXIST) throw new FileAlreadyExistsException(operation);
        throw new FileSystemException(operation, null, "errno " + errno);
    }

    private record Handle(int fd) implements AutoCloseable {
        // Darwin exposes the held object at /dev/fd/N. Keep fd open until the last use.
        Path path() { return Path.of("/dev/fd", Integer.toString(fd)); }
        void checkSingleLink(String ref) throws IOException {
            var links = (Number) Files.getAttribute(path(), "unix:nlink");
            RunnerFiles.require(links.longValue() == 1, "hardlink_forbidden: " + ref);
        }
        public void close() throws IOException { checked(OS.close(fd), "close"); }
    }

    private Handle openRead(byte[] name) throws IOException {
        return new Handle(checked(OS.openat(directory, name, READ), "openat"));
    }

    public byte[] read(Path name, long maximum, String ref) throws IOException {
        byte[] nativeName = PosixFiles.componentBytes(name);
        try (var file = openRead(nativeName)) {
            var before = Files.readAttributes(file.path(), BasicFileAttributes.class);
            RunnerDirectory.checkRegular(before, maximum, ref);
            file.checkSingleLink(ref);
            try (var channel = Files.newByteChannel(file.path(), StandardOpenOption.READ)) {
                byte[] result = RunnerDirectory.readBounded(channel, maximum, ref);
                // Confirm the directory entry still names the same inode as the bytes read.
                try (var current = openRead(nativeName)) {
                    current.checkSingleLink(ref);
                    var after = Files.readAttributes(current.path(), BasicFileAttributes.class);
                    RunnerDirectory.checkUnchanged(before, after, result.length, ref);
                }
                return result;
            }
        }
    }

    public void writeNew(Path name, byte[] bytes) throws IOException {
        byte[] nativeName = PosixFiles.componentBytes(name);
        // openat is variadic on Darwin. JNA must pass mode as a variadic argument on arm64.
        try (var file = new Handle(checked(OS.openat(directory, nativeName, CREATE, 0600), "openat/create"))) {
            if (bytes.length == 0) return;
            try (var buffer = new Memory(Math.min(64 * 1024, bytes.length))) {
                for (int offset = 0; offset < bytes.length;) {
                    int size = (int) Math.min(buffer.size(), bytes.length - offset);
                    buffer.write(0, bytes, offset, size);
                    long sent = 0;
                    while (sent < size) {
                        long n = OS.write(file.fd(), buffer.share(sent), size - sent);
                        if (n < 0 && Native.getLastError() == EINTR) continue;
                        if (n <= 0) throw new IOException("write failed or made no progress");
                        sent += n;
                    }
                    offset += size;
                }
            }
        }
    }

    public void mkdir(Path name) throws IOException {
        checked(OS.mkdirat(directory, PosixFiles.componentBytes(name), 0700), "mkdirat");
    }
    public RunnerDirectory child(Path name) throws IOException {
        // O_DIRECTORY forces the last component to be a directory.
        return new MacRunnerDirectory(checked(OS.openat(directory, PosixFiles.componentBytes(name), READ | O_DIRECTORY), "openat/directory"));
    }
    public void removeDirectory(Path name) throws IOException {
        checked(OS.unlinkat(directory, PosixFiles.componentBytes(name), AT_REMOVEDIR), "unlinkat/directory");
    }
    public void force() throws IOException { checked(OS.fsync(directory), "fsync/directory"); }
    public void forceFile(Path name) throws IOException {
        try (var file = openRead(PosixFiles.componentBytes(name))) {
            RunnerDirectory.checkRegular(Files.readAttributes(file.path(), BasicFileAttributes.class), Long.MAX_VALUE, name.toString());
            file.checkSingleLink(name.toString());
            checked(OS.fsync(file.fd()), "fsync/file");
        }
    }
    public void deleteFile(Path name) throws IOException {
        checked(OS.unlinkat(directory, PosixFiles.componentBytes(name), 0), "unlinkat");
    }
    public void close() throws IOException { checked(OS.close(directory), "close/directory"); }
}
