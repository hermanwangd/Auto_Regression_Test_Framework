package com.specdriven.regression.report;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.specdriven.regression.application.AuthoringTemplates;
import com.specdriven.regression.application.SuiteReporting;
import com.specdriven.regression.cli.RegressionCommand;
import com.specdriven.regression.discovery.ReleasePackageService;
import com.specdriven.regression.productrepo.ProductRepoService;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HtmlReportCanonicalFailureTest {
    private static final Path LEGACY_RESULT =
            Path.of("samples/40-evidence-reporting/evidence_hardening/valid_result.json").toAbsolutePath();
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path temp;

    @BeforeEach
    void usePhysicalOutputDirectory() throws Exception {
        temp = temp.toRealPath();
    }

    @Test
    void reportsOperandsFromARealFailedJdbcAssertion() throws Exception {
        Path suite = temp.resolve("jdbc");
        new AuthoringTemplates().create("jdbc", "REPORT-JDBC", suite);
        Path testCase = suite.resolve("test_cases/order_query_success.yaml");
        Files.writeString(testCase, Files.readString(testCase).replace("expected: 1", "expected: 17"));

        String run = command(1, "run", "--suite", suite.resolve("suite_manifest.yaml").toString(), "--profile", "local_v03");
        String result = run.lines().filter(line -> line.startsWith("result_json: ")).findFirst().orElseThrow()
                .substring("result_json: ".length());
        var verification = JSON.readTree(Path.of(result).toFile()).path("verify_results").get(0);
        assertThat(verification.path("evidence_ref").asText()).endsWith(".yaml");
        assertThat(verification.has("expected")).isFalse();
        Path output = temp.resolve("report.html");
        command(0, "report", "--result", result, "--format", "html", "--out", output.toString());
        assertThat(Files.readString(output)).contains("one_order_found", "<h4>Expected</h4><pre>17</pre>",
                "<h4>Actual</h4><pre>1</pre>", "data-label=\"Target\">order_db</td>");
    }

    @Test
    void linksValidatedLegacyEvidenceIdsRelativeToTheReport() throws Exception {
        Path output = temp.resolve("index.html");
        command(0, "report", "--result", LEGACY_RESULT.toString(), "--format", "html", "--out", output.toString());
        Path evidence = LEGACY_RESULT.getParent().resolve("evidence/assertion_diff.json").toRealPath();
        URI link = evidenceLink(output, "assertion-diff-001");
        assertThat(link.isAbsolute()).isFalse();
        assertThat(Files.isSameFile(Path.of(output.toUri().resolve(link)), evidence)).isTrue();
    }

    @Test
    void unicodeLinkOpensTheExactEvidenceFileEvenWhenBothNormalizationsExist() throws Exception {
        // ZIP keeps the two file names distinct on Linux, macOS and Windows.
        try (var fs = FileSystems.newFileSystem(temp.resolve("evidence.zip"), Map.of("create", "true"))) {
            Path root = fs.getPath("/run");
            Path folder = Files.createDirectories(root.resolve("資料"));
            String name = "cafe\u0301 +#%26.txt";
            Files.writeString(folder.resolve(name), "original evidence");
            Files.writeString(folder.resolve("caf\u00e9 +#%26.txt"), "different evidence");
            Path result = Files.createFile(root.resolve("result.json"));
            Path report = Files.createDirectory(root.resolve("reports")).resolve("index.html");
            var observation = new SuiteReporting.Report(null, null, null, List.of(), Map.of(), null,
                    Map.of("evidence_refs", List.of("資料/" + name)));

            HtmlReportWriter.write(result, observation, report);

            URI link = evidenceLink(report, "資料/" + name);
            assertThat(link.getScheme()).isNull();
            assertThat(link.getRawAuthority()).isNull();
            assertThat(link.getRawQuery()).isNull();
            assertThat(link.getRawFragment()).isNull();
            assertThat(Files.readString(report.getParent().resolve(link.getPath()))).isEqualTo("original evidence");
            assertThat(link.getRawPath()).matches("[\\p{ASCII}]+").contains("%20", "%23", "%2526");
        }
    }

    private static URI evidenceLink(Path report, String label) throws IOException {
        var anchor = Pattern.compile("<a href=\"([^\"]+)\">" + Pattern.quote(label) + "</a>")
                .matcher(Files.readString(report));
        assertThat(anchor.find()).as("link for %s", label).isTrue();
        return URI.create(anchor.group(1));
    }

    @Test
    void displaysLegacyCleanupAndBlockedCaseSeparatelyFromPrimary() throws Exception {
        ObjectNode result = (ObjectNode) JSON.readTree(LEGACY_RESULT.toFile());
        result.putNull("evidence_index_ref");
        result.put("status", "blocked");
        ((ObjectNode) result.withArray("test_results").get(0)).put("status", "blocked");
        ObjectNode primary = result.putObject("failure").put("code", "PROVIDER_UNAVAILABLE")
                .put("reason", "Primary endpoint unavailable");
        primary.putObject("cleanup_failure").put("code", "PROVIDER_TIMEOUT")
                .put("reason", "Teardown timed out").put("owner_action", "Check teardown logs");
        Path input = temp.resolve("result.json");
        JSON.writeValue(input.toFile(), result);
        Path output = temp.resolve("cleanup.html");
        command(0, "report", "--result", input.toString(), "--format", "html", "--out", output.toString());
        String html = Files.readString(output);
        assertThat(html).contains("Primary endpoint unavailable", "Affected cases", "Cleanup failures", "Teardown timed out",
                "Check teardown logs", "Check provider health and timing evidence");
        assertThat(html.indexOf("Primary endpoint unavailable")).isLessThan(html.indexOf("Teardown timed out"));
    }

    private String command(int expectedExit, String name, String... options) throws Exception {
        List<String> args = new ArrayList<>(List.of(name, "--root", temp.toRealPath().toString()));
        args.addAll(List.of(options));
        var output = new ByteArrayOutputStream();
        try (var stream = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            int exit = new RegressionCommand(new ProductRepoService(), new ReleasePackageService())
                    .execute(args.toArray(String[]::new), stream, stream);
            assertThat(exit).as(output.toString(StandardCharsets.UTF_8)).isEqualTo(expectedExit);
        }
        return output.toString(StandardCharsets.UTF_8);
    }
}
