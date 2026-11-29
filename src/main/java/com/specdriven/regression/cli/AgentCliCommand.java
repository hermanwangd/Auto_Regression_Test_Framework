package com.specdriven.regression.cli;

import com.specdriven.regression.application.AuthoringTemplates;
import com.specdriven.regression.application.AuthoringTemplates.InitResult;
import com.specdriven.regression.application.SuiteExecution;
import com.specdriven.regression.application.SuiteExecution.DryRun;
import com.specdriven.regression.application.SuiteExecution.GroupRun;
import com.specdriven.regression.application.SuiteExecution.StatusCounts;
import com.specdriven.regression.application.SuiteExecution.SuiteRuntimeResult;
import com.specdriven.regression.application.SuiteValidation;
import com.specdriven.regression.application.SuiteValidation.Leaf;
import com.specdriven.regression.application.SuiteValidation.SuiteGroupChild;
import com.specdriven.regression.application.SuiteValidation.SuiteGroupValidation;
import com.specdriven.regression.contract.ContractBaselineService.ResolvedTarget;
import com.specdriven.regression.contract.v03.V03CompiledTestCase;
import com.specdriven.regression.contract.v03.V03ExecutionPlan;
import com.specdriven.regression.contract.v03.V03ExecutionStep;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Agent-only JSON command path; existing human and legacy report output remains unchanged. */
final class AgentCliCommand {
    private static final Set<String> COMMANDS = Set.of("validate", "run", "init-suite");

    private final SuiteValidation validation;
    private final SuiteExecution execution;

    AgentCliCommand(SuiteValidation validation, SuiteExecution execution) {
        this.validation = validation;
        this.execution = execution;
    }

    static boolean supports(String command, Map<String, String> options) {
        return COMMANDS.contains(command) && "json".equals(options.get("--format"));
    }

    int execute(String command, String[] args, Path root, Map<String, String> options,
            PrintStream out, PrintStream err) {
        return switch (command) {
            case "validate" -> validate(root, options, out, err);
            case "init-suite" -> initSuite(root, options, out, err);
            case "run" -> run(args, root, options, out, err);
            default -> throw new IllegalArgumentException("Unsupported agent command: " + command);
        };
    }

    private int validate(Path root, Map<String, String> options, PrintStream out, PrintStream err) {
        String suite = options.get("--suite");
        if (suite == null || suite.isBlank()) return AgentCliOutput.usage("validate", "Missing required option: --suite", out, err);
        Path manifest = root.resolve(suite).normalize();
        if (validation.isSuiteGroupManifest(manifest)) {
            SuiteGroupValidation group = validation.checkGroup(manifest, options.get("--profile"));
            return AgentCliOutput.emit("validate", group.valid() ? "passed" : "failed", groupData(group, false),
                    group.findings(), Map.of(), Map.of(), false, group.valid() ? 0 : 1, out, err);
        }
        Leaf leaf = validation.checkLeaf(manifest, options.get("--profile"), null);
        boolean valid = leaf.findings().isEmpty();
        return AgentCliOutput.emit("validate", valid ? "passed" : "failed", validationData(leaf), leaf.findings(),
                Map.of(), Map.of(), false, valid ? 0 : 1, out, err);
    }

    private int initSuite(Path root, Map<String, String> options, PrintStream out, PrintStream err) {
        String provider = options.get("--provider");
        String output = options.get("--out");
        if (provider == null || provider.isBlank()) return AgentCliOutput.usage("init-suite", "Missing required option: --provider", out, err);
        if (output == null || output.isBlank()) return AgentCliOutput.usage("init-suite", "Missing required option: --out", out, err);
        try {
            InitResult created = new AuthoringTemplates().create(provider, options.get("--suite-id"), root.resolve(output).normalize());
            String profile = "cli_process".equals(provider) ? "local_cli" : "local_v03";
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("provider_type", created.provider());
            data.put("suite_id", created.suiteId());
            data.put("file_count", created.fileCount());
            data.put("next_commands", List.of(
                    "regress validate --suite suite_manifest.yaml --profile " + profile + " --format json",
                    "regress run --suite suite_manifest.yaml --profile " + profile + " --dry-run --format json"));
            Map<String, Object> artifacts = new LinkedHashMap<>();
            artifacts.put("suite_dir", AgentCliOutput.path(created.directory()));
            artifacts.put("suite_manifest", AgentCliOutput.path(created.directory().resolve("suite_manifest.yaml")));
            artifacts.put("readme", AgentCliOutput.path(created.directory().resolve("README.md")));
            return AgentCliOutput.emit("init-suite", "created", data, List.of(), artifacts, Map.of(), false, 0, out, err);
        } catch (IllegalArgumentException error) {
            return AgentCliOutput.usage("init-suite", error.getMessage(), out, err);
        } catch (IOException error) {
            return AgentCliOutput.failure("init-suite", "failed", "INIT_SUITE_WRITE_FAILED", "CONFIGURATION_ERROR",
                    "The suite scaffold could not be written.",
                    "Check the output parent directory and write permissions; no partial suite should be reused.",
                    1, out, err);
        }
    }

