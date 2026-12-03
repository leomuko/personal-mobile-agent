# P2 shorter route — slice plan v1 (revision 2)

2026-11-10; **revised 2026-11-11** after independent review
(`build/qa-shorter-route-2026-11-11-1/review.json`, ROUTE-F1 to F5 accepted)
and the user's acceptance of D1–D4. **No slice has started.** It implements
[P2_SHORTER_ROUTE_PROPOSAL_V1.md](P2_SHORTER_ROUTE_PROPOSAL_V1.md) with the
planner / dev / QA workflow in [agents/](agents/DEV_AGENT_BRIEF.md).

**Scope:** these slices deliver an interim milestone, M1 — grounded answers
over text Sources with keyword passage retrieval and consulted-passage
provenance. They do not complete P2. See "Remaining P2 scope" below.

## Workflow per slice

1. Planner (main session) issues the slice handoff.
2. Dev agent implements within the handoff's allowed paths.
3. QA agent reviews the working tree and runs the checks that fit the change.
4. Planner triages QA findings and sends in-scope ones back to dev. At most
   three dev/QA rounds, then the planner brings the disagreement to the user.
   Inside an approved slice there are no extra approval stops.
5. Planner reads the full diff. The planner reruns checks only when the tree
   changed after QA's verified snapshot, QA could not run a check, or a result
   looks doubtful. Unchanged, QA-verified results are not rerun.
6. User reviews. Commits happen only on the user's instruction.

One slice at a time. Dev is the only writer; QA and planner do not edit source.
Since 2026-11-18 the dev and QA agents may start their own helper agents under
the rules in their briefs (disjoint files for writers, read-only for QA, one
Gradle run at a time); the planner's independent QA round still applies.

## Checks proportionate to the change

| Change | Evidence |
| --- | --- |
| Python or Node host tooling only | That tooling's own tests. No Gradle run needed. |
| Shared/KMP or app code | `./gradlew :androidApp:assembleDebug :shared:jvmTest :androidApp:lintDebug` plus targeted tests; `:shared:testAndroidHostTest` when `androidMain` changes; `verifySqlDelightMigration` when the schema changes. |
| Storage, lifecycle or UI behaviour | The above plus emulator instrumentation on a designated emulator. |
| Native performance or answer quality | S24 measurement, with the user's go-ahead per run, synthetic inputs, raw results under `benchmarks/results/`. No automatic retries. |

The earlier freeze / lock / single-attempt ceremony applies only where the
user asks for it. A failing legacy host test is attributed from its actual
cause: it is called an archived-input failure only after showing that it fails
on a path under the folders archived on 2026-11-10.

## Decisions

| # | Status | Decision |
| --- | --- | --- |
| D1 | Accepted | Bake-off of keyword-only, small permissively licensed encoders and fusion, USE-QA as control; one-time public downloads after licence and artifact confirmation. |
| D2 | Accepted | Measure 4096 and 8192 on the S24; nothing above 2048 is the ordinary default before that. |
| D3 | Accepted, refined | Automatic retrieval on ordinary chat turns; no hit means plain chat. A separate, explicit, persisted source-scoped request state carries the "sources do not cover this" reply. |
| D4 | Accepted | QA-only paths stay untouched and pinned to 2048/512. |
| D5 | Accepted (2026-11-19) | A sticky toggle chip ("My sources") next to the input box makes requests source-scoped; details D5.1–D5.7 approved as recommended in [P2_S5_S6_DECISIONS_DRAFT_V1.md](P2_S5_S6_DECISIONS_DRAFT_V1.md). The S6 rubric there is approved too. |

## Slices

### S3 — Passage retrieval, keyword (first)

- **Goal:** return ranked, prompt-sized passages with exact provenance.
- **Scope:** a retrieval unit smaller than today's 2048-character display
  chunks, indexed for full-text search through a SQLDelight migration;
  a shared retriever returning passage text with source ID, title, revision ID
  and offsets, ranked, bounded by count and bytes, and tagged with the context
  epoch it was read under. Natural-language questions must not require every
  word to match. Existing source-level search and the Sources screen are
  unchanged.
