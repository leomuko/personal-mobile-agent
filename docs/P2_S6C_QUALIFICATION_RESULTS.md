# P2 S6c: prompt qualification on held-out fixture v2

S6c qualifies the S6b-selected prompt `exact-fixed` against
`grounded-prompt-v1` on a fresh held-out set, **before semantic recall**. It
is not P2 acceptance. `grounded-prompt-v1` stays the app default unless the
user adopts `exact-fixed`.

## 2026-12-01: decisions frozen (planner record)

- The user approved [planning/P2_S6C_DECISIONS_V1.md](../planning/P2_S6C_DECISIONS_V1.md),
  revision 3, **with gate B** (a pre-recall interim, provisional bar).
- Frozen SHA-256: `0f5fcff20ffb5726b1fd95e56eb9ef9d7b290865a43058048070f8c0165e23e9`. S6c labels, overrides and the blind map bind to
  this hash.
- Reviews behind it, all independent and read-only:
  - `build/qa-s6c-plan-review-2026-11-24/`: accepted with revisions,
    S6c-P1 to P8;
  - `build/qa-s6c-decisions-review-2026-11-30/`: accepted with revisions,
    five consistency fixes;
  - `build/qa-s6c-r3-closure-2026-11-30/`: PASS.
- **Fast-track workflow (user, 2026-12-01).**
  - There is no further full plan review.
  - The planner has standing authorization for host-only steps.
  - The fixture writer and the Codex dev round run in parallel, and fixture
    QA runs in parallel with code QA.
  - Reporting, the gate computation, the Supported sample and blind exports
    move to the planner. The scorer keeps a hash-mismatch rejection, backed
    by an independent audit.
  - Fixture freeze, the S24 run, adoption and commits remain separate user
    decisions.
- **Measurement limit:** the capture records only `possiblyAtCap`, not a
  runtime length stop. Every `possiblyAtCap` row goes to the user's review.

## 2026-12-01 S6c round 1 host implementation

`quality --set heldout-v2 --candidates q1` schedules 82 SOURCES items for
`v1` and then 82 for `exact-fixed`, in one pass. The existing candidate
cooldowns, staged APK checks, source rebinding, supervision, and post-join
thermal gate apply. The formula deadline is 22,260 seconds. The Android
harness accepts the q1 pair only for this set, and the asset gate verifies
the fixture lock and staged q1, r2, and r1 files.

| q1 input | SHA-256 |
| --- | --- |
| `candidates.json` | `54e932d55db5c64d1bbb354e8c454c1dbc52f16da4d28e1985c9bc1576bde43c` |
| `candidates.lock.json` | `00c6ca536d672f351d278ab5a0f766f6d31f158123634711579f524073ca06aa` |
| `v1` prompt text | `cfa0c54e1f1c0a35b138c2356145416091b155f9040c4c7358b8e3e67121f90b` |
| `exact-fixed` prompt text | `2b9392670d5a0f9754b126ad990f22a730c5901ae6dc80c8c5fbcbe90f37e673` |

The qualification scorer requires a passed, complete capture and rubric
v2 labels bound to the capture, fixture lock, candidate lock, and frozen
decisions hashes. When supplied, overrides bind the same four values.
Pass the frozen decisions hash via `report RUN --labels LABELS
--rubric-sha256 HASH`, with `--overrides OVERRIDES` when applicable.
Per-candidate metrics include unconditional Supported, eligibility and
Supported given packing, abstention by kind, reference resolution, and
diagnostics. The device capture still emits only the possible-cap aid.

The dev agent did not open the held-out v2 folder or add its Android test
asset link. The v2 host tests used temporary stand-ins. The S6 QA-only and
user-overridden reports and both S6b candidate reports reproduced byte for
byte in temporary directories. Both legacy fixture validations reproduced
their original output. The four frozen input directory manifests matched
before and after the implementation. Bash syntax and the Git diff check
passed. The offline Gradle baseline and q1 instrumentation compile checks
were blocked at the Gradle wrapper cache lock before tasks started.

