package com.specdriven.regression.integration;

import com.specdriven.regression.testsupport.TestJvm;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class PackagedCliSmokeIT {

    @TempDir
    Path tempDir;

    @ParameterizedTest
    @ValueSource(strings = {"--help", "build-info"})
    void metadataCommandsLeaveExecutionRuntimesUnloaded(String command) throws Exception {
        Path stdout = tempDir.resolve("stdout.txt");
        Path stderr = tempDir.resolve("stderr.txt");
        var arguments = command.equals("build-info")
                ? new String[]{command, "--format", "json"} : new String[]{command};
        Process process = TestJvm.forPackagedJar(
                List.of("-Xmx192m", "-Xlog:class+load=info:file=classes.log"), arguments)
                .directory(tempDir.toFile()).redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(stderr)).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        assertThat(Files.readString(stderr)).isBlank();
        if (command.equals("build-info")) {
            var json = new com.fasterxml.jackson.databind.ObjectMapper().reader()
                    .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(Files.readString(stdout));
            assertThat(json.path("descriptor_status").asText()).isEqualTo("VALID");
        } else {
            assertThat(Files.readString(stdout)).contains("usage: regress <command>");
        }

        // Check class names without putting the full JVM log in a failure message.
        try (var loaded = Files.lines(tempDir.resolve("classes.log"))) {
            var framework = loaded.filter(line -> line.contains("com.specdriven.regression."))
                    .map(line -> line.substring(line.indexOf("com.specdriven.regression.")).split(" ", 2)[0])
                    .filter(name -> name.equals("com.specdriven.regression.RegressionApplication")
                            || name.equals("com.specdriven.regression.execution.ExecutionEngine")
                            || name.equals("com.specdriven.regression.contract.v03.V03RuntimeExecutionService")
                            || (name.startsWith("com.specdriven.regression.contract.v03.adapter.")
                                    && name.endsWith("V03Adapter")))
                    .toList();
            assertThat(framework).containsExactly("com.specdriven.regression.RegressionApplication");
        }
    }

    enum DriverSource { ORACLE_JAR, DB2_DIRECTORY }

    @ParameterizedTest
    @EnumSource(DriverSource.class)
    void ordinaryV03RunUsesTheExplicitDriverSource(DriverSource source) throws Exception {
        boolean explicitJar = source == DriverSource.ORACLE_JAR;
        String dialect = explicitJar ? "oracle" : "db2";
        String option = explicitJar ? "--driver-path" : "--driver-dir";
        String value = explicitJar ? "vendor/fixture.jar" : "vendor";
        Path suite = tempDir.resolve("jdbc");
        copyDirectory(Path.of("samples/20-provider-capability-p0/data/jdbc"), suite);
        Files.writeString(suite.resolve("queries/find_order_by_id.sql"), "SELECT 1\n");
        Files.writeString(suite.resolve("test_cases/order_query_success.yaml"), """
                dsl_version: v0.3
                test_case_id: DRIVER-SELECTION
                title: Discover the external driver
                execute:
                  - id: query_order
                    target: order_db
                    op: db_query
                    with:
                      query_ref: artifact://queries/find_order_by_id.sql
                verify:
                  - id: one_row
                    type: assertion
                    assert:
                      actual: step://query_order/row_count
                      operator: equals
                      expected: 1
                """);
        Files.createDirectory(tempDir.resolve("vendor"));
        // A real jar with no vendor class reaches the loader and yields JDBC_DRIVER_INVALID.
        try (var jar = new JarOutputStream(Files.newOutputStream(tempDir.resolve("vendor/fixture.jar")))) {
            jar.finish();
        }
        Path output = tempDir.resolve("cli.log");
        var cli = TestJvm.forPackagedJar(List.of("-Xmx192m"), "run",
                "--root", tempDir.toString(), "--suite", "jdbc/suite_manifest.yaml",
                "--profile", "external_" + dialect, option, value)
                .redirectErrorStream(true).redirectOutput(output.toFile());
        cli.environment().keySet().removeIf(name -> name.startsWith("REGRESS_REVIEWED_"));
        cli.environment().put("REGRESS_DRIVER_PATH", tempDir.resolve("missing.jar").toString());
        cli.environment().put("JDBC_CONNECTION", "jdbc:" + dialect + ":fixture");
        cli.environment().put("REGRESS_JDBC_APPROVED_SQL_SHA256", dialect + ":JDBC_CONNECTION:db_query:"
                + "a0a22c9dfa428cdce6fb3e58a40d4052335e17e5fbe42efc2f17f9ca813be62c");
        Process process = cli.start();
        try {
            assertThat(process.waitFor(45, TimeUnit.SECONDS)).isTrue();
            String log = Files.readString(output);
            assertThat(process.exitValue()).as(log).isOne();
            assertThat(log).contains("failure_code: JDBC_DRIVER_INVALID");
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void packagedJarDelegatesCheckReadinessCommand() throws Exception {

        Process process = TestJvm.forPackagedJar(List.of("-Xmx512m", "-XX:MaxMetaspaceSize=256m"),
                "check-readiness",
                "--root",
                ".")
                .redirectErrorStream(true)
                .start();
        boolean finished = process.waitFor(Duration.ofSeconds(20).toSeconds(), TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }

        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(finished).isTrue();
        assertThat(process.exitValue()).isZero();
        assertThat(output)
                .contains("status: pass")
                .contains("ready: true")
                .contains("next_required_step:");
    }

    @Test
    void packagedJarUsesBundledProviderContractsOutsideRepositoryCwd() throws Exception {
        Path copiedSuite = tempDir.resolve("usage-kit").resolve("nats");
        copyDirectory(Path.of("samples/20-provider-capability-p0/messaging/nats"), copiedSuite);

        Process process = TestJvm.forPackagedJar(List.of("-Xmx512m", "-XX:MaxMetaspaceSize=256m"),
                "validate",
                "--suite",
                copiedSuite.resolve("suite_manifest.yaml").toString())
                .directory(tempDir.toFile())
                .redirectErrorStream(true)
                .start();
        boolean finished = process.waitFor(Duration.ofSeconds(20).toSeconds(), TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
        }

        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(finished).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
        assertThat(output)
                .contains("validation_status: passed")
                .contains("suite_id: NATS-v0.3")
                .contains("provider_contracts_used:")
                .contains("nats.v0.3");
    }

    @Test
    void packagedJarEmitsAgentJsonOutsideRepositoryCwd() throws Exception {
        Path suite = tempDir.resolve("agent-suite");
        Path initOut = tempDir.resolve("agent-init.json");
        Path initErr = tempDir.resolve("agent-init.err");
        Process init = TestJvm.forPackagedJar(List.of("-Xmx256m"), "init-suite", "--provider", "rest_client",
                "--suite-id", "PACKAGED-AGENT", "--out", suite.toString(), "--format", "json")
                .directory(tempDir.toFile()).redirectOutput(initOut.toFile()).redirectError(initErr.toFile()).start();
        assertThat(init.waitFor(20, TimeUnit.SECONDS)).isTrue();
        String initJson = Files.readString(initOut);
        assertThat(init.exitValue()).as(initJson + Files.readString(initErr)).isZero();
        assertThat(Files.readString(initErr)).isBlank();
        var initDocument = new com.fasterxml.jackson.databind.ObjectMapper().readTree(initJson);
        assertThat(initDocument.at("/schema_version").asText()).isEqualTo("agent-cli.v1");
        assertThat(initDocument.at("/status").asText()).isEqualTo("created");

        Path validateOut = tempDir.resolve("agent-validate.json");
        Path validateErr = tempDir.resolve("agent-validate.err");
        Process validate = TestJvm.forPackagedJar(List.of("-Xmx256m"), "validate", "--suite",
                suite.resolve("suite_manifest.yaml").toString(), "--profile", "local_v03", "--format", "json")
                .directory(tempDir.toFile()).redirectOutput(validateOut.toFile()).redirectError(validateErr.toFile()).start();
        assertThat(validate.waitFor(20, TimeUnit.SECONDS)).isTrue();
        String validateJson = Files.readString(validateOut);
        assertThat(validate.exitValue()).as(validateJson + Files.readString(validateErr)).isZero();
        assertThat(Files.readString(validateErr)).isBlank();
        var validateDocument = new com.fasterxml.jackson.databind.ObjectMapper().readTree(validateJson);
        assertThat(validateDocument.at("/schema_version").asText()).isEqualTo("agent-cli.v1");
        assertThat(validateDocument.at("/status").asText()).isEqualTo("passed");
        assertThat(validateDocument.at("/data/suite_id").asText()).isEqualTo("PACKAGED-AGENT");
    }

    private void copyDirectory(Path source, Path target) throws Exception {
        try (var paths = Files.walk(source)) {
            for (Path path : paths.sorted(Comparator.naturalOrder()).toList()) {
                Path relative = source.relativize(path);
                Path destination = target.resolve(relative);
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.createDirectories(destination.getParent());
                    Files.copy(path, destination);
                }
            }
        }
    }
}