- **Contracts (second review, 2026-11-11):** retrieval work is bounded
  (paged scan, fixed candidate heap, bounded text fetch, 5-second deadline and
  cancellation checks) and an early stop is reported as an incomplete result;
  the result carries index coverage so "no passages" is distinguishable from
  "not indexed yet", with each revision published atomically; passages have
  their own count limit and capacity checks in import and backfill.
- **Later gate:** Android SQLCipher compatibility is checked on an emulator
  before S4 relies on the retriever on device.
- **Out of scope:** embeddings, prompt changes, UI, re-chunking stored
  display chunks.
- **Done when:** JVM tests cover ranking order, bounds, migration from the
  current schema with existing sources, backfill, delete and fence
  invalidation, rename, and hostile query text; migration verification passes.
- **Handoff:** [agents/handoffs/S3_DEV_HANDOFF.md](agents/handoffs/S3_DEV_HANDOFF.md).
- **Status (2026-11-16):** implemented with ranking follow-up; independent QA
  PASS; planner review accepted for host scope with one correction (query
  truncation counted filler words) carried into the S2a handoff as Part 1.
  Uncommitted. SQLCipher emulator gate still open.

### S2a — Ordinary-chat context profiles

- **Goal:** let ordinary chat run with a larger context without changing QA
  requests or the default.
- **Scope:** named ordinary-chat profiles (context, output reservation)
  supplied explicitly by the conversation path. `ChatRequest` defaults stay
  2048/512, because QA requests inherit them (`ModelManager` builds its
  verification request from the defaults). `ModelManager` records the loaded
  engine's backend, context and output identity and, when a request needs a
  different one, performs a confirmed release and reload under the existing
  ownership rules instead of reusing or rejecting. The Models panel load keeps
  its current configuration. The conservative byte bound stays; only its
  ceiling follows the profile. The larger profiles are selectable for QA
  builds only until S2b's measurement is accepted. Dev also reports whether
  LiteRT-LM 0.17.1 exposes a token counter (report only).
- **Out of scope:** V3/V4/constrained paths, memory policy, the 512 output
  reservation, any device run.
- **Handoff:** [agents/handoffs/S2A_DEV_HANDOFF.md](agents/handoffs/S2A_DEV_HANDOFF.md).
- **Done when:** tests cover QA-2048 → ordinary-4096/8192 → QA-2048
  transitions with confirmed cleanup between them, a preloaded engine of the
  wrong profile, cancellation during the reload, over-bound rejection, and
  unchanged QA behaviour.
- **Status (2026-11-18):** implemented with the S3 truncation correction;
  independent QA PASS in round 3 of 3 (`build/qa-s2a-2026-11-16/`), after
  fixes for S2a-F1 (panel prompts on an extended engine), S2a-F2 (stale idle
  release unloading a replacement) and S2a-F3 (idle release skipped during
  pending cancellation). Host scope only; 4096/8192 unmeasured until S2b.
  Carry into S2b: expose the loaded context size in runtime state, telemetry
  and the Models panel; memory admission does not yet scale with context.

### S2b-prep — Loaded-context observability and device test readiness

- **Goal:** make the device gates runnable and their results attributable.
- **Scope:** loaded context/output sizes in runtime state, memory telemetry and
  the Models panel (with a specific refusal message for S2a-F1); memory floors
  stay unchanged and are documented as uncalibrated for 4096/8192; the S2b
  measurement instrumentation test and the Android SQLCipher passage gate
  test, written and compiled but not run.
- **Handoff:** [agents/handoffs/DEVICE_PREP_DEV_HANDOFF.md](agents/handoffs/DEVICE_PREP_DEV_HANDOFF.md).

### S2b — S24 context measurement (device)

- **Goal:** choose the context size from measurement.
- **Scope:** for 4096 and 8192 on the S24 GPU path: cold load, first text,
  decode rate, peak PSS, thermal status and confirmed cleanup, with synthetic
  prompts near each bound, through the existing supervised QA harness.
- **Done when:** a results doc records the numbers and the planner recommends
  one value for the user to accept as the ordinary default.
- **Status (2026-11-18):** first pass run on the S24 (4096 and 8192, both
  passed) and the SQLCipher gate passed. Results and recommendation (4096,
  provisional) in `docs/P2_CONTEXT_MEASUREMENT_RESULTS.md`. Follow-up needed:
  2048 baseline, longer-answer decode case, repetitions.
