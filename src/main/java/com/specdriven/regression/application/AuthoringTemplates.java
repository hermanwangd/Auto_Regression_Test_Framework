package com.specdriven.regression.application;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Creates fixed, reviewed suite skeletons without interpreting commands or overwriting work. */
public final class AuthoringTemplates {
    private static final Pattern SUITE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{2,79}");
    private static final int MAX_RESOURCE_BYTES = 1024 * 1024;
    private static final Map<String, List<String>> FILES = Map.of(
            "rest_client", List.of(
                    "suite_manifest.yaml",
                    "env_profiles/local_v03.yaml",
                    "test_cases/payment_success.yaml",
                    "fixtures/payment_request.json",
                    "fixtures/wiremock/payment_success_stub.json",
                    "expected_results/payment_response.json"),
            "cli_process", List.of(
                    "suite_manifest.yaml",
                    "env_profiles/local_cli.yaml",
                    "test_cases/cli.yaml"),
            "jdbc", List.of(
                    "suite_manifest.yaml",
                    "env_profiles/local_v03.yaml",
                    "test_cases/order_query_success.yaml",
                    "fixtures/seed_order.sql",
                    "fixtures/cleanup_order.sql",
                    "queries/find_order_by_id.sql",
                    "expected_results/order_created.json"));

    public record InitResult(String provider, String suiteId, Path directory, int fileCount) {}

    public InitResult create(String provider, String requestedSuiteId, Path requestedDirectory) throws IOException {
        List<String> files = provider == null ? null : FILES.get(provider);
        if (files == null) throw new IllegalArgumentException("Use provider rest_client, cli_process or jdbc.");
        String suiteId = requestedSuiteId == null ? "NEW-REGRESSION-SUITE" : requestedSuiteId;
        if (!SUITE_ID.matcher(suiteId).matches()) {
            throw new IllegalArgumentException("Suite ID must start with a letter or digit and use only letters, digits, dot, underscore or dash.");
        }
        if (requestedDirectory == null) throw new IllegalArgumentException("Missing required option: --out");
        Path target = requestedDirectory.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null) throw new IllegalArgumentException("Output directory must have a parent directory.");
        Files.createDirectories(parent);
        try {
            Files.createDirectory(target);
        } catch (FileAlreadyExistsException occupied) {
            throw new IllegalArgumentException("Output directory already exists; choose a new directory.", occupied);
        }
        List<Path> created = new ArrayList<>();
        created.add(target);
        try {
            // Publish the manifest last so a reader cannot discover a half-written suite.
            for (String file : files) {
                if (!file.equals("suite_manifest.yaml")) writeTemplate(target, provider, file, suiteId, created);
            }
            writeNewFile(target.resolve("README.md"), instructions(provider, suiteId), created);
            writeTemplate(target, provider, "suite_manifest.yaml", suiteId, created);
            return new InitResult(provider, suiteId, target, files.size() + 1);
        } catch (IOException | RuntimeException failure) {
            for (int i = created.size() - 1; i >= 0; i--) {
                try {
                    Files.deleteIfExists(created.get(i));
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    private void writeTemplate(Path root, String provider, String file, String suiteId, List<Path> created) throws IOException {
        Path output = root.resolve(file);
        Path parent = root;
        for (Path part : root.relativize(output.getParent())) {
            parent = parent.resolve(part);
            if (!created.contains(parent)) {
                Files.createDirectory(parent);
                created.add(parent);
            }
        }
        String text = readResource("/authoring/" + provider + "/" + file).replace("__SUITE_ID__", suiteId);
        writeNewFile(output, text, created);
    }

    private static void writeNewFile(Path path, String text, List<Path> created) throws IOException {
        try (var out = Files.newBufferedWriter(path, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
            created.add(path);
            out.write(text);
        }
    }

    private static String readResource(String path) throws IOException {
        try (InputStream input = AuthoringTemplates.class.getResourceAsStream(path)) {
            if (input == null) throw new IOException("Missing bundled authoring template: " + path);
            byte[] bytes = input.readNBytes(MAX_RESOURCE_BYTES + 1);
            if (bytes.length > MAX_RESOURCE_BYTES) throw new IOException("Authoring template exceeds its size limit.");
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static String instructions(String provider, String suiteId) {
        String extra = switch (provider) {
            case "cli_process" -> "Replace the executable and executable_sha256 placeholders only after the runner reviews and pins the exact executable. Validate the template before requesting a reviewed handoff. Product execution is not approved by scaffolding.\n";
            case "jdbc" -> "The default profile uses local in-memory H2. External Oracle, Db2 and MariaDB require runner-provided drivers and independent SQL digest approvals.\n";
            default -> "The default profile starts a framework-managed local HTTP mock. Replace the sample request and expected response with reviewed product fixtures.\n";
        };
        return "# " + suiteId + "\n\n"
                + "Created from the fixed " + provider + " authoring template. This is a starting artifact, not product acceptance.\n\n"
                + extra + "\n```bash\n"
                + "regress validate --suite suite_manifest.yaml --profile "
                + ("cli_process".equals(provider) ? "local_cli" : "local_v03") + "\n"
                + "regress run --suite suite_manifest.yaml --profile "
                + ("cli_process".equals(provider) ? "local_cli" : "local_v03") + " --dry-run\n"
                + "```\n";
    }

}
