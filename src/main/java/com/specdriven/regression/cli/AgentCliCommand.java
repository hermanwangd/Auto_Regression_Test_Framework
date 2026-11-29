package com.specdriven.regression.cli;

import com.specdriven.regression.application.AuthoringTemplates;
import com.specdriven.regression.application.AuthoringTemplates.InitResult;
import com.specdriven.regression.application.SuiteExecution;
import com.specdriven.regression.application.SuiteExecution.DryRun;
import com.specdriven.regression.application.SuiteExecution.GroupRun;
import com.specdriven.regression.application.SuiteExecution.StatusCounts;
import com.specdriven.regression.application.SuiteExecution.SuiteGroupChildResult;
import com.specdriven.regression.application.SuiteExecution.SuiteRuntimeResult;
import com.specdriven.regression.application.SuiteValidation;
import com.specdriven.regression.application.SuiteValidation.Leaf;
import com.specdriven.regression.application.SuiteValidation.SuiteGroupChild;
import com.specdriven.regression.application.SuiteValidation.SuiteGroupValidation;
import com.specdriven.regression.contract.ContractBaselineService.ContractFinding;
import com.specdriven.regression.contract.ContractBaselineService.ResolvedTarget;
import com.specdriven.regression.contract.v03.V03ExecutionStep;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** Agent-only JSON command path; existing human and legacy report output remains unchanged. */
final class AgentCliCommand {
    private static final Set<String> COMMANDS = Set.of("validate", "run", "init-suite");

    private final SuiteValidation validation;
    private final Supplier<SuiteExecution> execution;

    AgentCliCommand(SuiteValidation validation, Supplier<SuiteExecution> execution) {
        this.validation = validation;
        this.execution = execution;
    }

    static boolean requestsJson(String command, String[] args) {
        if (!COMMANDS.contains(command)) return false;
        for (int i = 1; i < args.length; i++) {
            if ("--format=json".equals(args[i]) ||
                    ("--format".equals(args[i]) && i + 1 < args.length && "json".equals(args[i + 1]))) return true;
        }
        return false;
    }

    int execute(String command, String[] args, PrintStream out, PrintStream err) {
        Map<String, String> options;
        Path root;
        try {
            options = parseArguments(command, args);
            root = Path.of(options.getOrDefault("--root", "."));
            for (String pathOption : List.of("--suite", "--out")) {
                if (options.containsKey(pathOption)) root.resolve(options.get(pathOption));
            }
        } catch (java.nio.file.InvalidPathException error) {
            return AgentCliOutput.usage(command, "Invalid path in the invocation.", out, err);
        } catch (IllegalArgumentException error) {
            return AgentCliOutput.usage(command, error.getMessage(), out, err);
        }
        try {
            return switch (command) {
                case "validate" -> validate(root, options, out, err);
                case "init-suite" -> initSuite(root, options, out, err);
                case "run" -> run(root, options, out, err);
                default -> throw new IllegalArgumentException("Unsupported agent command");
            };
        } catch (RuntimeException error) {
            // Execution may already have performed I/O. Keep exception text out of the agent envelope.
            return AgentCliOutput.failure(command, "failed", "AGENT_COMMAND_FAILED", "FRAMEWORK_ERROR",
                    "The command could not complete.",
                    "Inspect existing run artifacts before retrying any provider operation.", 1, out, err);
        }
    }