- **Follow-up (2026-11-18):** user accepted 4096 as the provisional ordinary
  default (512 output; QA requests stay 2048/512; 8192 experimental).
  [S2b follow-up handoff](agents/handoffs/S2B_FOLLOWUP_DEV_HANDOFF.md)
  implemented and passed independent QA round 1 with P3 notes only:
  release BuildConfig has no automated test, report build type/baked size come
  from the test APK, summary flag nit, untracked-file provenance (fixed by
  committing before runs). Next: S24 runs 2048, 4096, 8192 with `--repeat 3`.

### S4 — Grounded prompt, request scope and consulted-passage record

- **Goal:** put retrieved passages into the request and remember which.
- **Scope:** a context assembler packing the current message, passages and
  recent turns within the active profile (passages are delimited, untrusted
  evidence, never instructions); the persisted request state from D3
  (ordinary or source-scoped) and its two behaviours; persistence of the
  passage references used by each assistant turn; existing fence rules for
  cancel, retry and source deletion during generation.
- **Out of scope:** UI, semantic ranking, model-written citations.
- **Done when:** shared tests cover packing and truncation, both no-hit
  behaviours, the source-scoped no-hit reply without loading the model,
  deterministic retry, delete-during-generation, and restart recovery of
  stored references and scope.
- **Depends on:** S3, S2a.
- **Handoff:** [agents/handoffs/S4_DEV_HANDOFF.md](agents/handoffs/S4_DEV_HANDOFF.md)
  (starts after S2b-prep; references-only provenance, typed `SOURCES` no-hit result).
- **Status (2026-11-19):** implemented on host; independent QA PASS round 1
  (`build/qa-s4-2026-11-19/`). Planner rulings during dev: packing keeps the
  most recent turn before passages and caps passages at 4 (4096: 4 passages
  with up to 2 turns); `PASSAGES_UNUSABLE` reason; retrieval skipped on an
  empty library; backfill limited to 250 ms per batch. Open P3s: lookalike
  delimiter lines in passages, a SOURCES turn with chat disabled records no
  result, temporary no-answer reasons block retry (S5 design), two test gaps.
  Not yet verified: migration 6 on Android SQLCipher (needs
  `GroundingSqlCipherTest` and an S24 run of `PassageSqlCipherTest` at v7).
- **Round 2 (2026-11-19):** a separate fresh review found S4-F5 (P2: process
  loss during retrieval left no attempt or Retry) and S4-F2; fixed by writing
  the PENDING attempt in the submit transaction and recording SOURCES results
  without the runtime; lookalike delimiters excluded; `GroundingSqlCipherTest`
  added (compile only). Fresh QA round 2 PASS with P3s: S4-F6 (a PENDING
  attempt can outlive a failed state refresh until restore), S4-F7 (Unicode
  space lookalikes; diff-hunk false positives), S4-F8 (the `OK (8 tests)` gate
  does not detect skipped opt-ins). S4-F3 remains an S5 design item.

### S5 — "Passages consulted" UI

- **Goal:** show provenance in both chat hosts and let the user scope a request.
- **Scope:** a compact row under grounded assistant messages; tapping a
  passage opens the source at that span; the D5 affordance; identical in the
  drawer and the full app; resource strings; wording says "consulted", never
  "verified" or "supported by".
