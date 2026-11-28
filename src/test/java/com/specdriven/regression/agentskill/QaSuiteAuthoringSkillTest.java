package com.specdriven.regression.agentskill;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class QaSuiteAuthoringSkillTest {
    private static final Path SKILL = Path.of("agent-skills/qa-suite-authoring/SKILL.md");

    @Test
    void draftWorkflowPreservesSourcesAndCannotApproveOrExecuteItself() throws IOException {
        assertThat(SKILL).exists();
        String content = Files.readString(SKILL);
        Map<String, Object> frontmatter = new Yaml().load(content.split("---", 3)[1]);
        assertThat(frontmatter).containsEntry("name", "qa-suite-authoring");
        assertThat(content)
                .contains("source_refs:")
                .contains("unresolved_gaps:")
                .contains("validation_status: not_run|passed|failed")
                .contains("Never overwrite approved tests")
                .contains("Set `status: draft` explicitly")
                .contains("Do not set `status: active`")
                .contains("Drafts must not bypass lifecycle gates")
                .contains("Never print raw secrets")
                .contains("does not promote tests, approve expected results, authorize providers, or approve a release");
    }
}