    private int run(String[] args, Path root, Map<String, String> options, PrintStream out, PrintStream err) {
        long selections = Arrays.stream(args).filter(arg -> arg.equals("--test-case") || arg.startsWith("--test-case=")).count();
        if (selections > 1) return AgentCliOutput.usage("run", "Specify --test-case only once.", out, err);
        String suite = options.get("--suite");
        if (suite == null || suite.isBlank()) return AgentCliOutput.usage("run", "Missing required option: --suite", out, err);
        if (options.containsKey("--rp-id")) return AgentCliOutput.usage("run", "Agent JSON supports suite mode only, not --rp-id.", out, err);
        String selectedCase = options.get("--test-case");
        if (selectedCase != null && selectedCase.isBlank()) return AgentCliOutput.usage("run", "Specify a case ID after --test-case.", out, err);
        if (options.containsKey("--tag")) return AgentCliOutput.usage("run", "Agent JSON supports selection by --test-case on v0.3 leaf suites.", out, err);
        Path manifest = root.resolve(suite).normalize();
        boolean group = validation.isSuiteGroupManifest(manifest);
        if (group && selectedCase != null) return AgentCliOutput.usage("run", "Use --test-case with a v0.3 leaf suite manifest.", out, err);
        boolean dryRun = options.containsKey("--dry-run");
        if (execution.reviewedRouteBlocked(root, suite, options.get("--profile"), false, dryRun)) {
            return AgentCliOutput.failure("run", "blocked", "REVIEWED_HANDOFF_REQUIRED", "REVIEW_REQUIRED",
                    "The invocation requires a separately reviewed handoff.",
                    "Prepare and pin the reviewed v0.3 leaf, selected profile and product_test policy; do not retry provider execution.",
                    1, out, err);
        }
        if (dryRun) return dryRun(manifest, group, selectedCase, options, out, err);
        String profile = options.get("--profile");
        if (profile == null || profile.isBlank()) return AgentCliOutput.usage("run", "Missing required option: --profile", out, err);
        if (group) {
            GroupRun result = execution.runGroup(manifest, profile, root.resolve("target/regression").normalize(),
                    DriverDiagnostics.forSuite(root, options));
            return groupRun(result, out, err);
        }
        SuiteRuntimeResult result = execution.runLeaf(manifest, suite, profile, root.resolve("target/regression").normalize(),
                selectedCase, DriverDiagnostics.forSuite(root, options));
        return runtimeResult(result, out, err);
    }

    private int dryRun(Path manifest, boolean group, String selectedCase, Map<String, String> options,
            PrintStream out, PrintStream err) {
        if (group) {
            SuiteGroupValidation checked = validation.checkGroup(manifest, options.get("--profile"));
            Map<String, Object> data = groupData(checked, true);
            data.put("provider_runtime_invoked", false);
            return AgentCliOutput.emit("run", checked.valid() ? "dry_run_ready" : "blocked", data, checked.findings(),
                    Map.of(), Map.of(), false, checked.valid() ? 0 : 1, out, err);
        }
        DryRun dryRun = execution.dryRun(manifest, options.get("--profile"), selectedCase);
        boolean ready = dryRun.leaf().findings().isEmpty();
        Map<String, Object> data = validationData(dryRun.leaf());
        data.put("dry_run", true);
        data.put("selected_test_case", AgentCliOutput.text(selectedCase));
        data.put("provider_runtime_invoked", false);
        AgentCliOutput.BoundedMaps steps = dryRun.leaf().plan() != null
                ? AgentCliOutput.boundedSteps(v03Steps(dryRun.leaf().plan()))
                : dryRun.compatibility() != null
                        ? AgentCliOutput.boundedSteps(compatibilitySteps(dryRun.compatibility().plan()))
                        : new AgentCliOutput.BoundedMaps(List.of(), false);
        data.put("steps", steps.values());
        return AgentCliOutput.emit("run", ready ? "dry_run_ready" : "blocked", data, dryRun.leaf().findings(),
                Map.of(), Map.of(), steps.truncated(), ready ? 0 : 1, out, err);
    }

