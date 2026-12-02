package com.specdriven.regression.report;

import com.specdriven.regression.application.SuiteReporting;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.specdriven.regression.contract.v03.V03OutputRedactor;
import com.specdriven.regression.evidence.EvidenceHardeningService.EvidenceValidationResult;
import com.specdriven.regression.evidence.EvidenceHardeningService.IndexedEvidence;
import com.specdriven.regression.provider.ProviderDataYaml;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

/** Writes a self-contained, script-free view of an already validated canonical result. */
public final class HtmlReportWriter {

    private static final int MAX_VALUE_CHARS = 4096;
    private static final int MAX_ASSERTION_BYTES = 256 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    private HtmlReportWriter() {}

    public static void write(Path resultPath, SuiteReporting.Report observation, Path output) throws IOException {
        Path source = resultPath.toAbsolutePath().normalize();
        Path target = output.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null) throw new IllegalArgumentException("HTML output must have a parent directory.");
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(target.toString());
        }
        String html;
        if (observation.evidence() != null && !observation.evidence().maskingPassed()) {
            html = """
                    <!doctype html><html lang="en"><head><meta charset="utf-8">
                    <meta name="viewport" content="width=device-width, initial-scale=1">
                    <meta http-equiv="Content-Security-Policy" content="default-src 'none'; base-uri 'none'; form-action 'none'">
                    <title>Evidence masking failed</title></head><body>
                    <h1>Evidence masking failed</h1><p>Report details were withheld.
                    Correct the masking findings and regenerate the report.</p></body></html>
                    """;
        } else {
            Map<String, Object> document = map(new V03OutputRedactor().redactValue(observation.canonicalDocument()));
            html = render(source, document, observation, parent);
        }
        requireUnlinkedPath(parent);
        Files.createDirectories(parent);
        requireUnlinkedPath(parent);
        var writer = Files.newBufferedWriter(target, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try (writer) {
            writer.write(html);
        } catch (IOException incomplete) {
            Files.deleteIfExists(target);
            throw incomplete;
        }
    }

    private static void requireUnlinkedPath(Path path) {
        for (Path component = path; component != null; component = component.getParent()) {
            if (Files.isSymbolicLink(component)) {
                throw new IllegalArgumentException("HTML output must not use a symbolic-link path.");
            }
        }
    }

    private static String render(Path resultPath, Map<String, Object> document,
            SuiteReporting.Report observation, Path outputParent) {
        StringBuilder html = new StringBuilder();
        String suite = text(document.get("suite_id"));
        String run = text(document.get("run_id"));
        String status = text(document.get("status"));
        List<Map<String, Object>> tests = rows(document.get("test_results"));
        List<Map<String, Object>> steps = rows(document.get("steps"));
        if (steps.isEmpty()) steps = rows(document.get("step_results"));
        Map<String, IndexedEvidence> indexedFiles = indexedEvidence(observation.evidence());
        Map<String, Long> counts = counts(tests, document.get("test_count"));
        html.append("""
                <!doctype html>
                <html lang="zh-Hant">
                <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
                <meta name="referrer" content="no-referrer">
                <title>Regression Evidence Report — """)
                .append(escape(suite)).append("</title>\n<style>\n").append(CSS).append("\n</style>\n</head>\n<body>\n");
        html.append("<a class=\"skip\" href=\"#cases\">跳到測試案例</a>\n");
        html.append("<div class=\"layout\">\n<aside class=\"summary\" aria-label=\"執行摘要\">\n");
        html.append("<p class=\"product\">REGRESSION EVIDENCE</p>\n<h1>").append(escape(suite)).append("</h1>\n");
        html.append("<p class=\"run\">").append(escape(run)).append("</p>\n");
        html.append("<div class=\"verdict\">").append(badge(status)).append("</div>\n");
        html.append("<dl class=\"facts\">");
        fact(html, "Profile", document.get("profile"));
        fact(html, "Batch", document.get("batch_id"));
        fact(html, "Duration", duration(document.get("duration_ms")));
        fact(html, "Evidence", evidenceState(observation.evidence()));
        fact(html, "Masking", maskingState(observation.evidence()));
        fact(html, "Release evidence", text(document.getOrDefault("release_evidence_eligible",
                text(document.get("labels") instanceof Map<?, ?> labels
                        && Boolean.TRUE.equals(labels.get("downstream_release_evidence"))))));
        html.append("</dl>\n<nav aria-label=\"報告章節\"><a href=\"#failures\">失敗與風險</a>")
                .append("<a href=\"#cases\">測試案例</a><a href=\"#steps\">Provider steps</a>")
                .append("<a href=\"#evidence\">Evidence</a><a href=\"#execution\">執行資訊</a></nav>\n</aside>\n");
        html.append("<main>\n");
        html.append("<section id=\"failures\"><h2>失敗與風險</h2>\n");
        Map<String, Object> failure = map(document.get("failure"));
        boolean hasFailure = !failure.isEmpty() && (!text(failure.get("code")).isBlank() || "failed".equals(status));
        if (hasFailure) {
            html.append("<div class=\"failure\"><h3>Primary failure</h3><dl class=\"detail-grid\">");
            fact(html, "Code", failure.get("code"));
            fact(html, "Classification", failure.get("classification"));
            fact(html, "Reason", failure.get("reason"));
            fact(html, "Owner action", failure.get("owner_action"));
            FailureCodeGuide.find(text(failure.get("code"))).ifPresent(explanation -> {
                fact(html, "Meaning", explanation.meaning());
                fact(html, "Next action", explanation.nextAction());
                fact(html, "Reference", explanation.reference());
            });
            html.append("</dl></div>\n");
        } else {
            html.append("<p class=\"empty\">沒有 primary failure。這不代表未執行環境已獲驗證。</p>\n");
        }
        List<Map<String, Object>> failedTests = tests.stream()
                .filter(test -> List.of("failed", "blocked").contains(text(test.get("status")))).toList();
        if (!failedTests.isEmpty()) {
            html.append("<h3>Affected cases</h3><ul class=\"evidence-list\">");
            for (Map<String, Object> test : failedTests) {
                html.append("<li><code>").append(escape(text(test.get("test_case_id")))).append("</code> ")
                        .append(badge(text(test.get("status")))).append("</li>");
            }
            html.append("</ul>\n");
        }
        List<Map<String, Object>> cleanupFailures = rows(document.get("cleanup_failures"));
        if (cleanupFailures.isEmpty()) cleanupFailures = rows(failure.get("cleanup_failures"));
        Map<String, Object> legacyCleanup = map(failure.get("cleanup_failure"));
        if (cleanupFailures.isEmpty() && !legacyCleanup.isEmpty()) cleanupFailures = List.of(legacyCleanup);
        if (!cleanupFailures.isEmpty()) {
            Map<List<String>, String> cleanupStatuses = new LinkedHashMap<>();
            for (Map<String, Object> step : steps) {
                if ("cleanup".equals(step.get("phase"))) {
                    cleanupStatuses.put(List.of(text(step.get("test_case_id")), text(step.get("id"))),
                            text(step.get("status")));
                }
            }
            html.append("<h3>Cleanup failures（與 primary failure 分開）</h3><ul class=\"evidence-list\">");
            for (Map<String, Object> cleanup : cleanupFailures) {
                String recorded = cleanupStatuses.getOrDefault(
                        List.of(text(cleanup.get("test_case_id")), text(cleanup.get("step_id"))), "failed");
                html.append("<li>").append(badge(text(cleanup.getOrDefault("status", recorded))))
                        .append("<dl class=\"detail-grid\">");
                if (cleanup.containsKey("step_id")) fact(html, "Step", cleanup.get("step_id"));
                if (cleanup.containsKey("test_case_id")) fact(html, "Case", cleanup.get("test_case_id"));
                String code = firstText(cleanup, "failure_code", "code");
                fact(html, "Code", code);
                fact(html, "Reason", firstText(cleanup, "reason", "message"));
                if (cleanup.containsKey("owner_action")) fact(html, "Owner action", cleanup.get("owner_action"));
                FailureCodeGuide.find(code).ifPresent(explanation -> {
                    fact(html, "Meaning", explanation.meaning());
                    fact(html, "Next action", explanation.nextAction());
                    fact(html, "Reference", explanation.reference());
                });
                html.append("</dl></li>");
            }
            html.append("</ul>\n");
        }
        List<Map<String, Object>> failedVerifications = rows(document.get("verify_results")).stream()
                .filter(row -> "failed".equals(text(row.get("status")))).toList();
        if (!failedVerifications.isEmpty()) {
            html.append("<h3>Expected／actual（bounded view）</h3>");
            for (Map<String, Object> verification : failedVerifications) {
                Map<String, Object> details = new LinkedHashMap<>(assertionEvidence(
                        resultPath, observation.evidence(), indexedFiles, verification));
                details.putAll(verification);
                html.append("<details class=\"verification\"><summary>")
                        .append(escape(text(verification.get("id")))).append(" — ")
                        .append(escape(text(verification.get("type")))).append("</summary>\n");
                html.append("<dl class=\"detail-grid\">");
                fact(html, "Failure code", verification.get("failure_code"));
                fact(html, "Diff summary", firstText(details, "diff_summary", "diff", "failure_detail",
                        "evaluation_error", "reason", "summary", "message"));
                if (!text(details.get("expected_ref")).isBlank()) fact(html, "Expected reference", details.get("expected_ref"));
                if (!text(details.get("actual_ref")).isBlank()) fact(html, "Actual reference", details.get("actual_ref"));
                html.append("</dl>");
                valueBlock(html, "Expected", details, "expected", "expected_value", "expectedResult", "expected_result");
                valueBlock(html, "Actual", details, "actual", "masked_actual_sample", "actual_value", "actualResult", "actual_result");
                html.append("</details>\n");
            }
        }
        if (observation.coverage() != null) {
            html.append("<h3>Coverage</h3><dl class=\"detail-grid\">");
            fact(html, "Report status", observation.coverage().status());
            fact(html, "Requirements", metric(observation.coverage(), "requirements", "satisfied_percent"));
            fact(html, "Acceptance criteria", metric(observation.coverage(), "acceptance_criteria", "satisfied_percent"));
            html.append("</dl>\n");
        }
        html.append("</section>\n");
        html.append("<section class=\"overview\" aria-labelledby=\"overview-title\">\n")
                .append("<h2 id=\"overview-title\">執行概覽</h2><div class=\"counts\">");
        count(html, "Total", counts.get("total"), "neutral");
        count(html, "Passed", counts.get("passed"), "passed");
        count(html, "Failed", counts.get("failed"), "failed");
        count(html, "Blocked", counts.get("blocked"), "blocked");
        count(html, "Skipped", counts.get("skipped"), "skipped");
        count(html, "Not run", counts.get("not_run"), "neutral");
        html.append("</div></section>\n");

        html.append("<section id=\"cases\"><h2>測試案例</h2>\n");
        if (tests.isEmpty()) {
            html.append("<p class=\"empty\">沒有 case-level result rows。</p>\n");
        } else {
            html.append("<div class=\"table-wrap\"><table><thead><tr><th>Test case</th><th>Status</th><th>Profile</th><th>Providers</th></tr></thead><tbody>");
            Map<List<String>, LinkedHashSet<String>> providersByCase = new LinkedHashMap<>();
            for (Map<String, Object> provider : rows(document.get("provider_results"))) {
                String name = firstText(provider, "provider_id", "provider_type");
                if (!name.isBlank()) {
                    for (Object id : list(provider.get("test_case_ids"))) {
                        List<String> key = List.of(text(provider.get("suite_path")), text(id));
                        providersByCase.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(name);
                    }
                }
            }
            for (Map<String, Object> test : tests) {
                String providers = joinValues(test.get("provider_ids"));
                if (providers.isBlank()) {
                    var names = providersByCase.get(List.of(text(test.get("suite_path")), text(test.get("test_case_id"))));
                    if (names != null) providers = String.join(", ", names);
                }
                html.append("<tr><td data-label=\"Test case\" class=\"code\">").append(escape(text(test.get("test_case_id")))).append("</td><td data-label=\"Status\">")
                        .append(badge(text(test.get("status")))).append("</td><td data-label=\"Profile\">")
                        .append(escape(text(test.get("profile")))).append("</td><td data-label=\"Providers\">")
                        .append(escape(providers)).append("</td></tr>");
            }
            html.append("</tbody></table></div>\n");
        }
        html.append("</section>\n");

        html.append("<section id=\"steps\"><h2>Provider steps</h2>\n");
        if (steps.isEmpty()) {
            html.append("<p class=\"empty\">沒有 provider step metadata。</p>\n");
        } else {
            html.append("<div class=\"table-wrap\"><table><thead><tr><th>Case</th><th>Phase</th><th>Step</th><th>Target</th><th>Operation</th><th>Status</th><th>Duration</th></tr></thead><tbody>");
            for (Map<String, Object> step : steps) {
                html.append("<tr><td data-label=\"Case\">").append(escape(text(step.get("test_case_id"))))
                        .append("</td><td data-label=\"Phase\">").append(escape(text(step.get("phase"))))
                        .append("</td><td data-label=\"Step\" class=\"code\">").append(escape(text(step.get("id"))))
                        .append("</td><td data-label=\"Target\">").append(escape(text(step.get("target"))))
                        .append("</td><td data-label=\"Operation\">")
                        .append(escape(text(step.get("operation")))).append("</td><td data-label=\"Status\">")
                        .append(badge(text(step.get("status")))).append("</td><td data-label=\"Duration\">")
                        .append(escape(duration(step.get("duration_ms")))).append("</td></tr>");
            }
            html.append("</tbody></table></div>\n");
        }
        html.append("</section>\n");

        html.append("<section id=\"evidence\"><h2>Evidence</h2>\n");
        var evidence = new LinkedHashSet<String>();
        String index = text(document.get("evidence_index_ref"));
        if (!index.isBlank()) evidence.add(index);
        for (Object value : list(document.get("evidence_refs"))) {
            String ref = text(value);
            if (!ref.isBlank()) evidence.add(ref);
        }
        if (evidence.isEmpty()) {
            html.append("<p class=\"empty\">沒有 evidence references。</p>\n");
        } else {
            html.append("<ul class=\"evidence-list\">");
            for (String ref : evidence) {
                IndexedEvidence entry = indexedFiles.get(ref);
                Path base = entry == null ? resultPath.getParent() : observation.evidence().evidenceDir();
                String fileRef = entry == null ? ref : entry.filePath();
                html.append("<li>").append(link(ref, fileRef, base, resultPath, outputParent)).append("</li>\n");
            }
            html.append("</ul><p class=\"note\">只有實際存在且位於 canonical result 目錄內的檔案會顯示為連結。</p>\n");
        }
        html.append("</section>\n");

        html.append("<section id=\"execution\"><h2>執行資訊</h2><dl class=\"detail-grid\">");
        fact(html, "Started", document.get("start_time"));
        fact(html, "Finished", document.get("end_time"));
        fact(html, "Framework", document.get("framework_version"));
        fact(html, "DSL", document.get("dsl_version"));
        fact(html, "Evidence class", text(map(document.get("labels")).get("evidence_classification")));
        html.append("</dl></section>\n</main>\n</div>\n</body>\n</html>\n");
        return html.toString();
    }

    private static Map<String, Long> counts(List<Map<String, Object>> tests, Object declaredTotal) {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("total", declaredTotal instanceof Number number ? number.longValue() : (long) tests.size());
        for (String status : List.of("passed", "failed", "blocked", "skipped", "not_run")) counts.put(status, 0L);
        for (Map<String, Object> test : tests) {
            String status = text(test.get("status")).toLowerCase(Locale.ROOT).replace('-', '_');
            String key = switch (status) {
                case "passed" -> "passed";
                case "failed" -> "failed";
                case "blocked" -> "blocked";
                case "skipped" -> "skipped";
                default -> "not_run";
            };
            counts.compute(key, (ignored, value) -> value + 1);
        }
        return counts;
    }

    private static void count(StringBuilder html, String label, long value, String style) {
        html.append("<div class=\"count ").append(style).append("\"><strong>").append(value)
                .append("</strong><span>").append(label).append("</span></div>\n");
    }

    private static String badge(String status) {
        String normalized = text(status).toLowerCase(Locale.ROOT).replace('-', '_');
        String style = switch (normalized) {
            case "passed", "pass", "passed_with_failures" -> "passed";
            case "failed", "fail", "failure", "invalid" -> "failed";
            case "blocked" -> "blocked";
            case "skipped" -> "skipped";
            default -> "neutral";
        };
        return "<span class=\"status " + style + "\">" + escape(status.isBlank() ? "UNKNOWN" : status) + "</span>";
    }

    private static void fact(StringBuilder html, String label, Object value) {
        String text = text(value);
        html.append("<div><dt>").append(escape(label)).append("</dt><dd>")
                .append(escape(text.isBlank() ? "—" : text)).append("</dd></div>\n");
    }

    private static String metric(CanonicalCoverageReportResult coverage, String group, String name) {
        return coverage.document().at("/metrics/" + group + "/" + name).asText("—") + "%";
    }

    private static String duration(Object value) {
        return value instanceof Number number ? number.longValue() + " ms" : text(value);
    }

    private static String evidenceState(EvidenceValidationResult evidence) {
        if (evidence == null) return "NOT_INDEXED";
        return evidence.valid() ? "VALID" : "INVALID";
    }

    private static String maskingState(EvidenceValidationResult evidence) {
        if (evidence == null) return "NOT_INDEXED";
        return evidence.maskingPassed() ? "PASSED" : "FAILED";
    }

    private static String joinValues(Object value) {
        List<String> values = new ArrayList<>();
        for (Object item : list(value)) values.add(text(item));
        return String.join(", ", values);
    }

    private static Map<String, IndexedEvidence> indexedEvidence(EvidenceValidationResult evidence) {
        if (evidence == null || !evidence.valid() || !evidence.maskingPassed()) return Map.of();
        Map<String, IndexedEvidence> files = new LinkedHashMap<>();
        for (IndexedEvidence entry : evidence.indexedFiles()) {
            files.put(entry.id(), entry);
            files.put("evidence://" + entry.id(), entry);
            files.put(entry.filePath(), entry);
        }
        return files;
    }

    private static Map<String, Object> assertionEvidence(Path result, EvidenceValidationResult evidence,
            Map<String, IndexedEvidence> files, Map<String, Object> verification) {
        String ref = firstText(verification, "evidence_ref", "assertion_evidence_ref");
        IndexedEvidence entry = files.get(ref);
        if (entry == null || !"assertion_diff".equals(entry.type()) || !"failed".equals(entry.status())) return Map.of();
        if (verification.containsKey("test_case_id") && !entry.testCaseId().equals(verification.get("test_case_id"))) return Map.of();
        try {
            Path file = confinedFile(result, evidence.evidenceDir(), entry.filePath());
            byte[] bytes = readAssertion(file);
            Object parsed = file.toString().endsWith(".json") ? JSON.readValue(bytes, Object.class)
                    : ProviderDataYaml.createForAssertionEvidence().load(new String(bytes, StandardCharsets.UTF_8));
            Map<String, Object> fields = map(parsed);
            if (fields.containsKey("assertion_id") && !fields.get("assertion_id").equals(verification.get("id"))) return Map.of();
            Map<String, Object> details = new LinkedHashMap<>(map(new V03OutputRedactor().redactValue(fields)));
            IndexedEvidence diff = files.get(text(verification.get("diff_ref")));
            if (diff != null && "assertion_diff".equals(diff.type()) && diff.testCaseId().equals(entry.testCaseId())
                    && diff.filePath().endsWith(".diff")) {
                try {
                    byte[] recorded = readAssertion(confinedFile(result, evidence.evidenceDir(), diff.filePath()));
                    details.put("diff_summary", new V03OutputRedactor().redactMessage(new String(recorded, StandardCharsets.UTF_8)));
                } catch (IOException unavailable) {
                    // The recorded summary and masked actual sample remain available.
                }
            }
            return details;
        } catch (IOException | RuntimeException unavailable) {
            return Map.of();
        }
    }

    private static byte[] readAssertion(Path file) throws IOException {
        try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(MAX_ASSERTION_BYTES + 1);
            if (bytes.length > MAX_ASSERTION_BYTES) throw new IOException("Assertion preview exceeds the input limit");
            return bytes;
        }
    }

    private static Path confinedFile(Path result, Path base, String ref) throws IOException {
        if (ref.isBlank() || ref.contains("\\") || ref.chars().anyMatch(Character::isISOControl)
                || ref.matches("^[A-Za-z][A-Za-z0-9+.-]*:.*") || Path.of(ref).isAbsolute())
            throw new IOException("Invalid evidence reference");
        Path root = result.toRealPath().getParent();
        Path candidate = base.resolve(ref).toAbsolutePath().normalize();
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Evidence file is unavailable");
        Path real = candidate.toRealPath();
        if (!real.startsWith(root)) throw new IOException("Evidence lies outside the result directory");
        return real;
    }

    private static String link(String label, String fileRef, Path base, Path resultPath, Path outputParent) {
        String escaped = escape(label);
        try {
            Path file = confinedFile(resultPath, base, fileRef);
            Path relative = outputParent.toRealPath().relativize(file);
            StringJoiner href = new StringJoiner("/");
            for (Path segment : relative) {
                // Preserve the verified filename's Unicode spelling. A space in a URI path is %20.
                href.add(URLEncoder.encode(segment.toString(), StandardCharsets.UTF_8).replace("+", "%20"));
            }
            return "<a href=\"" + escape(href.toString()) + "\">" + escaped + "</a>";
        } catch (Exception unavailable) {
            return "<code>" + escaped + "</code>";
        }
    }

    private static void valueBlock(StringBuilder html, String label, Map<String, Object> fields, String... keys) {
        for (String key : keys) {
            if (fields.containsKey(key)) {
                html.append("<h4>").append(label).append("</h4><pre>")
                        .append(escape(bounded(fields.get(key)))).append("</pre>\n");
                return;
            }
        }
    }

    private static Object firstValue(Map<String, Object> document, String... keys) {
        for (String key : keys) if (document.containsKey(key)) return document.get(key);
        return null;
    }

    private static String firstText(Map<String, Object> document, String... keys) {
        Object value = firstValue(document, keys);
        return value == null ? "" : bounded(value);
    }

    private static String bounded(Object value) {
        String text;
        if (value instanceof String string) {
            text = string;
        } else {
            try {
                text = JSON.writeValueAsString(value);
            } catch (Exception error) {
                text = text(value);
            }
        }
        if (text.length() <= MAX_VALUE_CHARS) return text;
        return text.substring(0, MAX_VALUE_CHARS) + "\n… [truncated]";
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static List<Object> list(Object value) {
        return value instanceof List<?> values ? new ArrayList<>(values) : List.of();
    }

    private static List<Map<String, Object>> rows(Object value) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Object row : list(value)) {
            if (row instanceof Map<?, ?> map) {
                Map<String, Object> normalized = new LinkedHashMap<>();
                map.forEach((key, item) -> normalized.put(text(key), item));
                rows.add(normalized);
            }
        }
        return rows;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static final String CSS = """
        :root {
          --accent: #0064e6;
          --ink: #17202b;
          --muted: #526174;
          --line: #dce3ed;
          --page: #f7f9fc;
          --panel: #fff;
          --pass: #087a55;
          --fail: #bd2939;
          --blocked: #8a5a00;
          --skip: #526174;
        }
        * { box-sizing: border-box; }
        html { scroll-behavior: smooth; }
        body {
          margin: 0;
          background: var(--page);
          color: var(--ink);
          font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "PingFang TC", "Microsoft JhengHei", "Noto Sans CJK TC", sans-serif;
          font-size: 16px;
          line-height: 1.6;
        }
        .skip { position: absolute; left: 16px; top: -80px; padding: 12px; background: var(--panel); }
        .skip:focus { top: 16px; }
        .layout { display: grid; grid-template-columns: 280px minmax(0, 1fr); gap: 48px; max-width: 1440px; margin: 0 auto; padding: 40px 32px 64px; }
        .summary { align-self: start; position: sticky; top: 24px; border-top: 4px solid var(--accent); padding-top: 20px; }
        .product { color: var(--accent); font-size: 12px; font-weight: 700; letter-spacing: .12em; margin: 0 0 12px; }
        h1 { font-size: 30px; line-height: 1.2; overflow-wrap: anywhere; margin: 0; }
        h2 { font-size: 23px; line-height: 1.3; margin: 0 0 20px; }
        h3 { font-size: 17px; margin: 20px 0 12px; }
        .run { color: var(--muted); overflow-wrap: anywhere; margin: 10px 0 24px; }
        .verdict { margin-bottom: 24px; }
        .status { display: inline-block; border: 1px solid currentColor; border-radius: 4px; padding: 3px 8px; font-size: 12px; font-weight: 700; text-transform: uppercase; white-space: nowrap; }
        .status.passed { color: var(--pass); }
        .status.failed { color: var(--fail); }
        .status.blocked { color: var(--blocked); }
        .status.skipped { color: var(--skip); }
        .status.neutral { color: var(--muted); }
        dl { margin: 0; }
        .facts > div { border-top: 1px solid var(--line); padding: 9px 0; }
        dt { color: var(--muted); font-size: 12px; font-weight: 600; }
        dd { margin: 2px 0 0; overflow-wrap: anywhere; }
        nav { display: grid; gap: 4px; margin-top: 24px; }
        nav a { color: var(--accent); min-height: 44px; display: flex; align-items: center; text-decoration: none; border-top: 1px solid var(--line); }
        nav a:hover { text-decoration: underline; }
        a { color: var(--accent); overflow-wrap: anywhere; }
        a:focus-visible, summary:focus-visible { outline: 3px solid var(--accent); outline-offset: 4px; }
        main { min-width: 0; }
        section { border-top: 1px solid var(--line); padding: 32px 0; scroll-margin-top: 24px; }
        section.overview { border-top: 0; padding-top: 0; }
        .counts { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); border-top: 1px solid var(--line); border-bottom: 1px solid var(--line); }
        .count { padding: 20px 12px; border-right: 1px solid var(--line); }
        .count:last-child { border-right: 0; }
        .count strong { display: block; font-size: 30px; line-height: 1.2; }
        .count span { color: var(--muted); font-size: 12px; }
        .count.passed strong { color: var(--pass); }
        .count.failed strong { color: var(--fail); }
        .count.blocked strong { color: var(--blocked); }
        .count.skipped strong { color: var(--skip); }
        .failure { border-left: 4px solid var(--fail); padding-left: 20px; }
        .detail-grid { display: grid; grid-template-columns: 160px minmax(0, 1fr); gap: 10px 24px; }
        .detail-grid > div { display: contents; }
        .detail-grid dd { min-width: 0; }
        .table-wrap { overflow-x: auto; border-top: 1px solid var(--line); }
        table { border-collapse: collapse; width: 100%; min-width: 620px; }
        th, td { padding: 12px; border-bottom: 1px solid var(--line); text-align: left; vertical-align: top; }
        th { color: var(--muted); font-size: 12px; font-weight: 700; }
        td { overflow-wrap: anywhere; }
        .code, code { font-family: "SFMono-Regular", Consolas, "Liberation Mono", monospace; font-size: 13px; }
        .evidence-list { list-style: none; margin: 0; padding: 0; }
        .evidence-list li { min-height: 44px; padding: 10px 0; border-bottom: 1px solid var(--line); }
        .note, .empty { color: var(--muted); }
        .verification { border-top: 1px solid var(--line); padding: 8px 0; }
        .verification summary { min-height: 44px; display: flex; align-items: center; cursor: pointer; font-weight: 600; }
        pre { max-height: 320px; overflow: auto; white-space: pre-wrap; overflow-wrap: anywhere; border: 1px solid var(--line); padding: 12px; font-size: 13px; }
        @media (max-width: 1000px) {
          .layout { grid-template-columns: 1fr; gap: 24px; padding: 24px 20px 40px; }
          .summary { position: static; }
          .counts { grid-template-columns: repeat(3, minmax(0, 1fr)); }
          .count:nth-child(3) { border-right: 0; }
        }
        @media (max-width: 480px) {
          .counts { grid-template-columns: repeat(2, minmax(0, 1fr)); }
          .count:nth-child(3) { border-right: 1px solid var(--line); }
          .detail-grid { grid-template-columns: 1fr; gap: 2px; }
          .detail-grid > div { display: block; border-bottom: 1px solid var(--line); padding: 8px 0; }
        }
        @media (max-width: 600px) {
          .table-wrap { overflow: visible; }
          table { display: block; min-width: 0; }
          thead { display: none; }
          tbody, tr, td { display: block; }
          tr { padding: 12px 0; border-bottom: 1px solid var(--line); }
          td { display: grid; grid-template-columns: 110px minmax(0, 1fr); gap: 12px; border: 0; padding: 4px 0; }
          td::before { content: attr(data-label); color: var(--muted); font-size: 12px; font-weight: 600; }
        }
        @media (prefers-reduced-motion: reduce) { html { scroll-behavior: auto; } }
        @media print {
          body { background: #fff; font-size: 11pt; }
          .layout { display: block; max-width: none; padding: 0; }
          .summary { position: static; }
          nav, .skip { display: none; }
          .counts { grid-template-columns: repeat(6, 1fr); }
          section { break-inside: avoid; }
          a { color: var(--ink); text-decoration: none; }
          .table-wrap { overflow: visible; }
          table { min-width: 0; font-size: 9pt; }
        }
        """;
}