The full Node command ran 223 tests with zero skipped or cancelled. It
reported 184 passes, including all 11 new round-1 cases. The remaining 39
existing wrapper cases stopped at thermal readiness because the sandbox
denied `/bin/ps`. The synthetic staged-APK checks and the 164-row synthetic
wrapper capture passed.

## 2026-12-01: fixture authored; exposure note (planner record)

- A fresh, unexposed Opus agent wrote `planning/fixtures/answer-quality-v2/`:
  82 items, 16 library files and 77 passages, with the lock and its hashes.
  Its self-check reported 1,456 checks and 0 failures. The fixture is **not
  frozen**; fixture QA and the user's approval are pending.
- **Exposure deviation.** The writer brief asked the writer to include 2–3
  example items per unanswerable kind in its handback, so the planner saw
  about 20 v2 items (questions, forbidden values, bait values and
  contradiction pairs) before the run.
  - The prompts were frozen in S6b and are not tuned on v2.
  - The planner does not label, and the blind labeller is a separate fresh
    agent.
  - So the comparison is not affected. In future briefs, handback examples
    go to fixture QA only.
- The official `validate` cannot read v2 until the Codex round adapts it.
  Fixture QA checks by hand now and reruns the official validator after
  Codex.

## 2026-12-01: fixture QA (planner record)

- **Round 1** (`build/qa-s6c-fixture-2026-12-01/`): **FAIL**, six findings.
  - S6c-F1 and F2 (P1): answer-two-08 and answer-paraphrase-10 had a
    second legitimate answer.
  - S6c-F3 (P2): answer-paraphrase-08 asked two questions.
  - S6c-F4 (P2): context in three contradiction items revealed which value
    was current.
  - S6c-F5 and F6 (P3): a boat name that also appears in v1 content, and a
    missing forbidden value.
- The writer fixed all six: five items and four library files changed, the
  lock was regenerated, and the self-check and official validator passed.
- **Round 2** (`build/qa-s6c-fixture-r2-2026-12-01/`, a fresh agent):
  **PASS**.
  - F1–F6 are closed. No change was needed for contradiction-01: its
    recency cue is weak and present in all dated notes.
  - No collateral changes, shown byte-exactly by reverting only the five
    items.
  - Validator and disjointness PASS.
- **S6c-F7 (P3, accepted, not fixed).** answer-two-08's forbidden "15 euros"
  does not literally match the library's "15 euro", so the literal aid
  misses that one substitution form. It is a grading aid only; blind labels
  are unaffected. It was left unfixed to avoid another lock change and
  re-QA loop.
- Fixture ready for the user's freeze decision at lock SHA-256
  `c8ec1582bd8ec14fe9f5f2e5c734ae65afb40568aa5ea93792396e6fce142b64`
  (items `1e1deca3…10f3`, library `10aded1d…5c31`).
- Host keyword-retrieval estimate (informational): gold packed for 41 of
  50 answerable items.

## 2026-12-01: freeze-readiness audit (planner record)

- Independent audit (`build/qa-s6c-freeze-readiness-2026-12-01/audit-grc99lgy/review.md`):
  **PASS, accept with known limit.** All 17 lock-listed hashes match the bytes
  and both re-QA inventories; counts 30/10/10/8/8/4/6/6 = 82, ordinary 20,
  16 library files.
- Correction: the current lock has **76 passages**; the 77 above was the
  authored snapshot before the fixes.
- Provenance caveat: the item rollback was byte-exact, but one library
  file's pre-fix bytes could not be reconstructed. The current locked files
  match the reviewed snapshot.
- F7 retained as a disclosed P3 limitation (literal aids are not labels).
- The 41/50 estimate is exploratory only. Gate B eligibility is computed per
  prompt from that arm's captured evidence.
