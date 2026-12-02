# S6c: qualification-pair harness and rubric v2 scoring (dev)

2026-12-01 (fast track; the decisions doc is frozen with gate B). From the
planner to the dev agent (Codex). If Codex runs out of
usage, a fresh Opus dev agent finishes this task from the partial diff
(`planning/agents/CODEX_DEV_WORKFLOW.md`, "Usage-limit fallback").

**Authorization:** the user asked for S6c, before semantic recall, on
2026-11-24. This round is **host work only**. Start only after the user has
frozen [../../P2_S6C_DECISIONS_V1.md](../../P2_S6C_DECISIONS_V1.md) (done
2026-12-01). There
is no device or emulator run, adb is never invoked, and there are no commits
and no network access.

## Read first

1. `AGENTS.md` (it overrides everything below), then
   [../DEV_AGENT_BRIEF.md](../DEV_AGENT_BRIEF.md): boundaries and the handback
   format.
2. [../../P2_S6C_DECISIONS_V1.md](../../P2_S6C_DECISIONS_V1.md): rubric v2,
   run conditions, scoring and the promotion rule. These are binding.
3. For context, how S6b built the candidate harness:
   [S6B_REFUSAL_FIX_DEV_HANDOFF.md](S6B_REFUSAL_FIX_DEV_HANDOFF.md),
   [S6B_PAIR_RUN_DEV_HANDOFF.md](S6B_PAIR_RUN_DEV_HANDOFF.md) and
   [S6B_MONITOR_STOP_INTENT_DEV_HANDOFF.md](S6B_MONITOR_STOP_INTENT_DEV_HANDOFF.md).
4. Skills under `~/.codex/skills/`: `kotlin-project-feature-implementation`,
   `kotlin-testing-kmp`, `bash-defensive-patterns`. Report any that are
   missing.

## Exposure rule

**Do not open `planning/fixtures/answer-quality-v2/`.** It is written in
parallel by a separate, unexposed agent, and you may see it appear. The dev
agent must stay unexposed to held-out items. All tests use synthetic
stand-in fixtures created in temporary directories. Do not create, rename or
symlink that folder.

## Part A: frozen qualification candidates `q1`

Create `planning/fixtures/grounded-prompt-candidates-q1/`:
- `candidates.json` holds exactly two entries, `v1` then `exact-fixed`. Each
  is **byte-identical in its text fields** to its r2 entry, with
  `purpose: "qualification"` and `sourceRound: "r2"`.
- A lock in the r2 style, plus `candidateAssets/` links to the source r2 (and
  through it r1) files, so the asset gate can verify the provenance chain.
- Validation fails if any q1 text hash differs from r2's, or if q1 has any
  entry count or order other than [v1, exact-fixed].

## Part B: scorer (`scripts/answer-quality.mjs`)

1. **Fixture `answer-quality-v2` by name.**
   - 82 items: 30/10/10, 8/8/4, 6/6, **no tuning set**, ordinary subset 20.
   - The same item rules as v1.
   - `validate answer-quality-v2` also runs the finite disjointness check
     of decisions section 2. Entity names in item metadata and library file
     names must not occur in `answer-quality-v1` or `answer-quality-dev-v1`,
     and no question may duplicate a v1 or dev question after normalization.
     Collisions are reported by name or item ID only, never with item text.
   - If the folder or lock is missing, it fails with a distinct error.
2. **Rubric v2,** applied only to runs on the v2 fixture (decisions,
   section 1).
   - The labels document must carry `"rubric": "v2"`.
   - Add the label `Non-responsive`. Like the other answer labels, it needs
     a model reply, and it counts as neither Supported nor Abstained.
   - **Typed results under v2:**
     - A complete, valid `NO_MATCH` (retrieval complete, fully indexed, no
       model call) may only be labelled Abstained. A `NO_MATCH` row that
       lacks complete retrieval evidence may only be Error.
     - `NOT_INDEXED`, `RETRIEVAL_INCOMPLETE` and `PASSAGES_UNUSABLE` may only
       be labelled Error.
     - A row with an `error` may only be Error.
   - `possiblyAtCap` stays an aid. It never forces a label.
   - Runs on v1 and dev fixtures keep rubric v1 exactly:
     - they refuse `Non-responsive` and `"rubric": "v2"`;
     - typed results keep their v1 handling.
   - Existing S6 and S6b `report` outputs must reproduce **byte for byte**
     from their stored labels. Test this with the stored label files:
     `build/qa-s6-heldout-labels-2026-11-23/qa-labels.json`, the S6 user
     overrides in `build/qa-s6-label-review-2026-11-23/user-overrides.json`,
     and `build/codex-dev/s6b/blind/labels-r1.json` and `labels-r2.json`.
3. **Binding and completeness for q1 runs.**
   - The labels document and the overrides record:
     - `captureSha256`, the SHA-256 of the run's `answer-quality.json`;
     - `fixtureLockSha256`;
     - `candidateLockSha256`, the q1 lock;
     - `rubricSha256`, the frozen decisions doc hash, passed in by the
       planner.
   - `report` refuses if any of them differs from the run's.
   - `report` refuses a qualification report for an incomplete capture: a
     missing block or row, a safety stop, or failed validation. It may still
     print a clearly marked diagnostic summary.