    private int runtimeResult(SuiteRuntimeResult result, PrintStream out, PrintStream err) {
        StatusCounts counts = execution.suiteRuntimeStatusCounts(result);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("suite_id", result.suiteId());
        data.put("batch_id", result.batchId());
        data.put("run_id", result.runId());
        data.put("test_case_id", result.testCaseId());
        data.put("test_count", result.testCount());
        data.put("passed_count", counts.passedCount());
        data.put("failed_count", counts.failedCount());
        data.put("profile", result.profile());
        data.put("provider_runtime_invoked", result.resultJson() != null);
        data.put("provider_runtime_executed", result.providerRuntimeExecuted());
        data.put("provider_ids", result.providerIds());
        data.put("provider_types", result.providerTypes());
        data.put("evidence_classification", result.evidenceClassification());
        AgentCliOutput.BoundedMaps cleanup = AgentCliOutput.cleanupFailures(result.resultJson());
        data.put("cleanup_failures", cleanup.values());
        Map<String, Object> artifacts = new LinkedHashMap<>();
        if (result.resultJson() != null) artifacts.put("result_json", AgentCliOutput.path(result.resultJson()));
        if (result.summaryJson() != null) artifacts.put("suite_summary_json", AgentCliOutput.path(result.summaryJson()));
        if (result.evidenceDir() != null) artifacts.put("evidence_dir", AgentCliOutput.path(result.evidenceDir()));
        Map<String, Object> failure = execution.failureDetails(result);
        return AgentCliOutput.emit("run", result.status(), data, result.findings(), artifacts,
                failure.isEmpty() ? Map.of() : AgentCliOutput.primaryFailure(failure),
                cleanup.truncated(), result.passed() ? 0 : 1, out, err);
    }

    private int groupRun(GroupRun result, PrintStream out, PrintStream err) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("suite_id", result.suiteId());
        data.put("batch_id", result.batchId());
        data.put("run_id", result.runId());
        data.put("profile", result.profile());
        data.put("test_count", result.testCount());
        data.put("passed_count", result.passed());
        data.put("failed_count", result.failed());
        data.put("expected_failure_count", result.expectedFailureCount());
        data.put("expected_failed_observed_count", result.expectedFailedObservedCount());
        Map<String, Object> artifacts = new LinkedHashMap<>();
        if (result.output() != null) {
            if (result.output().resultJson() != null) artifacts.put("result_json", AgentCliOutput.path(result.output().resultJson()));
            if (result.output().summaryJson() != null) artifacts.put("suite_summary_json", AgentCliOutput.path(result.output().summaryJson()));
            if (result.output().summaryYaml() != null) artifacts.put("suite_summary_yaml", AgentCliOutput.path(result.output().summaryYaml()));
        }
        return AgentCliOutput.emit("run", result.status(), data, result.findings(), artifacts, Map.of(), false,
                result.failed() == 0 && result.output() != null ? 0 : 1, out, err);
    }

    private Map<String, Object> validationData(Leaf leaf) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("suite_id", leaf.baseline().suiteId());
        data.put("plan_digest", leaf.plan() == null ? "" : leaf.plan().planDigest());
        data.put("profile", leaf.plan() == null ? "" : leaf.plan().profile());
        data.put("provider_instances_used", leaf.baseline().providerInstancesUsed());
        data.put("provider_types_used", leaf.baseline().providerTypesUsed());
        data.put("targets_used", leaf.baseline().targetsUsed());
        data.put("provider_contracts_used", leaf.baseline().providerContractsUsed());
        return data;
    }

    private Map<String, Object> groupData(SuiteGroupValidation group, boolean dryRun) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("suite_id", group.definition().suiteId());
        data.put("profile", group.definition().profile());
        data.put("test_count", group.definition().children().size());
        data.put("provider_instances_used", group.providerInstances());
        data.put("provider_types_used", group.providerTypes());
        List<Map<String, Object>> children = new ArrayList<>();
        for (SuiteGroupChild child : group.definition().children()) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", child.id());
            value.put("ref", child.ref());
            if (dryRun) value.put("profile", child.profile());
            value.put("expected_status", child.expectedStatus());
            children.add(value);
        }
        data.put("child_suites", children);
        return data;
    }

    private List<Map<String, Object>> v03Steps(V03ExecutionPlan plan) {
        List<Map<String, Object>> values = new ArrayList<>();
        for (V03CompiledTestCase test : plan.tests()) {
            addSteps(values, test.setup());
            addSteps(values, test.execute());
            addSteps(values, test.verify());
            addSteps(values, test.cleanup());
        }
        return values;
    }

    private void addSteps(List<Map<String, Object>> values, Iterable<V03ExecutionStep> steps) {
        for (V03ExecutionStep step : steps) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("test_case_id", step.testCaseId());
            value.put("kind", step.kind() == null ? "" : step.kind().name().toLowerCase(Locale.ROOT));
            value.put("phase", step.phase());
            value.put("id", step.id());
            value.put("target", step.target());
            value.put("provider_contract", step.providerContract());
            value.put("provider_type", step.providerType());
            value.put("runtime_mode", step.runtimeMode());
            value.put("profile", step.profile());
            value.put("operation", step.operation());
            values.add(value);
        }
    }

    private List<Map<String, Object>> compatibilitySteps(List<ResolvedTarget> targets) {
        List<Map<String, Object>> values = new ArrayList<>();
        for (ResolvedTarget target : targets) {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("test_case_id", target.testCaseId());
            value.put("target", target.target());
            value.put("provider_id", target.providerId());
            value.put("provider_type", target.providerType());
            value.put("profile", target.profile());
            value.put("runtime_mode", target.runtimeMode());
            value.put("provider_contract", target.providerContract());
            values.add(value);
        }
        return values;
    }
}