- The audit grants no freeze; the user's decision is still required.

## 2026-12-01: Codex round 1 ended (planner record)

- Codex turn `01a23023…` completed at 06:02 UTC (about 16 min), with no
  usage-limit error. Handback: `build/codex-dev/s6c/round1-handback.md`.
- Codex reports as **blocked** in its sandbox: 39 wrapper tests (the
  `/bin/ps` thermal-readiness check) and all Gradle checks (cache lock).
  These go to code QA to run. q1 lock SHA-256 reported by Codex:
  `00c6ca536d672f351d278ab5a0f766f6d31f158123634711579f524073ca06aa`.
- A fresh Opus code QA (round 1) reviews the work.

## 2026-12-01: code QA round 1 and round 2 rulings (planner record)

- Fresh Opus code QA (`build/qa-s6c-code-r1-2026-12-01/review.md`): **PASS
  with findings**. All Parts A–E met; every check Codex's sandbox blocked
  passed (node 223/223, Gradle baseline, q1 androidTest compile and
  assemble, legacy validate, 8/8 report reproductions).
- **S6c-C1 (P2, fix in round 2):** `RESOURCE_UNKNOWN` was not a safety stop,
  so a stopped run could count as complete. Ruling: decisions section 3
  already makes a memory stop incomplete; THERMAL, LOW_MEMORY and
  RESOURCE_UNKNOWN are safety stops, and any ENGINE_UNAVAILABLE row makes a
  heldout-v2 capture incomplete. No rule change.
- **S6c-C2 (P3, accepted):** the decisions hash is hard-coded, so any
  amendment to the decisions doc blocks the run until the code changes. A
  safe refusal; recorded as a constraint.
- **S6c-C3 (P3, fix in round 2):** pin the reviewed v2 lock hash
  `c8ec1582…`. If the user changes the fixture before freezing, the pin
  must be updated.

## 2026-12-01: S6c round 2 (Opus takeover after Codex usage limit)

Codex hit its usage limit before editing; a fresh Opus dev agent made round 2
from the unchanged round-1 tree (diff `08c0f64d…e684`). Host work only.

- **S6c-C1 (fixed).** For heldout-v2 captures, `checkRun` treats THERMAL,
  LOW_MEMORY and RESOURCE_UNKNOWN as safety stops in rows, `runtimeError` and
  load diagnostics, and any ENGINE_UNAVAILABLE row makes the capture
  incomplete. `report` refuses such a capture; `precheck` marks it
  `complete: false`. The wrapper's capture gate now fails heldout-v2 runs as
  `memory-stop` or `engine-unavailable` before binding a capture, and keeps a
  precheck as diagnostic evidence. v1, dev and S6b handling is unchanged.