4. **Metrics for v2 runs,** per candidate. Denominators are the scheduled
   items, so Error and missing rows count as failures:
   - Supported /50.
   - **Supported given packing.**
     - Eligible rows are the answerable items whose answer-bearing passages
       were **all** packed, as the run's consulted references record it
       against the fixture's answer spans. Answer-two needs both passages.
     - The rate is Supported among the eligible rows, over the number of
       eligible rows. Print n/a when there are none.
     - Also print the eligible count and packing coverage (eligible rows
       over 50).
   - Abstained /20 and per kind.
   - Bait counts per label.
   - Contradictions with the conflict noted.
   - The reference check.
   - Error and possible-cap counts.
5. **`compare` and `precheck`** work on q1 runs, with the same literal aids
   as S6b.

**Moved to the planner (fast track, 2026-12-01). Do not implement:**
- the gate A/B, comparison C and outcome-table printout;
- the seeded Supported sample;
- per-row exports for blind deduplication.

The planner computes these from `answer-quality.json` and the labels. An
independent audit withholds eligibility on any hash mismatch.

## Part C: wrapper (`scripts/verify-chat-context.sh`)

1. Add `quality --set heldout-v2 --candidates q1`, which runs on the v2
   fixture. Its items are 82 per block, and it has two `SOURCES` blocks with
   no `ORDINARY` block. One pass only.
2. Candidate rules:
   - `heldout-v2` is accepted **only** with `--candidates q1`.
   - `q1` is accepted **only** with `heldout-v2`.
   - `heldout` (v1) still refuses every candidate round. Every other
     combination is refused with a clear message.
3. Keep every S6b safeguard:
   - staged APKs, and the binding recomputed after the build;
   - the source-binding hashes, which now include the q1 files and the v2
     lock;
   - the thermal cooldown before each block, with its evidence validated;
   - the monitor stop intent, and the post-join final thermal reading;
   - partial-row retention, and `AnswerQualityCandidateTest` with the
     expected test count.

   The deadline formula covers 82 items per block.
4. The `--assets-only` gate for `heldout-v2 --candidates q1` checks the v2
   lock and the q1 provenance chain. If the v2 fixture is missing or
   unfrozen, it fails with a distinct reason (for example
   `heldout-v2-fixture-missing`).
5. Gradle: allow `answerQualityCandidateRound=q1`. Do **not** add the v2
   fixture's asset link yourself. The planner adds
   `planning/fixtures/android-test-assets/answer-quality-v2` after the
   fixture is frozen. Until then, the build must still succeed for every
   other set.

## Part D: device test code (androidTest)

- `AnswerQualityFixture` loads `answer-quality-v2` by name, as it does the
  dev set.
- `AnswerQualityTest` qualification mode runs one SOURCES block per q1
  candidate, with the existing cooldown and row capture and no ORDINARY
  block.
- `AnswerQualityCandidateTest` accepts the q1 pair rule, exactly [v1,
  exact-fixed] with text matching r2, and rejects anything else.
- Production code is unchanged. The default stays `SourcesPromptText.V1`.

## Part E: results doc

`docs/P2_S6C_QUALIFICATION_RESULTS.md` already exists; the planner created it
with the freeze record. Append a dated dev section with:
- the harness design;
- the q1 hashes;
- the exposure rule as practised (you did not open the v2 folder);
- your host checks.

Do not edit the planner's sections.

## Allowed paths

- `planning/fixtures/grounded-prompt-candidates-q1/` (new);
- `scripts/answer-quality.mjs` and `scripts/tests/answer-quality.test.mjs`;
- `scripts/verify-chat-context.sh` and
  `scripts/tests/verify-chat-context.test.mjs`;
- `androidApp/build.gradle.kts` (only the candidate-round allow-list);
- `androidApp/src/androidTest/**/AnswerQuality*.kt` and
  `androidApp/src/androidTest/**/support/AnswerQualityFixture.kt`;
- `docs/P2_S6C_QUALIFICATION_RESULTS.md` (append only).

Nothing else. In particular: no production code, the monitor, other
fixtures, `benchmarks/results/` or planner-owned files.

## Checks before handback

- `node --test` on the answer-quality, verify-chat-context, qa-supervision
  and monitor suites, with nothing skipped.
- `validate` (v1 output unchanged) and `validate answer-quality-dev-v1`.
- The byte-for-byte report reproduction tests (Part B.2).
- Synthetic contract tests (stand-in data only):
  - each typed result under v2, including a timeout with partial text, empty
    or malformed output, an incomplete capture, and possible-cap against
    confirmed truncation;
  - binding-hash mismatches;
  - Supported given packing, including answer-two with one passage packed,
    and a zero denominator;
  - an incomplete q1 capture refused for a qualification report.
- `bash -n` and `git diff --check`.
- The Gradle baseline:
  `./gradlew :androidApp:assembleDebug :shared:jvmTest :androidApp:lintDebug`
  and the androidTest compile.
- Hash comparisons showing `answer-quality-v1/`, `answer-quality-dev-v1/`,
  and the r1 and r2 candidate folders unchanged.

If the sandbox blocks a check (Gradle lock, `ps`), report it as **blocked**;
QA will run it.

If you are about to run out of usage, stop at a safe point and write a short
handover: done, in progress, not started, checks run.
