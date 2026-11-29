# Authoring and Debugging Guide

This focused workflow covers suite creation, a fast authoring loop, failure explanation, and a read-only HTML evidence report. It does not replace the full user guide or provider contracts.

AI agents should use the [Agent CLI contract](agent-cli.md): `init-suite`, `validate`, and suite-mode `run` support a single versioned JSON response with bounded findings, failures, dry-run steps, and artifact references.

## 1. Create a suite from a fixed template

Bundled templates are available for `rest_client`, `cli_process`, and `jdbc`:

```bash
regress init-suite \
  --provider rest_client \
  --suite-id PAYMENT-REGRESSION \
  --out payment-regression
```

`--out` must identify a new directory. The command uses bundled resources and never overwrites existing work. The generated README contains the provider-specific next steps.

- REST and JDBC use executable local samples.
- CLI scaffolding retains executable/hash placeholders. It does not select or approve a host executable.
- Templates are starting artifacts, not product acceptance or provider approval.
- External Oracle, Db2 and MariaDB additionally need runner-provided drivers and independently reviewed SQL digest approvals.

## 2. Use the fast authoring/debugging loop

Run only the case being changed:

```bash
regress validate \
  --suite payment-regression/suite_manifest.yaml \
  --profile local_v03

regress run \
  --suite payment-regression/suite_manifest.yaml \
  --profile local_v03 \
  --dry-run

regress run \
  --suite payment-regression/suite_manifest.yaml \
  --profile local_v03 \
  --test-case <test_case_id>
```

Validation and dry-run expose the selected execution plan without invoking providers. The canonical result retains the plan digest. A single-case run must not execute unrelated cases.

For CLI templates, select `local_cli` instead of `local_v03` and complete the runner-owned executable review before execution.

## 3. Explain a failure without an external call

```bash
regress explain --failure-code JDBC_SQL_NOT_APPROVED
```

A known entry prints:

- `outcome`
- `meaning`
- `common_causes`
- `next_action`
- `reference`

A missing or malformed code returns usage exit `2`. An unknown code exits `1` and does not invent an explanation. The guide is checked into the application and calls neither an LLM nor an external service.

Shared validation findings preserve their existing fields. Where a guide entry exists, output additionally includes `meaning` and `reference` while retaining the finding's own `owner_action`.

## 4. Generate a read-only HTML report

```bash
regress report \
  --result <generated_result_json> \
  --format html \
  --out target/evidence-report.html
```

HTML requires a new output file at `--out`. Existing text, YAML and JSON behavior is unchanged.

The report contains:

- Primary failure, affected cases and cleanup failures as separate outcomes
- Guide meaning, next action and documentation reference for known failures
- Case outcomes and provider-step metadata
- Coverage when requested through the existing report contract
- Expected/actual and recorded diff summaries in a bounded, expandable view
- Available evidence links and execution metadata

The report is self-contained and uses no JavaScript or external assets. Content is HTML-escaped. Evidence references become links only when the target exists and remains under the canonical result directory. The output must not overwrite the source result or use a symbolic-link path.

Legacy results without an evidence index display `report_status: unindexed`. An invalid canonical result is not rendered. Evidence-invalid results may still produce a useful report, but the command exits non-zero and does not claim review readiness.

## 5. Use qa-agent only for proposals

The optional `qa-suite-authoring` skill follows this boundary:

```text
owner sources
  → qa-agent proposal with source refs and gaps
  → owner review
  → promote a separate execution copy
  → validate
  → dry-run
  → selected-case run
  → evidence review
```

The agent must not:

- Mark its own draft `active`
- Overwrite approved tests or expected results
- Fabricate approval metadata
- Enable compatibility mode
- Add provider permissions
- Print raw secrets
- Claim validation or execution that did not occur

See `agent-skills/qa-suite-authoring/SKILL.md` for the full input and output contract.

## Review checklist

- New suite was created in a new directory.
- Source refs and unresolved gaps are visible.
- Validate and dry-run refer to the same selected plan.
- Only the intended case ran during focused debugging.
- Expected/actual values are bounded and masked by the canonical pipeline.
- Primary failure remains distinguishable from cleanup failure.
- Unverified platforms and external environments are not presented as accepted.
