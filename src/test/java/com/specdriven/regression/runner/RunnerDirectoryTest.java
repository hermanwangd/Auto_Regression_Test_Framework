package com.specdriven.regression.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

@EnabledOnOs({OS.MAC, OS.LINUX})
class RunnerDirectoryTest {
    @Test
    void newFilesAndCleanupUseTheHeldDirectory(@TempDir Path root) throws Exception {
        Path original = Files.createDirectory(root.resolve("output"));
        Path moved = root.resolve("relocated");
        Path name = Path.of("結果%20.txt");
        try (var dir = RunnerDirectory.open(original)) {
            Files.move(original, moved);
            Files.createDirectory(original);
            dir.writeNew(name, new byte[]{1, 2});
            assertThat(Files.readAllBytes(moved.resolve(name))).containsExactly(1, 2);
            assertThat(original.resolve(name)).doesNotExist();
            assertThatThrownBy(() -> dir.writeNew(name, new byte[]{3})).isInstanceOf(FileAlreadyExistsException.class);
            dir.deleteFile(name);
            assertThat(moved.resolve(name)).doesNotExist();
        }
    }

    @Test
    void savesAndSyncsEmptyAndMultiChunkFiles(@TempDir Path root) throws Exception {
        try (var directory = RunnerDirectory.open(root)) {
            for (int size : new int[]{0, 65_537}) {
                byte[] bytes = new byte[size];
                for (int i = 0; i < size; i++) bytes[i] = (byte) (i * 31);
                Path name = Path.of("evidence-" + size);
                directory.writeNew(name, bytes);
                directory.forceFile(name);
                directory.force();
                assertThat(directory.read(name, size, name.toString())).isEqualTo(bytes);
            }
        }
    }

    @Test
    void readLimitsAndLinksAreCheckedBeforeReturningBytes(@TempDir Path root) throws Exception {
        Path file = Files.write(root.resolve("file"), new byte[]{1, 2});
        try (var dir = RunnerDirectory.open(root)) {
            assertThat(dir.read(file.getFileName(), 2, "file")).containsExactly(1, 2);
            assertThatThrownBy(() -> dir.read(file.getFileName(), 1, "file"))
                    .hasMessageContaining("unsafe_or_oversized_file");
            Path alias = Files.createSymbolicLink(root.resolve("alias"), file);
            assertThatThrownBy(() -> dir.read(alias.getFileName(), 2, "alias"))
                    .isInstanceOfAny(IOException.class, IllegalArgumentException.class);
            Files.createLink(root.resolve("second-name"), file);
            assertThatThrownBy(() -> dir.read(file.getFileName(), 2, "file")).hasMessageContaining("hardlink_forbidden");
        }
    }
}