    private Map<String, String> parseArguments(String command, String[] args) {
        Set<String> allowed = new HashSet<>(Set.of("--root", "--format"));
        switch (command) {
            case "init-suite" -> allowed.addAll(List.of("--provider", "--out", "--suite-id"));
            case "validate" -> allowed.addAll(List.of("--suite", "--profile"));
            case "run" -> allowed.addAll(List.of("--suite", "--profile", "--dry-run", "--test-case", "--driver-path", "--driver-dir"));
            default -> throw new IllegalArgumentException("Unsupported agent command.");
        }
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String argument = args[i];
            int separator = argument.indexOf('=');
            String name = separator < 0 ? argument : argument.substring(0, separator);
            if (!allowed.contains(name)) throw new IllegalArgumentException("Unsupported argument for this command.");
            if (!"--driver-path".equals(name) && options.containsKey(name)) {
                throw new IllegalArgumentException("Specify " + name + " only once.");
            }
            String value;
            if ("--dry-run".equals(name)) {
                if (separator >= 0) throw new IllegalArgumentException("--dry-run takes no value.");
                value = "true";
            } else if (separator >= 0) {
                value = argument.substring(separator + 1);
            } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                value = args[++i];
            } else {
                throw new IllegalArgumentException("Missing value for " + name + ".");
            }
            if (value.isBlank()) throw new IllegalArgumentException("Missing value for " + name + ".");
            if ("--driver-path".equals(name)) options.merge(name, value, (a, b) -> a + java.io.File.pathSeparator + b);
            else options.put(name, value);
        }
        return options;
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

    private int run(Path root, Map<String, String> options, PrintStream out, PrintStream err) {
        String suite = options.get("--suite");
        if (suite == null || suite.isBlank()) return AgentCliOutput.usage("run", "Missing required option: --suite", out, err);
        String selectedCase = options.get("--test-case");
        Path manifest = root.resolve(suite).normalize();
        boolean group = validation.isSuiteGroupManifest(manifest);
        if (group && selectedCase != null) return AgentCliOutput.usage("run", "Use --test-case with a v0.3 leaf suite manifest.", out, err);
        boolean dryRun = options.containsKey("--dry-run");
        if (execution.get().reviewedRouteBlocked(root, suite, options.get("--profile"), false, dryRun)) {
            return AgentCliOutput.failure("run", "blocked", "REVIEWED_HANDOFF_REQUIRED", "REVIEW_REQUIRED",
                    "The invocation requires a separately reviewed handoff.",
                    "Prepare and pin the reviewed v0.3 leaf, selected profile and product_test policy; do not retry provider execution.",
                    1, out, err);
        }
        if (dryRun) return dryRun(manifest, group, selectedCase, options, out, err);
        String profile = options.get("--profile");
        if (profile == null || profile.isBlank()) return AgentCliOutput.usage("run", "Missing required option: --profile", out, err);
        if (group) {
            GroupRun result = execution.get().runGroup(manifest, profile, root.resolve("target/regression").normalize(),
                    DriverDiagnostics.forSuite(root, options));
            return groupRun(result, out, err);
        }
        SuiteRuntimeResult result = execution.get().runLeaf(manifest, suite, profile, root.resolve("target/regression").normalize(),
                selectedCase, DriverDiagnostics.forSuite(root, options));
        return runtimeResult(result, out, err);
    }

    private int dryRun(Path manifest, boolean group, String selectedCase, Map<String, String> options,
            PrintStream out, PrintStream err) {
        Map<String, Object> data;
        List<ContractFinding> findings = new ArrayList<>();
        List<Map<String, Object>> steps = new ArrayList<>();
        if (group) {
            SuiteGroupValidation checked = validation.checkGroup(manifest, options.get("--profile"));
            data = groupData(checked, true);
            findings.addAll(checked.findings());
            if (checked.valid()) {
                for (SuiteGroupChild child : checked.definition().children()) {
                    DryRun dryRun = execution.get().dryRun(child.suiteManifest(), child.profile(), null);
                    findings.addAll(dryRun.leaf().findings());
                    addPlanSteps(steps, dryRun, child.id());
                }
            }
        } else {
            DryRun dryRun = execution.get().dryRun(manifest, options.get("--profile"), selectedCase);
            data = validationData(dryRun.leaf());
            findings.addAll(dryRun.leaf().findings());
            addPlanSteps(steps, dryRun, null);
        }
        data.put("dry_run", true);
        data.put("selected_test_case", AgentCliOutput.text(selectedCase));
        data.put("provider_runtime_invoked", false);
        AgentCliOutput.BoundedMaps bounded = AgentCliOutput.boundedSteps(steps);
        data.put("steps", bounded.values());
        boolean ready = findings.isEmpty();
        return AgentCliOutput.emit("run", ready ? "dry_run_ready" : "blocked", data, findings,
                Map.of(), Map.of(), bounded.truncated(), ready ? 0 : 1, out, err);
    }

    private int runtimeResult(SuiteRuntimeResult result, PrintStream out, PrintStream err) {
        StatusCounts counts = execution.get().suiteRuntimeStatusCounts(result);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("suite_id", result.suiteId());
        data.put("batch_id", result.batchId());
        data.put("run_id", result.runId());
        data.put("test_case_id", result.testCaseId());
        data.put("test_count", result.testCount());
        data.put("passed_count", counts.passedCount());
        data.put("failed_count", counts.failedCount());
        data.put("profile", result.profile());
        data.put("provider_runtime_invoked", result.providerRuntimeExecuted());
        data.put("provider_runtime_executed", result.providerRuntimeExecuted());
        data.put("provider_ids", result.providerIds());
        data.put("provider_types", result.providerTypes());
        data.put("evidence_classification", result.evidenceClassification());
        var diagnostics = AgentCliOutput.runtimeDiagnostics(result.resultJson());
        AgentCliOutput.BoundedMaps cleanup = diagnostics.cleanupFailures();
        data.put("cleanup_failures", cleanup.values());
        Map<String, Object> artifacts = new LinkedHashMap<>();
        if (result.resultJson() != null) artifacts.put("result_json", AgentCliOutput.path(result.resultJson()));
        if (result.summaryJson() != null) artifacts.put("suite_summary_json", AgentCliOutput.path(result.summaryJson()));
        if (result.evidenceDir() != null) artifacts.put("evidence_dir", AgentCliOutput.path(result.evidenceDir()));
        boolean safe = diagnostics.readable() && !diagnostics.maskingFailed();
        boolean passed = safe && result.passed();
        return AgentCliOutput.emit("run", safe ? result.status() : "failed", data, safe ? result.findings() : List.of(),
                artifacts, passed ? Map.of() : diagnostics.primaryFailure(), cleanup.truncated(), passed ? 0 : 1, out, err);
    }

    private int groupRun(GroupRun result, PrintStream out, PrintStream err) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("suite_id", result.suiteId());
        data.put("batch_id", AgentCliOutput.text(result.batchId()));
        data.put("run_id", AgentCliOutput.text(result.runId()));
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
        boolean executed = result.children().stream().anyMatch(SuiteGroupChildResult::providerRuntimeExecuted);
        data.put("provider_runtime_invoked", executed);
        data.put("provider_runtime_executed", executed);
        data.put("observed_status", result.status());

        var aggregate = AgentCliOutput.runtimeDiagnostics(result.output() == null ? null : result.output().resultJson());
        Map<String, Object> primary = Map.of();
        List<Map<String, Object>> cleanup = new ArrayList<>();
        boolean truncated = false;
        boolean safe = aggregate.readable() && !aggregate.maskingFailed();
        for (SuiteGroupChildResult child : result.children()) {
            var diagnostic = AgentCliOutput.runtimeDiagnostics(child.resultJson());
            if (!diagnostic.readable() || diagnostic.maskingFailed()) {
                primary = diagnostic.primaryFailure();
                safe = false;
                break;
            }
            if (!child.passed() && primary.isEmpty()) {
                primary = diagnostic.primaryFailure();
                if (primary.isEmpty() && "passed".equals(child.observedStatus())) {
                    primary = AgentCliOutput.primaryFailure("EXPECTED_CHILD_FAILURE_MISSING", "VERIFICATION_ERROR",
                            "A child suite expected to fail passed.", "Review the expected status and child suite evidence.");
                }
            }
            for (Map<String, Object> entry : diagnostic.cleanupFailures().values()) {
                if (cleanup.size() == AgentCliOutput.MAX_CLEANUP_FAILURES) {
                    truncated = true;
                    break;
                }
                Map<String, Object> scoped = new LinkedHashMap<>(entry);
                scoped.put("child_id", child.id());
                cleanup.add(scoped);
            }
            truncated |= diagnostic.cleanupFailures().truncated();
        }
        boolean aggregationFailed = "SUITE_AGGREGATION_FAILED".equals(aggregate.primaryFailure().get("failure_code"));
        if (!aggregate.readable() || aggregate.maskingFailed() || (aggregationFailed && primary.isEmpty())) {
            primary = aggregate.primaryFailure();
        }
        boolean passed = safe && result.output() != null && result.failed() == 0 && !aggregationFailed;
        if (!passed && primary.isEmpty() && result.findings().isEmpty()) primary = aggregate.primaryFailure();
        data.put("cleanup_failures", safe ? cleanup : List.of());
        String status = passed ? "passed" : "failed";
        if (safe && "blocked".equals(result.status())) status = "blocked";
        return AgentCliOutput.emit("run", status, data, safe ? result.findings() : List.of(), artifacts,
                passed ? Map.of() : primary, truncated, passed ? 0 : 1, out, err);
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

    private void addPlanSteps(List<Map<String, Object>> values, DryRun dryRun, String childId) {
        // One extra entry detects overflow without materializing the rest of a large plan.
        int remaining = AgentCliOutput.MAX_STEPS + 1 - values.size();
        if (remaining == 0) return;
        Stream<Map<String, Object>> steps;
        if (dryRun.leaf().plan() != null) {
            steps = dryRun.leaf().plan().tests().stream()
                    .flatMap(test -> Stream.of(test.setup(), test.execute(), test.verify(), test.cleanup()))
                    .flatMap(List::stream).limit(remaining).map(this::logicalStep);
        } else if (dryRun.compatibility() != null) {
            steps = dryRun.compatibility().plan().stream().limit(remaining).map(this::compatibilityStep);
        } else {
            return;
        }
        steps.forEachOrdered(step -> {
            if (childId != null) step.put("child_id", childId);
            values.add(step);
        });
    }

    private Map<String, Object> logicalStep(V03ExecutionStep step) {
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
        return value;
    }

    private Map<String, Object> compatibilityStep(ResolvedTarget target) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("test_case_id", target.testCaseId());
        value.put("target", target.target());
        value.put("provider_id", target.providerId());
        value.put("provider_type", target.providerType());
        value.put("profile", target.profile());
        value.put("runtime_mode", target.runtimeMode());
        value.put("provider_contract", target.providerContract());
        return value;
    }
}
