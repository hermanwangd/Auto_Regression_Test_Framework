package com.specdriven.regression.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.specdriven.regression.contract.ContractBaselineService.ContractFinding;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AgentCliOutputTest {
    @TempDir
    Path tempDir;

    @Test
    void findingsMaskDiagnosticsAndRetainStableGuideFields() {
        ContractFinding finding = new ContractFinding("suite.yaml", "connection", "jdbc_failure", "", "jdbc", "local",
                "db_query", "Remove password=raw-secret before retrying.", "JDBC_SQL_NOT_APPROVED", "CONFIGURATION_ERROR",
                "password=raw-secret");

        Map<String, Object> output = AgentCliOutput.finding(finding);

        assertThat(output).containsKeys("file_path", "field_path", "reason", "failure_code", "category", "owner_action",
                "outcome", "meaning", "common_causes", "next_action", "reference");
        assertThat(output.toString()).doesNotContain("raw-secret").contains("***MASKED***");
        assertThat(output.get("next_action")).asString().contains("independently");
    }

    @Test
    void stepsAndCleanupFailuresAreBoundedAndMarkedTruncated() throws Exception {
        List<Map<String, Object>> steps = new ArrayList<>();
        for (int i = 0; i < AgentCliOutput.MAX_STEPS + 1; i++) steps.add(Map.of("step", i));
        AgentCliOutput.BoundedMaps boundedSteps = AgentCliOutput.boundedSteps(steps);
        assertThat(boundedSteps.values()).hasSize(AgentCliOutput.MAX_STEPS);
        assertThat(boundedSteps.truncated()).isTrue();

        List<Map<String, Object>> failures = new ArrayList<>();
        for (int i = 0; i < AgentCliOutput.MAX_CLEANUP_FAILURES + 1; i++) {
            Map<String, Object> failure = new LinkedHashMap<>();
            failure.put("test_case_id", "TC-" + i);
            failure.put("step_id", "cleanup");
            failure.put("failure_code", "DB_CLEANUP_FAILED");
            failure.put("reason", "Cleanup timed out.");
            failure.put("owner_action", "Inspect cleanup evidence.");
            failures.add(failure);
        }
        Path result = tempDir.resolve("result.json");
        Files.writeString(result, new ObjectMapper().writeValueAsString(
                Map.of("cleanup_failures", failures)));
        AgentCliOutput.BoundedMaps boundedCleanup = AgentCliOutput.runtimeDiagnostics(result).cleanupFailures();
        assertThat(boundedCleanup.values()).hasSize(AgentCliOutput.MAX_CLEANUP_FAILURES);
        assertThat(boundedCleanup.truncated()).isTrue();
        assertThat(boundedCleanup.values().get(0).get("message")).isEqualTo("Cleanup timed out.");
        assertThat(boundedCleanup.values().toString()).doesNotContain("raw-secret");
    }

    @Test
    void writesStrictUtf8IndependentOfConsoleEncodingAndReturnsOutputFailure() throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        try (PrintStream out = new PrintStream(bytes, true, StandardCharsets.US_ASCII);
                PrintStream err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
            assertThat(AgentCliOutput.usage("run", "請檢查測試", out, err)).isEqualTo(2);
            assertThat(new ObjectMapper().readTree(bytes.toByteArray()).at("/primary_failure/message").textValue())
                    .isEqualTo("請檢查測試");
            assertThat(bytes.toByteArray()).endsWith((byte) '\n');
            assertThat(errors.size()).isZero();

            try (PrintStream broken = new PrintStream(new OutputStream() {
                @Override public void write(int value) throws IOException { throw new IOException("closed"); }
            })) {
                assertThat(AgentCliOutput.emit("validate", "passed", Map.of(), List.of(), Map.of(), Map.of(),
                        false, 0, broken, err)).isEqualTo(1);
            }
            assertThat(errors.toString(StandardCharsets.UTF_8)).contains("agent_json_status: failed");
        }
    }

    @Test
    void withholdsFailedMaskingAndDistinguishesUnavailableFromAbsentResult() throws Exception {
        Path result = tempDir.resolve("result.json");
        AgentCliOutput.RuntimeDiagnostics absent = AgentCliOutput.runtimeDiagnostics(null);
        assertThat(absent.readable()).isTrue();
        assertThat(absent.primaryFailure()).isEmpty();
        AgentCliOutput.RuntimeDiagnostics missing = AgentCliOutput.runtimeDiagnostics(result);
        assertThat(missing.readable()).isFalse();
        assertThat(missing.primaryFailure()).containsEntry("failure_code", "RESULT_EVIDENCE_UNAVAILABLE");

        Files.writeString(result, new ObjectMapper().writeValueAsString(Map.of(
                "failure", Map.of("code", "ASSERTION_FAILED", "reason", "do-not-project", "password", "raw-secret"),
                "cleanup_failures", List.of(Map.of("message", "do-not-project")))));
        AgentCliOutput.RuntimeDiagnostics masked = AgentCliOutput.runtimeDiagnostics(result);
        assertThat(masked.maskingFailed()).isTrue();
        assertThat(masked.primaryFailure()).containsEntry("failure_code", "SECRET_GUARDRAIL_ERROR");
        assertThat(masked.cleanupFailures().values()).isEmpty();
        assertThat(masked.toString()).doesNotContain("raw-secret", "do-not-project");

        Files.writeString(result, "{invalid");
        assertThat(AgentCliOutput.runtimeDiagnostics(result).readable()).isFalse();
    }

    @Test
    void truncationMarkerFitsTheDiagnosticFieldWithoutSplittingAUnicodeCharacter() {
        String input = "x".repeat(2032) + "😀" + "x".repeat(30);
        String message = (String) AgentCliOutput.primaryFailure("FAIL", "CONFIGURATION_ERROR", input, "")
                .get("message");
        assertThat(message.length()).isLessThanOrEqualTo(2048);
        assertThat(message).endsWith("... [truncated]");
        assertThat(new String(message.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)).isEqualTo(message);
    }
}
