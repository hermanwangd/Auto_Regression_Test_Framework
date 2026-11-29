package com.specdriven.regression.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.specdriven.regression.cli.RegressionCommand;
import com.specdriven.regression.discovery.ReleasePackageService;
import com.specdriven.regression.productrepo.ProductRepoService;
import com.specdriven.regression.testsupport.SecureDirectorySupport;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RunnerFilesystemCapabilityTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedStreamClosesOnceAndRetainsTheCapabilityDiagnostic(boolean failClose) {
        var closeFailure = new IOException("close failed");
        var directory = new DirectoryStream<Path>() {
            int closeCount;
            public Iterator<Path> iterator() { throw new AssertionError("Unexpected directory traversal"); }
            public void close() throws IOException {
                closeCount++;
                if (failClose) throw closeFailure;
            }
        };

        var failure = assertThrows(IllegalArgumentException.class, () -> RunnerFiles.requireSecureStream(directory));
        assertThat(directory.closeCount).isOne();
        assertThat(RunnerDiagnostic.code(failure)).isEqualTo("SECURE_DIRECTORY_OPERATIONS_UNAVAILABLE");
        if (failClose) assertThat(failure.getSuppressed()).containsExactly(closeFailure);
        else assertThat(failure.getSuppressed()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"runner-import", "runner-export", "runner-package"})
    void cliDistinguishesUnavailableFilesystemFromInvalidPinnedInput(String command, @TempDir Path temp)
            throws Exception {
        Path input = Files.writeString(temp.resolve("input.json"), "{}");
        Path output = temp.resolve("output");
        String pin = RunnerFiles.sha(Files.readAllBytes(input));
        String[] args = command.equals("runner-package")
                ? new String[]{command, "--dependencies-lock", input.toString(), "--expected-lock-sha256", pin,
                        "--roots-binding", input.toString(), "--expected-roots-sha256", pin, "--out", output.toString()}
                : new String[]{command, "--collection-spec", input.toString(), "--expected-spec-sha256", pin,
                        "--source", temp.toString(), "--out", output.toString()};
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int exit = new RegressionCommand(new ProductRepoService(), new ReleasePackageService())
                .execute(args, new PrintStream(stdout), new PrintStream(stderr));

        assertThat(exit).isOne();
        assertThat(stdout.toString().lines()).containsExactly("runner_status: BLOCKED");
        if (SecureDirectorySupport.available()) {
            assertThat(stderr.toString()).contains("runner_reason: SCHEMA_FIELDS_INVALID");
        } else {
            assertThat(stderr.toString().lines()).containsExactly(
                    "runner_reason: SECURE_DIRECTORY_OPERATIONS_UNAVAILABLE",
                    "owner_action: Use a verified runner whose Java filesystem provider supports SecureDirectoryStream.");
        }
        assertThat(stderr.toString()).doesNotContain(temp.toString());
        assertThat(output).doesNotExist();
    }
}
