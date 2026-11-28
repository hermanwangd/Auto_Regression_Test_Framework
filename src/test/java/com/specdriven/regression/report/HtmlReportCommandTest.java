package com.specdriven.regression.report;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.specdriven.regression.cli.RegressionCommand;
import com.specdriven.regression.discovery.ReleasePackageService;
import com.specdriven.regression.productrepo.ProductRepoService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HtmlReportCommandTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path VALID_RESULT = Path.of("samples/40-evidence-reporting/evidence_hardening/valid_result.json");

    @TempDir
    Path tempDir;

    @BeforeEach
    void usePhysicalTempDirectory() throws IOException {
        tempDir = tempDir.toRealPath();
    }

    @Test
    void validResultProducesSelfContainedHtmlReport() throws Exception {
        Path report = tempDir.resolve("reports/evidence.html");

        CommandResult result = execute("report", "--result", VALID_RESULT.toString(), "--format", "html",
                "--out", report.toString());

        assertThat(result.exit()).as(result.stderr() + result.stdout()).isZero();
        assertThat(result.stdout()).contains("html_report: " + report).contains("report_status: review_ready");
        String html = Files.readString(report);
        assertThat(html)
                .contains("<meta name=\"viewport\"")
                .contains("Content-Security-Policy")
                .contains("EVIDENCE-HARDENING-v0.2")
                .contains("RUN-EVIDENCE-001")
                .contains("測試案例")
                .contains("Provider steps")
                .contains("Evidence")
                .contains("Passed")
                .doesNotContain("<script")
                .doesNotContain("https://");
    }

    @Test
    void htmlFormatRequiresAnOutputPath() {
        CommandResult result = execute("report", "--result", VALID_RESULT.toString(), "--format", "html");

        assertThat(result.exit()).isEqualTo(2);
        assertThat(result.stderr()).contains("Missing required option: --out");
        assertThat(result.stdout()).isBlank();
    }

    @Test
    void invalidCanonicalResultDoesNotProduceHtml() throws Exception {
        Path malformed = Files.writeString(tempDir.resolve("malformed.json"), "{");
        Path report = tempDir.resolve("invalid.html");

        CommandResult result = execute("report", "--result", malformed.toString(), "--format", "html",
                "--out", report.toString());

        assertThat(result.exit()).isEqualTo(1);
        assertThat(report).doesNotExist();
    }

    @Test
    void reportEscapesHostileTextAndHasNoExecutableScript() throws Exception {
        Path resultJson = mutableResult("hostile");
        ObjectNode document = (ObjectNode) JSON.readTree(resultJson.toFile());
        document.putNull("evidence_index_ref");
        String hostile = "CASE</td><script>alert('x')</script>";
        document.put("test_case_id", hostile);
        document.withArray("test_results").forEach(row -> ((ObjectNode) row).put("test_case_id", hostile));
        JSON.writeValue(resultJson.toFile(), document);
        Path report = tempDir.resolve("hostile.html");

        CommandResult result = execute("report", "--result", resultJson.toString(), "--format", "html",
                "--out", report.toString());

        assertThat(result.exit()).as(result.stderr() + result.stdout()).isZero();
        String html = Files.readString(report);
        assertThat(html)
                .contains("CASE&lt;/td&gt;&lt;script&gt;alert(&#39;x&#39;)&lt;/script&gt;")
                .doesNotContain("<script")
                .doesNotContain("alert('x')");
    }

    @Test
    void onlyExistingFilesUnderTheResultDirectoryBecomeLinks() throws Exception {
        Path resultJson = mutableResult("links");
        Path resultRoot = resultJson.getParent();
        Files.writeString(resultRoot.resolve("inside.txt"), "safe evidence");
        Files.writeString(tempDir.resolve("outside.txt"), "outside evidence");
        ObjectNode document = (ObjectNode) JSON.readTree(resultJson.toFile());
        document.putNull("evidence_index_ref");
        document.putArray("evidence_refs").add("inside.txt").add("../outside.txt").add("javascript:alert(1)");
        JSON.writeValue(resultJson.toFile(), document);
        Path report = resultRoot.resolve("links.html");

        CommandResult result = execute("report", "--result", resultJson.toString(), "--format", "html",
                "--out", report.toString());

        assertThat(result.exit()).as(result.stderr() + result.stdout()).isZero();
        String html = Files.readString(report);
        assertThat(html).contains("href=\"inside.txt\"");
        assertThat(html).doesNotContain("href=\"../outside.txt\"");
        assertThat(html).doesNotContain("href=\"javascript:");
        assertThat(html).contains("<code>../outside.txt</code>", "<code>javascript:alert(1)</code>");
    }

    @Test
    void htmlOutputCannotOverwriteCanonicalResult() throws Exception {
        Path resultJson = mutableResult("overwrite");
        String before = Files.readString(resultJson);

        CommandResult result = execute("report", "--result", resultJson.toString(), "--format", "html",
                "--out", resultJson.toString());

        assertThat(result.exit()).isEqualTo(1);
        assertThat(result.stderr()).contains("html_report_status: failed");
        assertThat(Files.readString(resultJson)).isEqualTo(before);
    }

    @Test
    void failureSectionAppearsBeforeOverviewAndIncludesGuidance() throws Exception {
        Path resultJson = mutableResult("failed");
        ObjectNode document = (ObjectNode) JSON.readTree(resultJson.toFile());
        document.put("status", "failed");
        document.putNull("evidence_index_ref");
        document.withArray("test_results").forEach(row -> ((ObjectNode) row).put("status", "failed"));
        document.putObject("failure")
                .put("code", "ASSERTION_FAILED")
                .put("classification", "VERIFICATION_FAILED")
                .put("reason", "Expected output differs")
                .put("owner_action", "Review the expected result");
        document.withArray("verify_results").addObject()
                .put("id", "payload_check")
                .put("type", "json_match")
                .put("status", "failed")
                .put("failure_code", "ASSERTION_FAILED")
                .put("diff_summary", "status differs")
                .put("expected", "A".repeat(5000))
                .put("actual", "</pre><script>alert('x')</script>");
        JSON.writeValue(resultJson.toFile(), document);
        Path report = tempDir.resolve("failed.html");

        CommandResult result = execute("report", "--result", resultJson.toString(), "--format", "html",
                "--out", report.toString());

        assertThat(result.exit()).as(result.stderr() + result.stdout()).isZero();
        assertThat(result.stdout()).contains("report_status: unindexed");
        String html = Files.readString(report);
        assertThat(html.indexOf("id=\"failures\"")).isLessThan(html.indexOf("class=\"overview\""));
        assertThat(html)
                .contains("ASSERTION_FAILED")
                .contains("Expected output differs")
                .contains("Affected cases")
                .contains("Compare the bounded expected/actual evidence")
                .contains("Reference")
                .contains("docs/09-operations/test_framework_user_guide.md")
                .contains("Expected／actual（bounded view）")
                .contains("payload_check")
                .contains("status differs")
                .contains("… [truncated]")
                .doesNotContain("<script");
    }

    @Test
    void validResultKeepsFailureSectionBeforeOverview() throws Exception {
        Path report = tempDir.resolve("ordering.html");

        CommandResult result = execute("report", "--result", VALID_RESULT.toString(), "--format", "html",
                "--out", report.toString());

        assertThat(result.exit()).isZero();
        String html = Files.readString(report);
        assertThat(html.indexOf("id=\"failures\"")).isLessThan(html.indexOf("class=\"overview\""));
        assertThat(html.indexOf("class=\"overview\"")).isLessThan(html.indexOf("id=\"cases\""));
    }

    private Path mutableResult(String name) throws IOException {
        Path directory = Files.createDirectories(tempDir.resolve(name));
        Path result = directory.resolve("result.json");
        Files.copy(VALID_RESULT, result);
        return result;
    }

    private CommandResult execute(String... args) {
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int exit = new RegressionCommand(new ProductRepoService(), new ReleasePackageService())
                .execute(args, new PrintStream(stdout, true, StandardCharsets.UTF_8),
                        new PrintStream(stderr, true, StandardCharsets.UTF_8));
        return new CommandResult(exit, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8));
    }

    private record CommandResult(int exit, String stdout, String stderr) {}
}