- **Done when:** Compose tests cover present, absent and deleted-source
  states, large font and both hosts; S24 `secureQa` screenshots are attached
  (user decision 2026-11-19, replacing emulator screenshots; each run needs the
  user's go-ahead).
- **Depends on:** S4, D5.
- **User visual decision (2026-11-20, S5-F3): Refine the composer.** Keep the
  compact idle bar where it fits. While typing/expanded, give the message field
  a dedicated full-width row and place controls, including **My sources**, in
  a separate row. Adapt narrow and large-font layouts to prioritize readable
  input rather than squeezing the field beside the chip. Apply consistently
  in the drawer and full app, preserving sticky scope, draft/attachment and
  accessibility behavior. The visual choice is settled; refinement implementation
  and verification remain pending. See the dated decision in
  [P2_PASSAGES_UI_RESULTS.md](../docs/P2_PASSAGES_UI_RESULTS.md).

### S6 — Answer-quality check (device)

- **Goal:** measure whether plain-text grounded answers are reliable.
- **Scope:** synthetic sources and questions covering answerable,
  unanswerable, **relevant-passage-but-missing-detail**, contradictory
  passages and unsupported-answer cases, judged with a rubric the user
  approves. Built towards the plan's 50 answerable / 20 unanswerable set and
  its ≥90% supported / ≥95% abstention targets, reported honestly if missed.
  No JSON verification is reinstated.
- **Depends on:** S4, S2b.
- **Status (2026-11-23):** measured on the S24 and committed (`baa8646`,
  `eddde09`, `ac00699`). **Targets missed:** Supported 43/50 (all 7 misses were
  retrieval: gold passage not packed), Abstention 15/20 (4 substitutions of a
  sibling field or another entity's value, 1 non-responsive). References
  408/408. Recorded as an honest failed measurement in
  `docs/P2_ANSWER_QUALITY_RESULTS.md`; the held-out result is never re-scored.

### S6b — Refusal fix for source-scoped answers

- **Goal:** reduce sibling-field and near-miss substitution in `SOURCES`
  answers without losing supported answers.
- **Scope (round 1, host):** a synthetic development set
  `answer-quality-dev-v1` (40 items, entities disjoint from v1, retrieval not
  under test); a public prompt-text seam with today's text as the default, so
  production is byte-identical; a candidate file run on the S24 as one block
  per candidate, refused for held-out sets; per-candidate pre-check and
  comparison. A selection rule fixed in advance, applied to QA labels.
- **Round 2 (after the user picks a candidate):** adopt it as
  `grounded-prompt-v2` for `SOURCES` only; `ORDINARY` unchanged.
- **Out of scope:** retrieval, semantic recall, `MAX_PASSAGES`, profile,
  sampler, memory policy, UI, scoring the dev set against 90/95.
- **Handoff:** [agents/handoffs/S6B_REFUSAL_FIX_DEV_HANDOFF.md](agents/handoffs/S6B_REFUSAL_FIX_DEV_HANDOFF.md).
- **Status (2026-11-23):** round 1 host work done by Codex in three dev
  rounds; fresh Claude QA FAIL, FAIL, then **PASS** (host scope,
  `build/qa-s6b-r3-2026-11-23/`); planner review accepted. S6b-F12 (P3, aid
  only) deferred.
- **Status (2026-11-24): closed. Selection made; app default unchanged.**
  - S24 runs: r1 (5 blocks; exact-fixed lost to a thermal stop), then the
    monitor stop-intent fix (fresh QA PASS), then the r2 verification pair.
    r2's v1 is byte-identical to r1's, so the runs can be compared.
  - Blind QA labels and the frozen rule select **`exact-fixed`**:
    14/14 Supported, 11/20 Abstained against v1's 6/20 (+5).
  - The independent decision audit
    (`build/qa-s6b-selection-audit-2026-11-24/`) confirmed the selection.
  - **User decision:** keep `grounded-prompt-v1` as the production default,
    and retain `exact-fixed` as the selected QA candidate. The +5 depends on
    counting correctly attributed explicit refusals as Wrong; counted as
    Abstained, the gain is +2.
  - Round 2 (adoption as `grounded-prompt-v2`) waits for S6c. There is no
    further S6b round, and the historical labels and results are preserved.
  - Record: `docs/P2_REFUSAL_FIX_RESULTS.md`. Uncommitted.

### S6c — Qualification on a fresh held-out set

- **Closed 2026-12-02: failed qualification (outcome row 2).** The S24 run
  on v2 was complete. Neither prompt reached 19/20 Abstained (v1 18,
  exact-fixed 16), so both fail gates A and B; gate C also fails. Nothing is
  adopted, and `grounded-prompt-v1` stays the default. Near-miss and refusal
  work moves after semantic recall, which needs a further fresh held-out set.
  Details and the independent audit:
  [../docs/P2_S6C_QUALIFICATION_RESULTS.md](../docs/P2_S6C_QUALIFICATION_RESULTS.md).
- **Decided 2026-11-24:** S6c runs **before semantic recall** (the user's
  decision). This held-out set is therefore spent with Supported capped by
  keyword retrieval, and a further fresh held-out set is needed after
  semantic recall.
- **Binding document (proposed; frozen on the user's approval):**
  [P2_S6C_DECISIONS_V1.md](P2_S6C_DECISIONS_V1.md). It sets out:
  - rubric v2;
  - the v2 fixture shape and its authoring and exposure rules;
  - the run conditions: the q1 pair, 2 SOURCES blocks of 82 items, no
    ORDINARY block;
  - Supported given packing;
  - three separate judgments: gate A (the S6 targets, 45/50 and 19/20),
    gate B (a pre-recall interim bar: Supported given packing at least 90%
    and 19/20, if the user approves it), and comparison C against v1
    (non-regression and a bait guard), with a predeclared outcome table;
  - the first complete run qualifies, and later runs are diagnostic only.
  - Revision 2 addresses the independent plan review
    (`build/qa-s6c-plan-review-2026-11-24/`).
- **Handoffs:**
  - fixture writer (a fresh, unexposed agent):
    [agents/handoffs/S6C_FIXTURE_WRITER_HANDOFF.md](agents/handoffs/S6C_FIXTURE_WRITER_HANDOFF.md);
  - Codex, for the qualification harness and rubric v2 scoring:
    [agents/handoffs/S6C_QUALIFICATION_DEV_HANDOFF.md](agents/handoffs/S6C_QUALIFICATION_DEV_HANDOFF.md).
- **Order of work:**
  1. The user approves the decisions doc.
  2. The writer and Codex work in parallel, on disjoint files.
  3. Fresh fixture QA, then the user's freeze approval. Fresh code QA, up to
     3 rounds.
  4. The planner adds the v2 asset link and runs the asset gate.
  5. The S24 run, on the user's go-ahead.
  6. Blind labels, the user's review, then the promotion decision.
- The earlier outline (fixture lessons, prompts, rubric v2 sketch, timing)
  is superseded by the decisions doc above.

### M1 — Interim milestone review

Acceptance of S2–S6 as delivered: keyword grounded answers over text Sources.
This is **not** P2 acceptance.

- **Status 2026-12-02: qualification unsuccessful; acceptance unmet.** S6c
  closed on outcome row 2, so the M1 criteria are not met. M1 is not
  retired or redefined; S2–S5 remain delivered features, and the failed S6
  and S6c results stay as recorded. `grounded-prompt-v1` stays the
  default. There is no S6d prompt-only round. P2 continues under the
  amended order below (route review
  `build/qa-p2-unblock-route-2026-12-02/review-084726-670313/review.md`,
  PASS with ROUTE-F1 to F3 applied here).

### S1 — Retrieval comparison (separate investigation, non-blocking)

- **Goal:** compare retrieval configurations; inform whether and how semantic
  ranking joins the retriever.
- **Scope:** host-only tooling under `scripts/retrieval_bakeoff/`. Scores
  BM25, USE-QA (control, from the retained vectors in
  `benchmarks/results/p2-semantic-gate-8SCUVh/`), the D1 candidates, and rank
  fusion. Each configuration reports ranking with no cutoff, ranking after its
  own calibrated cutoff, and false-match rate, with its ranking and
  calibration rule stated. The v1 fixture and `scripts/semantic-quality.mjs`
  are not modified. Results are exploratory.
- **Starting point:** on English held-out rows USE-QA already scores Recall@5
  1.00 / nDCG@10 0.963 with no cutoff and 0.45 / 0.45 with the calibrated one;
  the open question is answerability, not ranking.
- **When:** any time after S3; it touches only `scripts/`.
- **Rescoped 2026-12-02 (ROUTE-F2).** The real lexical baseline is the
  production retriever: FTS4 with custom weighted term coverage
  (`PassageIndex.kt`, `PassageRules.kt`), not BM25. BM25 may be added only
  as a separately named candidate. Start with three configurations on
  exactly matching inputs: production lexical, retained USE-QA cosine
  (34 passages, 60 queries; verify artifact, head, formatting, identities,
  normalization and dimensions first), and their fusion. The retained
  vectors are not reused for changed text, new segmentation, title-prefixed
  input, another corpus or another encoder. On answer-quality-v1 and
  answer-quality-dev-v1, report lexical diagnostics only and mark dense
  comparisons unavailable. answer-quality-v2 stays out of tuning and
  configuration choice. A host mirror of the ranker needs differential
  tests before it is called production-equivalent. Optional replacement
  encoders are investigated only if the control exposes a meaningful gap,
  and any acquisition is proposed separately.
- **Measures (prospective, ROUTE-F3).** Recall@5 and nDCG@10 keep their
  declared definitions as ranking diagnostics. Add **all-required-evidence
  packing coverage**: the share of answerable items whose every required
  passage is packed within the four-passage, whole-passage prompt budget,
  after real instruction, title and history costs. A relevant fifth hit, or
  one of two required passages, does not count. Similarity, title or
  entity-name agreement is not factual support.

## Remaining P2 scope (not briefed yet)

| Item | Note |
| --- | --- |
| Explicit Memory | Remember, correct, forget, provenance and the memory editor. Memory is an empty state today. |
| Text-PDF ingestion | Import, extraction, recovery. Protected document storage prerequisites exist. |
| Semantic recall | Encoder integration, embedding storage and indexing, hybrid ranking; fresh held-out fixture (`semantic-retrieval-v2`) before any pass is claimed. |
| P2 acceptance | The consolidated campaign in the accepted P2 contract, unchanged, including the 50/20 quality targets. |

These become slices after M1, or earlier if the user reorders.

### Amended order (approved 2026-12-02)

M1 acceptance is unmet (above), and the remaining scope is reordered so it
no longer waits on M1. Three tracks run in parallel on disjoint files, with
one integration owner for shared schema, quota and session changes, and one
Gradle invocation at a time:

1. **Track A — S1 retrieval study, then bounded integration.** Baselines
   and comparison as rescoped under S1. Then, as separate changes in the
   existing shared retriever and session: hybrid ranking, entity/title
   weighting, query-term selection and `QUERY_LIMIT` behaviour, and prompt
   metadata and packing. Fusion does not remove query limits. Source
   titles in prompts are bounded, untrusted metadata under the existing
   control-marker rules, with their rendered cost charged to the budget and
   exact source/revision/span and shown-title provenance kept. Semantic
   behaviour stays behind its capability boundary until enablement passes;
   lexical fallback is never relabelled hybrid.
2. **Track B — explicit Memory** (P2-07 and its forget/delete eligibility
   rules), using the existing database, repositories, session and runtime
   owner. No automatic extraction.
3. **Track C — text-PDF ingestion** (P2-03 intake and parser spike, then
   integration) on the existing authenticated storage. No plaintext PDF
   workaround and no OCR claim; the text-pilot limits stay until the larger
   path is verified.
4. **Then:** short answerability and contradiction cues compared on old
   development data only, after recall and packing stabilise. No long-prose
   prompt-only experiment.
5. **Final qualification:** fresh `semantic-retrieval-v2` and
   `answer-quality-v3`, frozen only after development choices stabilise,
   with blind labels, an independent audit and authorised S24 runs of the
   complete selected pipeline. The 45/50 Supported, 19/20 Abstained and
   exact citation-resolution requirements are unchanged. Old failures and
   frozen bytes are preserved; gates are not weakened after the fact.

Development uses light loops: focused host tests and fresh independent QA
per coherent checkpoint. Storage, cancellation, migration and security
regressions are tested as each change lands, not left to the S24 campaign.

## Order

```text
S3 ──► S2a ──► S2b-prep ──► S4 ──► S5 ──► M1
                    ├──► SQLCipher gate (S24)  ──► S4 on device
                    └──► S2b (S24) ──► S6 ──┘     S1: independent, after S3
```

## Known risks

- `ModelManager` mixes ordinary chat with QA-only paths in one flow. S2a and
  S4 must change the ordinary path without altering the others.
- Today's display chunks are 2048 characters and are cut at fixed positions,
  which can split words. S3 introduces a separate retrieval unit rather than
  changing stored chunks.
- Legacy host suites may fail where they read folders archived on 2026-11-10.
  Not yet checked; attribute from evidence.
- Deferred items in `DEFERRED_ISSUES.md` stay deferred in every slice.
