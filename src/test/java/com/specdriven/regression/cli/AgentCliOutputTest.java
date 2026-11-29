package com.specdriven.regression.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.specdriven.regression.contract.ContractBaselineService.ContractFinding;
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
            failure.put("reason", "password=raw-secret");
            failure.put("owner_action", "Inspect cleanup evidence.");
            failures.add(failure);
        }
        Path result = tempDir.resolve("result.json");
        Files.writeString(result, new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
                Map.of("cleanup_failures", failures)));
        AgentCliOutput.BoundedMaps boundedCleanup = AgentCliOutput.cleanupFailures(result);
        assertThat(boundedCleanup.values()).hasSize(AgentCliOutput.MAX_CLEANUP_FAILURES);
        assertThat(boundedCleanup.truncated()).isTrue();
        assertThat(boundedCleanup.values().get(0).get("message")).asString().isNotBlank();
        assertThat(boundedCleanup.values().toString()).doesNotContain("raw-secret");
    }
}