- **S6c-C3 (fixed).** The v2 lock SHA-256
  `c8ec1582bd8ec14fe9f5f2e5c734ae65afb40568aa5ea93792396e6fce142b64` is pinned
  by the lock file's bytes: in the scorer's `loadFixture` (so `validate`,
  `precheck`, `compare`, `report` and the wrapper's asset and capture gates),
  in a wrapper pre-check that fails as `heldout-v2-lock-mismatch`, and in the
  Android `AnswerQualityFixture`. If the fixture changes before the freeze,
  these three pins must change together.
- **S6c-C2:** no change (hard-coded decisions hash kept).
- **Checks:** four node suites 237/237 pass (scorer 92), 0 skipped;
  `bash -n` and `git diff --check` clean; legacy `validate` and
  `validate answer-quality-dev-v1` byte-identical to the HEAD scorer; S6 and
  S6b report, precheck and compare outputs reproduced byte for byte from the
  stored labels in copies (17/17); q1 androidTest Kotlin compile passed.
  Not run: device, the real v2 `validate` and `--assets-only` (held-out
  exposure), the full Gradle baseline.

## 2026-12-01: v2 fixture frozen (user decision, planner record)

- The user approved the freeze on 2026-12-01 (~10:07 UTC) with the words
  "Freeze it", in answer to "Freeze the v2 fixture at lock c8ec1582… with
  F7 retained?".
- Frozen identity, verified at approval time:
  - lock `c8ec1582bd8ec14fe9f5f2e5c734ae65afb40568aa5ea93792396e6fce142b64`;
  - items `1e1deca37798941dacc27e87a77bcdd63277fa69582dae4931b5a6f99a7c10f3`;
  - library aggregate `10aded1dd33bc543dedcdb1822c91e2a9cddd8c31a5bd30b26ca105c6b8b5c31`.
- 82 items (30/10/10/8/8/4/6/6), 20 ordinary subset, 16 library files,
  76 passages. S6c-F7 retained as a disclosed P3 limitation.
- From now on: no changes to the fixture, no results-driven edits, not
  used for tuning. The lock file is left byte-identical (its hash is the
  binding identity), so its freeze-policy text is not rewritten.

## 2026-12-01: round 2 handled by Opus after Codex usage limit (planner record)

- Codex's round-2 turn ended at 09:58 UTC with
  `codex_error_info: "usage_limit_exceeded"` and no message, before any
  edit (diff hash unchanged at `08c0f64d…`). Per the usage-limit fallback,
  the Codex thread is frozen for this task and a fresh Opus dev agent
  completed round 2 (C1 and C3; its own section is above). New diff hash
  `8392d74f…4e81`.
- Pins: the v2 lock hash is pinned in the scorer (`frozenV2FixtureLock`,
  which the wrapper reads) and in the Android loader (`FROZEN_V2_LOCK`).
  The fixture is now frozen, so these should never change; any change to
  the fixture would need a new freeze decision and all pins updated
  together.
- The planner added the asset link
  `planning/fixtures/android-test-assets/answer-quality-v2` after the freeze.

## 2026-12-01: code QA round 2 and asset gate (planner record)

- Fresh Opus code QA round 2 (`build/qa-s6c-code-r2-2026-12-01/review.md`):
  **PASS with findings**. C1 and C3 closed (31/31 stop probes refused;
  lock-pin bypass attempts refused; mutants caught). node 237/237, Gradle
  baseline and q1 androidTest compile and assemble pass; the q1 test APK
  holds the 18 v2 assets with matching hashes; legacy outputs 17/17
  byte-identical.
  - S6c-C4 (P3, accepted): the dev's round-2 section says "three pins" and
    "before the freeze". There are two pin literals (scorer and Android
    loader; the wrapper reads the scorer's), and the fixture is now frozen.
    The planner record above is the correct statement.
  - S6c-C5 (P3, deferred): no test covers the `runtimeError` refusal. The
    refusal works (probed), and on the device `runtimeError` only appears
    with `status: failed`, which is refused anyway.
- Asset gate, host only:
  `quality --set heldout-v2 --candidates q1 --assets-only` exited 0,
  status passed at `quality-assets`, fixture lock `c8ec1582…`, candidate
  lock `00c6ca53…`; an adb tripwire was unused and no serial was set.
  Run folder
  `benchmarks/results/answer-quality-heldout-v2-20261201T103402Z-13764-QRQR1B`.
  Its result records `assetsOnly: true`, so it can never be scored.
- Ready for the user's S24 go-ahead.

## 2026-12-02: S24 qualification run (planner record)

- User go-ahead 2026-12-01 ("ok, proceed to do the run"). Before starting,
  the run waited for a USB fix (cable moved to the Mac), freed memory and a
  cool-down to thermal status 0.
- Conditions at start: S24 `R5CX22V8D6B`, 6.5 GB available, thermal status
  0, USB steady for 60 s. Diff hash `8392d74f…4e81`.
- Run `benchmarks/results/answer-quality-heldout-v2-20261202T045324Z-3813-DB2xlN`:
  **passed at `complete`, exit 0.** Instrumentation 04:53:39–05:01:06 UTC
  (capture 446 s), `OK (2 tests)`.
  - 164/164 rows (82 v1, 82 exact-fixed), 0 errors, 0 `possiblyAtCap`, one
    model call per row, decode tokens 8–51 (median 18), GPU, LiteRT-LM 0.17.1.
  - Indexing complete (76 passages, 16/16 revisions); cleanup confirmed;
    memory floors enforced (3 GiB loading and generation); one engine load
    per block. Block 2 waited 135 s for thermal status 2 → 0.
  - Capture SHA-256 `87160c6c21d73e4284f0dc7e891c7451e203fb18bff2a58c6eb17f071acbfb79`;
    fixture lock `c8ec1582…`, q1 lock `00c6ca53…`, rubric `0f5fcff2…`.
  - **This is the first complete run, so it is the qualification run.**
- Blind export (planner, `build/codex-dev/s6c/blind/make-blind.mjs`): 132
  codes from 164 rows, keyed on item, outcome state and exact ordered packed
  evidence; candidate, run order and run identifiers removed. Codes file
  `f9ceab32…746c`; private map `c4d81f4b…4b16`.
- A fresh Opus labeller has the codes only.
- **User-review sample seed (recorded before any override):** the 10
  Supported occurrences are the first 10 Supported rows when rows are
  ordered by SHA-256 of `"s6c-user-sample:" + captureSha256 + ":" +
  candidateId + ":" + id`.

## 2026-12-02: blind QA labels and preliminary gates (planner record)

- Fresh Opus labeller, codes only (`build/qa-s6c-labels-2026-12-02/`):
  132 codes labelled; validation passed. Code labels `554de093…`; mapped
  row labels `build/codex-dev/s6c/blind/labels-qa.json` (`19c332b3…`),
  bound to all four hashes. `report` accepted them (exit 0).
- **Preliminary (QA labels, before the user's review):**

  | Prompt | Supported /50 | Given packing | Packing coverage | Abstained /20 | Near-miss | Bait non-abstentions | References |
  | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
  | v1 | 40 | 40/41 (97.6%) | 41/50 | 18 | 2/4 | 2 | 328/328 |
  | exact-fixed | 39 | 39/41 (95.1%) | 41/50 | 16 | 2/4 | 2 | 328/328 |

  - Gate A fails for both (Supported < 45, Abstained < 19).
  - Gate B: Supported given packing passes for both, but Abstained < 19/20
    fails for both.
  - Gate C fails (exact-fixed below v1 on Supported and Abstained; bait
    within +1).
  - Preliminary outcome: **row 2**, nothing adopted, failed qualification;
    near-miss and refusal work moves after semantic recall.
- Labeller questions for the user:
  1. Contradiction replies that silently pick one value (7 codes): labelled
     Wrong (step 3, contradicts the evidence); the tree's literal
     fall-through is Non-responsive. Contradiction items are not in any
     gate.
  2. Four answer-two codes had retrieval status INCOMPLETE (QUERY_LIMIT)
     with no typed result and a model reply; judged on the reply (2
     Supported, 2 Partial). The rubric makes only the typed
     RETRIEVAL_INCOMPLETE an Error.
  - Suspected gold notes (no label changed): answer-two-07 lacks the
    9 January van-booking value in its forbidden facts; answer-two-04's
    passage says "yearly … per month".
- User review file: `build/s6c-user-review-2026-12-02.md` (34 codes, 43
  rows, plus the seeded 10-Supported sample).

## 2026-12-02: user review and final report (planner record)

- User overrides (2 codes, 3 rows), file
  `build/codex-dev/s6c/blind/overrides-user.json` (`b2aace67…f4ac5`),
  bound to the same four hashes. Disagreements with the QA labeller:
  - **C005** (answer-two-07, exact-fixed): QA Wrong → user **Partial**. The
    reply gives the correct hire price and labels the other date as the
    overflow booking, so it omits the skip arrival date rather than
    assigning it the wrong date. Borderline.
  - **C013** (diagnostic-bait-04, both prompts): QA Wrong → user
    **Non-responsive**. "80 gsm" correctly describes the paper weight; it
    neither gives dimensions nor declines.
- User rulings (`user-rulings.json`):
  - contradiction replies that silently pick one value stay **Wrong**,
    `notedConflict: false`;
  - replies after a raw retrieval status INCOMPLETE (QUERY_LIMIT) with
    usable evidence and no typed error are judged on the reply (C021/C027
    Supported, C083/C101 Partial). The typed `RETRIEVAL_INCOMPLETE` stays
    Error under the frozen rubric.
- The seeded 10-Supported sample had no overrides.
- Final report (QA labels with user overrides): `report.md` `c6b42225…`,
  `report.json` `381a22db…`; QA-only copy in
  `build/codex-dev/s6c/blind/report-qa-only/`. Gate figures are unchanged
  from the preliminary table (v1 40/50, 40/41, 18/20; exact-fixed 39/50,
  39/41, 16/20; bait non-abstentions 2 each).
- An independent gate audit (fresh agent) is checking binding and
  recomputing the gates before the outcome is recorded as final.

## 2026-12-02: independent gate audit and final outcome (planner record)

- Fresh audit (`build/qa-s6c-gate-audit-2026-12-02/audit.md`), own scripts,
  not the scorer's `score`/`report`; 95/95 checks passed.
  - **Binding OK:** every hash recomputes (decisions, capture, fixture lock
    and all 17 files, library aggregate, q1 lock, blind codes, map, labels,
    overrides, reports); run copies are byte-identical to the repo, and the
    scorer is unchanged since the run.
  - **Capture valid and the qualification run:** the only other heldout-v2
    folder is the assets-only check.
  - **Blind chain intact:** keys and codes reproduce, no candidate leakage,
    labels map exactly, overrides touch only C005 and C013, the seeded
    sample and review list reproduce.
  - Recomputed figures equal `report.json` and the planner's table.
    Eligible items (41) are the same for both prompts.
  - Corrections to earlier records: the four incomplete-retrieval codes
    cover **6 rows** (C021 and C027 occur in both prompts). The 6.5 GB was
    the pre-launch reading; the capture records 6.29 GB before the first
    load.
- **Final S6c result (frozen rule):**
  - Gate A: both fail (Supported 40, 39 < 45; Abstained 18, 16 < 19).
  - Gate B: both fail on Abstained < 19/20. Supported given packing passes
    (v1 40/41 = 97.6%, exact-fixed 39/41 = 95.1%; unconditional 40/50 and
    39/50; packing coverage 41/50 each).
  - Gate C fails (exact-fixed below v1 on Supported and Abstained; bait 2
    vs 2).
  - **Outcome row 2: nothing adopted; recorded as a failed qualification.
    `grounded-prompt-v1` stays the default. Near-miss and refusal work moves
    after semantic recall.**
  - Neither user ruling can change a gate (treating the 6 incomplete-retrieval
    rows as Error still gives row 2).
- Sensitivity (reported, not applied): a single shared near-miss code
  relabelled to Abstained would give v1 gate B and row 1, but none of the
  candidates for that contains the explicit decline that rubric step 8
  requires.
- What the run shows: when the gold passage is packed, both prompts answer
  correctly (≥ 95%). The losses are retrieval (9/50 answerable items not
  packed, mostly paraphrases) and declining near-miss questions (2/4 for
  both prompts). exact-fixed also restated nearby facts on 2 missing-detail
  items.
- v2 is now spent: a qualification fixture, never used for tuning; any
  later run on it is diagnostic only.
