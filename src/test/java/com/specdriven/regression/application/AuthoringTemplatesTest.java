package com.specdriven.regression.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.specdriven.regression.cli.RegressionCommand;
import com.specdriven.regression.discovery.ReleasePackageService;
import com.specdriven.regression.productrepo.ProductRepoService;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AuthoringTemplatesTest {

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @ValueSource(strings = {"rest_client", "cli_process", "jdbc"})
    void eachTemplateCreatesAValidSuiteWithoutUsingTheNetwork(String provider) throws Exception {
        Path suite = tempDir.resolve(provider);
        AuthoringTemplates.InitResult created = new AuthoringTemplates().create(provider, "PAYMENT-REGRESSION", suite);

        assertThat(created.fileCount()).isPositive();
        assertThat(Files.readString(suite.resolve("suite_manifest.yaml")))
                .contains("PAYMENT-REGRESSION")
                .doesNotContain("__SUITE_ID__");
        CommandResult validated = execute("validate", "--suite", suite.resolve("suite_manifest.yaml").toString(),
                "--profile", "cli_process".equals(provider) ? "local_cli" : "local_v03");
        CommandResult dryRun = execute("run", "--suite", suite.resolve("suite_manifest.yaml").toString(), "--dry-run",
                "--profile", "cli_process".equals(provider) ? "local_cli" : "local_v03");
        assertThat(validated.exit()).as(validated.stdout() + validated.stderr()).isZero();
        assertThat(dryRun.exit()).as(dryRun.stdout() + dryRun.stderr()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"jdbc", "rest_client", "cli_process"})
    void preservesSuiteIdsThatYamlMightCoerce(String provider) throws Exception {
        Path directory = tempDir.resolve("numeric-id");
        new AuthoringTemplates().create(provider, "00123", directory);
        try (var reader = Files.newBufferedReader(directory.resolve("suite_manifest.yaml"))) {
            java.util.Map<?, ?> manifest = new org.yaml.snakeyaml.Yaml().load(reader);
            assertThat(manifest.get("suite_id")).isEqualTo("00123");
        }
    }

    @Test
    void initSuiteCliReportsCreatedSuiteAndNextStep() {
        Path suite = tempDir.resolve("cli-created");

        CommandResult result = execute("init-suite", "--provider", "rest_client", "--out", suite.toString(),
                "--suite-id", "CLI-CREATED");

        assertThat(result.exit()).as(result.stderr()).isZero();
        assertThat(result.stdout())
                .contains("scaffold_status: created")
                .contains("provider_type: rest_client")
                .contains("suite_id: CLI-CREATED")
                .contains("next_step: Run validate");
        assertThat(suite.resolve("suite_manifest.yaml")).isRegularFile();
    }

    @Test
    void initSuiteCliCoversUsageConflictAndWriteFailurePaths() throws Exception {
        Path existing = Files.createDirectory(tempDir.resolve("already-present"));
        Path parentFile = Files.writeString(tempDir.resolve("not-a-directory"), "x");

        assertThat(execute("init-suite").exit()).isEqualTo(2);
        assertThat(execute("init-suite", "--provider", "rest_client").exit()).isEqualTo(2);
        assertThat(execute("init-suite", "--out", tempDir.resolve("missing-provider").toString()).exit()).isEqualTo(2);
        assertThat(execute("init-suite", "--provider", "unknown", "--out", tempDir.resolve("unknown").toString()).exit())
                .isEqualTo(2);
        assertThat(execute("init-suite", "--provider", "rest_client", "--out", existing.toString()).exit())
                .isEqualTo(2);
        CommandResult writeFailure = execute("init-suite", "--provider", "rest_client", "--out",
                parentFile.resolve("child").toString());
        assertThat(writeFailure.exit()).isEqualTo(1);
        assertThat(writeFailure.stderr()).contains("scaffold_status: failed");
    }

    @Test
    void existingDirectoryAndInvalidInputsFailWithoutWriting() {
        AuthoringTemplates templates = new AuthoringTemplates();
        Path existing = tempDir.resolve("existing");
        try {
            Files.createDirectories(existing);
            assertThatThrownBy(() -> templates.create("rest_client", "VALID-SUITE", existing))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("already exists");
            assertThatThrownBy(() -> templates.create("unknown", "VALID-SUITE", tempDir.resolve("unknown")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("rest_client");
            assertThatThrownBy(() -> templates.create("jdbc", "../bad", tempDir.resolve("bad-id")))
                    .isInstanceOf(IllegalArgumentException.class);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
        assertThat(existing).isEmptyDirectory();
        assertThat(tempDir.resolve("unknown")).doesNotExist();
        assertThat(tempDir.resolve("bad-id")).doesNotExist();
    }

    private CommandResult execute(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int exit = new RegressionCommand(new ProductRepoService(), new ReleasePackageService())
                .execute(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8));
        return new CommandResult(exit, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private record CommandResult(int exit, String stdout, String stderr) {}
}
