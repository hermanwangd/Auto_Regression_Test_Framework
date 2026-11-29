package com.specdriven.regression.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.specdriven.regression.discovery.ReleasePackageService;
import com.specdriven.regression.productrepo.ProductRepoService;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentCliJsonContractTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Path GROUP = Path.of("samples/30-cross-provider-groups/mock_server_cross_verify/suite_manifest.yaml");
    private static final Path LEGACY = Path.of(
            "samples/90-compatibility/legacy-v0.2/00-getting-started/golden_e2e/suite_manifest.yaml");
    private static final Path CLEANUP_FAILURE = Path.of(
            "samples/80-negative/runtime/cleanup_failure_preservation/suite_manifest.yaml");

    @TempDir
    Path tempDir;

    @Test
    void agentTaskOneCreatesValidatesAndDryRunsRestSuiteWithoutParsingText() throws Exception {
        Path suite = tempDir.resolve("agent-rest");
        JsonNode init = json(execute("init-suite", "--provider", "rest_client", "--suite-id", "AGENT-REST",
                "--out", suite.toString(), "--format", "json"), 0);
        assertEnvelope(init, "init-suite", "created");
        assertThat(init.at("/data/next_commands").size()).isEqualTo(2);
        assertThat(Path.of(init.at("/artifacts/suite_manifest").asText())).isRegularFile();
        assertThat(Path.of(init.at("/artifacts/readme").asText())).isRegularFile();

        JsonNode validated = json(execute("validate", "--suite", suite.resolve("suite_manifest.yaml").toString(),
                "--profile", "local_v03", "--format", "json"), 0);
        assertEnvelope(validated, "validate", "passed");
        assertThat(validated.at("/data/suite_id").asText()).isEqualTo("AGENT-REST");
        assertThat(validated.at("/data/plan_digest").asText()).matches("[0-9a-f]{64}");

        JsonNode dryRun = json(execute("run", "--suite", suite.resolve("suite_manifest.yaml").toString(),
                "--profile", "local_v03", "--dry-run", "--format", "json"), 0);
        assertEnvelope(dryRun, "run", "dry_run_ready");
        assertThat(dryRun.at("/data/provider_runtime_invoked").asBoolean()).isFalse();
        assertThat(dryRun.at("/data/steps").size()).isPositive();
        assertThat(dryRun.at("/data/steps/0/operation").asText()).isNotBlank();
        assertThat(dryRun.toString()).doesNotContain("inputs", "payment_request.json");
    }

    @Test
    void agentTaskTwoMissingBindingReturnsStructuredStopBeforeProviderIo() throws Exception {
        Path suite = tempDir.resolve("missing-binding");
        json(execute("init-suite", "--provider", "rest_client", "--out", suite.toString(), "--format", "json"), 0);
        Path profile = suite.resolve("env_profiles/local_v03.yaml");
        Files.writeString(profile, Files.readString(profile).replace("      base_url: generated://payment_mock/base_url\n", ""));

        JsonNode response = json(execute("run", "--suite", suite.resolve("suite_manifest.yaml").toString(),
                "--profile", "local_v03", "--dry-run", "--format", "json"), 1);

        assertEnvelope(response, "run", "blocked");
        assertThat(response.at("/data/provider_runtime_invoked").asBoolean()).isFalse();
        assertThat(response.at("/primary_failure/failure_code").asText()).isEqualTo("CONFIGURATION_MISSING_REQUIRED_BINDING_KEY");
        assertThat(response.at("/primary_failure/next_action").asText()).contains("binding");
        assertThat(response.at("/findings/0/file_path").asText()).endsWith("local_v03.yaml");
    }

    @Test
    void agentTaskThreeAssertionFailureReturnsGuideAndCanonicalArtifacts() throws Exception {
        Path suite = tempDir.resolve("assertion-failure");
        json(execute("init-suite", "--provider", "rest_client", "--suite-id", "AGENT-REST",
                "--out", suite.toString(), "--format", "json"), 0);
        Path expected = suite.resolve("expected_results/payment_response.json");
        Files.writeString(expected, Files.readString(expected).replace("APPROVED", "DECLINED"));

        JsonNode response = json(execute("run", "--suite", suite.resolve("suite_manifest.yaml").toString(),
                "--profile", "local_v03", "--test-case", "AGENT-REST-TC-001", "--format", "json"), 1);

        assertEnvelope(response, "run", "failed");
        assertThat(response.at("/primary_failure/failure_code").asText()).isEqualTo("ASSERTION_FAILED");
        assertThat(response.at("/primary_failure/next_action").asText()).contains("expected/actual");
        assertThat(response.at("/data/provider_runtime_executed").asBoolean()).isTrue();
        assertThat(response.at("/data/failed_count").asInt()).isEqualTo(1);
        assertThat(Path.of(response.at("/artifacts/result_json").asText())).isRegularFile();
        assertThat(Path.of(response.at("/artifacts/evidence_dir").asText())).isDirectory();
    }

    @Test
    void agentTaskFourCleanupFailureRemainsDistinctFromPrimaryFailure() throws Exception {
        JsonNode response = json(execute("run", "--suite", CLEANUP_FAILURE.toString(), "--profile", "local_v03",
                "--format", "json"), 1);

        assertEnvelope(response, "run", "failed");
        assertThat(response.at("/primary_failure/failure_code").asText()).isEqualTo("ASSERTION_FAILED");
        assertThat(response.at("/data/cleanup_failures/0/failure_code").asText()).isEqualTo("DB_CLEANUP_FAILED");
        assertThat(response.at("/data/cleanup_failures/0/message").asText()).isNotBlank();
        assertThat(response.at("/artifacts/result_json").asText()).isNotBlank();
    }

    @Test
    void suiteGroupsAndLegacyCompatibilityHaveTheSameEnvelope() throws Exception {
        JsonNode groupValidation = json(execute("validate", "--suite", GROUP.toString(), "--profile", "local_v03",
                "--format", "json"), 0);
        assertEnvelope(groupValidation, "validate", "passed");
        assertThat(groupValidation.at("/data/child_suites").size()).isEqualTo(3);

        JsonNode groupDryRun = json(execute("run", "--suite", GROUP.toString(), "--profile", "local_v03",
                "--dry-run", "--format", "json"), 0);
        assertEnvelope(groupDryRun, "run", "dry_run_ready");
        assertThat(groupDryRun.at("/data/dry_run").asBoolean()).isTrue();
        assertThat(groupDryRun.at("/data/selected_test_case").textValue()).isEmpty();
        assertThat(groupDryRun.at("/data/provider_runtime_invoked").booleanValue()).isFalse();
        assertThat(groupDryRun.at("/data/steps").findValuesAsText("child_id"))
                .contains("REST-001", "SOAP-001", "GRPC-001");
        assertThat(groupDryRun.at("/data/steps").findValues("inputs")).isEmpty();

        JsonNode legacyDryRun = json(execute("run", "--suite", LEGACY.toString(), "--dry-run", "--format", "json"), 0);
        assertEnvelope(legacyDryRun, "run", "dry_run_ready");
        assertThat(legacyDryRun.at("/data/steps").size()).isPositive();

        JsonNode groupRun = json(execute("run", "--suite", GROUP.toString(), "--profile", "local_v03",
                "--format", "json"), 0);
        assertEnvelope(groupRun, "run", "passed");
        assertThat(groupRun.at("/data/provider_runtime_invoked").booleanValue()).isTrue();
        assertThat(groupRun.at("/data/provider_runtime_executed").booleanValue()).isTrue();
        assertThat(groupRun.at("/data/cleanup_failures").isArray()).isTrue();
        assertThat(Path.of(groupRun.at("/artifacts/result_json").asText())).isRegularFile();
        assertThat(Path.of(groupRun.at("/artifacts/suite_summary_json").asText())).isRegularFile();
    }

    @Test
    void groupDiagnosticsRespectExpectedChildOutcomesAndRetainCleanupEvidence() throws Exception {
        Path childRoot = CLEANUP_FAILURE.getParent();
        Path copy = tempDir.resolve("child");
        try (var tree = Files.walk(childRoot)) {
            for (Path source : tree.toList()) {
                Files.copy(source, copy.resolve(childRoot.relativize(source)));
            }
        }
        Path manifest = tempDir.resolve("suite_manifest.yaml");
        String group = """
                manifest_version: v0.3
                suite_id: DIAGNOSTIC-GROUP
                profile: local_v03
                child_suites:
                  - id: DB-CHILD
                    ref: child/suite_manifest.yaml
                    profile: local_v03
                    expected_status: %s
                """;
        Files.writeString(manifest, group.formatted("passed"));
        JsonNode failed = json(execute("run", "--suite", manifest.toString(), "--profile", "local_v03", "--format", "json"), 1);
        assertEnvelope(failed, "run", "failed");
        assertThat(failed.at("/primary_failure/failure_code").textValue()).isEqualTo("ASSERTION_FAILED");
        assertThat(failed.at("/data/cleanup_failures/0/child_id").textValue()).isEqualTo("DB-CHILD");
        assertThat(failed.at("/data/cleanup_failures/0/failure_code").textValue()).isEqualTo("DB_CLEANUP_FAILED");

        Files.writeString(manifest, group.formatted("failed"));
        JsonNode matched = json(execute("run", "--suite", manifest.toString(), "--profile", "local_v03", "--format", "json"), 0);
        assertEnvelope(matched, "run", "passed");
        assertThat(matched.at("/primary_failure").size()).isZero();
        assertThat(matched.at("/data/observed_status").textValue()).isEqualTo("failed");
        assertThat(matched.at("/data/expected_failed_observed_count").intValue()).isOne();
        assertThat(matched.at("/data/cleanup_failures/0/message").textValue()).isNotBlank();

        JsonNode blocked = json(execute("run", "--suite", manifest.toString(), "--profile", "wrong", "--format", "json"), 1);
        assertEnvelope(blocked, "run", "blocked");
        assertThat(blocked.at("/data/provider_runtime_invoked").booleanValue()).isFalse();
        assertThat(blocked.at("/data/run_id").textValue()).isEmpty();
    }

    @Test
    void usageConflictAndWriteFailuresStillEmitOnlyOneJsonDocument() throws Exception {
        Path existing = Files.createDirectory(tempDir.resolve("existing"));
        Path parentFile = Files.writeString(tempDir.resolve("parent-file"), "x");
        List<String[]> usageCases = List.of(
                new String[]{"validate", "--format", "json"},
                new String[]{"init-suite", "--format", "json"},
                new String[]{"init-suite", "--provider", "rest_client", "--format", "json"},
                new String[]{"init-suite", "--provider", "invalid", "--out", tempDir.resolve("invalid").toString(), "--format", "json"},
                new String[]{"init-suite", "--provider", "rest_client", "--out", existing.toString(), "--format", "json"},
                new String[]{"run", "--format", "json"},
                new String[]{"run", "--suite", "suite.yaml", "--rp-id", "RP", "--format", "json"},
                new String[]{"run", "--suite", "suite.yaml", "--test-case", "one", "--test-case", "two", "--format", "json"},
                new String[]{"run", "--suite", "suite.yaml", "--test-case=", "--dry-run", "--format", "json"},
                new String[]{"run", "--suite", "suite.yaml", "--tag", "smoke", "--dry-run", "--format", "json"},
                new String[]{"run", "--suite", GROUP.toString(), "--test-case", "one", "--dry-run", "--format", "json"},
                new String[]{"run", "--suite", LEGACY.toString(), "--format", "json"});
        for (String[] args : usageCases) {
            JsonNode response = json(execute(args), 2);
            assertThat(response.at("/status").asText()).isEqualTo("usage_error");
            assertThat(response.at("/primary_failure/failure_code").asText()).isEqualTo("CLI_USAGE_ERROR");
        }

        JsonNode writeFailure = json(execute("init-suite", "--provider", "rest_client", "--out",
                parentFile.resolve("child").toString(), "--format", "json"), 1);
        assertEnvelope(writeFailure, "init-suite", "failed");
        assertThat(writeFailure.at("/primary_failure/failure_code").asText()).isEqualTo("INIT_SUITE_WRITE_FAILED");
    }

    @Test
    void humanHelpAdvertisesAgentJsonWithoutChangingReportJsonContract() throws Exception {
        CommandResult help = execute("run", "--help");
        assertThat(help.stdout()).contains("--format text|json");
        assertThat(execute("validate", "--help").stdout()).contains("--format text|json");
        assertThat(execute("init-suite", "--help").stdout()).contains("--format text|json");
        CommandResult report = execute("report", "--result", "missing.json", "--format", "json");
        assertThat(report.exit()).isEqualTo(1);
        assertThat(MAPPER.readTree(report.stdout()).path("schema_version").asText()).isEmpty();
        assertThat(MAPPER.readTree(report.stdout()).path("report_status").asText()).isEqualTo("failed");
    }

    @Test
    void malformedAgentInvocationsReturnUsageBeforeCreatingFilesOrRunningASuite() throws Exception {
        Path destination = tempDir.resolve("must-not-be-created");
        for (String[] args : List.of(
                new String[]{"run", "--root", tempDir.toString(), "--suite", GROUP.toAbsolutePath().toString(),
                        "--profile", "local_v03", "--dryrun", "--format=json"},
                new String[]{"run", "--root", tempDir.toString(), "--suite", GROUP.toAbsolutePath().toString(),
                        "--profile", "local_v03", "--dry-run=false", "--format", "json"},
                new String[]{"init-suite", "--provider", "rest_client", "--out", destination.toString(),
                        "--format", "json", "--format", "text"},
                new String[]{"validate", "--help", "--format", "json"},
                new String[]{"validate", "--suite", "missing", "--root", "bad\0path", "--format", "json"})) {
            assertEnvelope(json(execute(args), 2), args[0], "usage_error");
        }
        assertThat(destination).doesNotExist();
        assertThat(tempDir.resolve("target")).doesNotExist();
        assertEnvelope(json(execute("validate", "--suite=" + GROUP, "--format=json"), 0), "validate", "passed");
    }

    private void assertEnvelope(JsonNode response, String command, String status) {
        assertThat(response.at("/schema_version").asText()).isEqualTo("agent-cli.v1");
        assertThat(response.at("/command").asText()).isEqualTo(command);
        assertThat(response.at("/status").asText()).isEqualTo(status);
        assertThat(response.has("data")).isTrue();
        assertThat(response.has("primary_failure")).isTrue();
        assertThat(response.has("findings")).isTrue();
        assertThat(response.has("artifacts")).isTrue();
        assertThat(response.has("truncated")).isTrue();
    }

    private JsonNode json(CommandResult result, int expectedExit) throws Exception {
        assertThat(result.exit()).as(result.stdout() + result.stderr()).isEqualTo(expectedExit);
        assertThat(result.stderr()).as(result.stdout()).isBlank();
        return MAPPER.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(result.stdout());
    }

    private CommandResult execute(String... args) {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int exit = new RegressionCommand(new ProductRepoService(), new ReleasePackageService()).execute(args,
                new PrintStream(stdout, true, StandardCharsets.UTF_8), new PrintStream(stderr, true, StandardCharsets.UTF_8));
        return new CommandResult(exit, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
    }

    private record CommandResult(int exit, String stdout, String stderr) {}
}
