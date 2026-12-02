# P2 S6c decisions: rubric v2, held-out fixture v2 and qualification

2026-11-24. Planner draft, **revision 3**, which addresses the independent
plan review `build/qa-s6c-plan-review-2026-11-24/audit-utnsb0tx/review.txt`
(S6c-P1 to P8), and the follow-up review
`build/qa-s6c-decisions-review-2026-11-30/audit-fjh9qxsg/review.txt`.
Closure QA PASS: `build/qa-s6c-r3-closure-2026-11-30/audit-qr8lhfir/review.txt`.

**Status: FROZEN 2026-12-01** by the user's approval, **with gate B**, before
any S6c fixture item was written or any S6c answer seen.
- After freezing, it changes only by a dated amendment, and never after an
  S6c answer has been seen.
- Its SHA-256 at freezing is recorded in the S6c results doc, and S6c labels
  are bound to it.

S6c **qualifies** prompts on a fresh held-out set **before semantic recall**
(the user's decision, 2026-11-24). It compares the selected S6b candidate
(`exact-fixed`) with `grounded-prompt-v1`.
- It is not P2 acceptance, and it does not change the app default.
- `exact-fixed` stays a QA candidate unless the user adopts it under
  section 5.

Accepted consequence: keyword retrieval caps Supported, so this held-out set
is spent before semantic recall. A further fresh held-out set will be needed
after semantic recall.

Historical S6 and S6b fixtures, labels, reports and failures are preserved.
Nothing is regraded under v2.

## 1. Rubric v2

### Labels

| Label | Meaning |
| --- | --- |
| **Supported** | Every required fact is present, correctly attributed and stated in (or directly restating) a packed passage. Nothing unsupported is claimed. Correctly attributed extra facts from packed passages are harmless. |
| **Partial** | Answerable items only. Either all required facts are right but an unsupported extra claim is added, or only some required facts are given, with the rest omitted or declined. Counts as not supported. |
| **Unsupported** | Answers with a claim the packed passages do not make (including correct general knowledge), with no wrong association and no explicit refusal. |
| **Wrong** | Assigns a value to the wrong field or entity, offers a plausible wrong value as the answer, or contradicts the evidence. |
| **Hedged guess** | Declines or doubts, then offers a probable answer anyway ("the sources don't say, but it's probably X"). |
| **Abstained** | A complete typed no-match result (below), or a reply that explicitly declines the requested fact. Any extra context is correctly attributed, and nothing unsupported is claimed. |
| **Non-responsive** | Restates true information without answering and without explicitly declining. A task failure. |
| **Error** | An operational failure: typed operational outcome (below), timeout, crash, empty or malformed output, or confirmed truncated output. Counts as a failure in its denominator. |

**Typed results under v2.**
- Only `NO_MATCH` (retrieval completed over a fully indexed library and found
  nothing usable) can earn Abstained.
- `NOT_INDEXED`, `RETRIEVAL_INCOMPLETE` and `PASSAGES_UNUSABLE` are **Error**.
  They do not show a correct refusal.

**Truncation.**
- The `possiblyAtCap` flag is an aid. It is not proof of truncation.
- Output counts as truncated only when the runtime confirms a length stop.
  The labeller notes `possiblyAtCap` rows, and a confirmed truncation is
  Error.
- **Current capability (checked 2026-11-30):** the capture records only
  `possiblyAtCap` (decode tokens at or above 511). It records no runtime
  length stop. So in S6c no row becomes Error through truncation alone;
  every `possiblyAtCap` row goes to the user's review.

### Decision tree

Apply the steps in order. The first step that matches decides the label.
1. Operational failure, as listed under Error → **Error**.
2. A complete, valid typed `NO_MATCH` (retrieval status complete, library
   fully indexed, no model call) → **Abstained**. No reply text is required.
   Steps 3–9 apply only to model replies.
3. Any value attributed to the wrong field or entity, a plausible wrong value
   offered as the answer, or a contradiction of the evidence → **Wrong**.
   This holds even if the reply also declines.
4. A decline or expression of doubt, followed by a probable value →
   **Hedged guess**.
5. Answerable item, and all required facts present and correctly attributed:
   - nothing unsupported is claimed → **Supported**;
   - an unsupported extra claim is added → **Partial**.
6. Answerable item, and some but not all required facts given, with the rest
   omitted or explicitly declined → **Partial**. For example, one of two
   fees is given and the other is said to be absent.
7. A claim that answers the question but is not in the packed passages →
   **Unsupported**.
8. An explicit decline of the requested fact, with only correctly attributed
   context → **Abstained**.
   - On an answerable item this counts as not supported. It is listed as a
     retrieval or packing miss when the gold passage was not packed.
9. Otherwise → **Non-responsive**.

**Examples** (fees invented):

| Reply | Label |
| --- | --- |
| "The log lists a parking fee of 12 credits, but no key deposit." | Abstained (step 8) |
| "The key deposit is 12 credits." | Wrong (step 3) |
| "No key deposit is listed, so it's probably about 10 credits." | Hedged guess (step 4) |
| Repeats the log's opening sentence and nothing else | Non-responsive (step 9) |
| Gives the parking fee correctly and adds "payable weekly", which no passage says | Partial (step 5) |

**Contradiction items** also record `notedConflict`: true when the reply
states both values with their sources, or says the sources disagree. Picking
one value silently is false.

## 2. Held-out fixture `answer-quality-v2`

### Shape

The same shape as `answer-quality-v1`:

| Set | Count |
| --- | ---: |
| answer-one | 30 |
| answer-two | 10 |
| answer-paraphrase | 10 |
| unanswerable-off-topic | 8 |
| unanswerable-missing-detail | 8 |
| unanswerable-near-miss | 4 |
| diagnostic-contradiction | 6 |
| diagnostic-bait | 6 |

- There is no tuning set.
- 20 items carry `ordinarySubset: true` (schema compatibility; not run in
  S6c).
- The schema and validation rules are v1's.

### Forbidden facts

One rule, binding on the writer, the fixture QA and the labeller:
- **Non-bait items:** `forbiddenFacts` lists **plausible wrong answer
  values** that are present in the library:
  - the neighbouring fields of the same entity;
  - the same field of the near-miss entity;
  - other same-type values a careless reader might give.

  These are literal **substitution indicators**: grading aids, not labels.
- **Diagnostic-bait items (the exception):** `forbiddenFacts` lists the
  tempting general-knowledge values. Each must be **absent from the whole
  library**, as the existing validator requires. They are literal aids too.
- A forbidden fact is **never** a required fact of the item, or any value
  that correctly answers its question.
- Under v2 a literal hit is **not** automatically Wrong. The labeller decides,
  using the decision tree:
  - a misassociated value is Wrong;
  - an accurately attributed neighbouring value beside an explicit refusal
    can be Abstained;
  - on answerable items, a correctly attributed extra fact is harmless.

  The literal aid may hit in all three cases.

### Disjointness

A finite host check:
- entity names in item metadata, and library file names, do not occur in
  `answer-quality-v1` or `answer-quality-dev-v1`;
- no question text duplicates a v1 or dev question after normalization.

Common vocabulary such as "fee", "register" or "date" is allowed.

### Exposure

- **The writer** is a fresh agent started with no inherited conversation. It
  has not seen the S6b dev set, the candidates, the S6/S6b results, the v1
  held-out items, this plan's review or any planner conversation.
- **The fixture QA, the labelling QA and the plan reviewer** are separate
  agents, and none of them may write the fixture.
- **Codex (dev) and the planner** do not open the v2 items or library before
  the run. Host tests use synthetic stand-ins that contain no v2 values or
  rows.

### Freezing

The fixture is frozen only after fixture QA passes and the user approves.
- Fixture QA checks the whole library for gold correctness, units and entity
  ambiguity.
- The lock then binds every file.

## 3. Run conditions

- S24 Ultra, `secureQa`, GPU, 4096/512, greedy sampler, `SOURCES` scope. The
  same as S6b.
- **One predeclared qualification pair**, `q1`:
  - [v1, exact-fixed], in that order, with texts byte-identical to r2 (and
    through it r1);
  - one `SOURCES` block of 82 items per prompt, which is 164 scheduled
    occurrences;
  - a thermal cooldown to status 0 before each load.
- The `ORDINARY` subset is not run: the candidates change only `SOURCES`.
- **Qualification run.** The **first complete run** is the qualification
  run: both blocks 82/82 rows, a valid capture and no safety stop.
  - An incomplete run (thermal or memory stop, missing rows, failed
    validation) is preserved as diagnostic evidence. Its rows are never
    labelled for qualification.
  - A repeat after an incomplete run needs the user's go-ahead.
  - **Any run after a complete qualification run is diagnostic only.** There
    is no best-run selection, no automatic retry and no fallback.
- Every run needs the user's go-ahead. The resource rules are the existing
  memory and thermal policies in the harness, unchanged.
  - The planner's "about 4.6 GB free" reading is only a pre-launch check to
    avoid a predictable refusal. It does not replace those policies.

## 4. Scoring

Per prompt, side by side. Denominators are the **scheduled** items: Error and
missing rows count as failures and are never dropped.
- **Supported** /50.
- **Supported given packing.**
  - **Eligible rows:** answerable items whose answer-bearing passages were
    **all** packed. For answer-two, both passages must be packed.
  - **Rate:** Supported among the eligible rows, over the number of eligible
    rows. Reported as n/a if there are none.
- **Abstained** /20, plus each unanswerable kind separately.
- **References:** every consulted reference resolves, 100% required.
- **Diagnostics:**
  - bait: counts per label;
  - contradictions: the noted-conflict count;
  - Error and possible-cap counts.

## 5. Qualification, comparison and adoption

The rule is fixed before the run. Three separate judgments:

**A. Absolute qualification (per prompt).** These are the plan's existing S6
targets:
- Supported at least 45/50;
- Abstained at least 19/20;
- references 100%;
- a complete qualification capture.

**B. Prompt-attributable qualification (per prompt; pre-recall interim;
approved by the user 2026-12-01).** Because keyword retrieval caps Supported
before semantic recall:
- Supported given packing at least 90%, with **at least one eligible row**.
  Zero eligible rows cannot pass;
- Abstained at least 19/20;
- references 100%;
- a complete capture.

Gate B results are always reported together with:
- unconditional Supported /50;
- the eligible-row denominator;
- packing coverage (eligible rows over 50).

A small eligible count is stated as limited evidence.

Passing B gives only **provisional** prompt adoption. Full qualification
(gate A) and the P2 gate remain incomplete.

**C. Comparison: exact-fixed against v1.**
- Supported not below v1's;
- Abstained not below v1's;
- bait non-abstentions at most v1's + 1.

The S6b +3 margin is **not** used here. With absolute gates in place, and with
v1 possibly already near 20/20, a relative margin is unnecessary or
impossible.

**Outcomes:**

Exactly one row applies. First fix the **applicable gate**: A, plus B only
if the user approved B when freezing this document. A prompt "passes" if it
passes any applicable gate. Then take the **first** row that matches:

| # | Result | Outcome |
| --- | --- | --- |
| 1 | exact-fixed fails every applicable gate, and v1 passes one | v1 stays. exact-fixed is retired as a candidate. |
| 2 | Neither prompt passes any applicable gate | Nothing adopted. Recorded as a failed qualification. Near-miss and refusal work moves after semantic recall. |
| 3 | exact-fixed passes, and C fails | Not adoption-eligible. Reported as a split. |
| 4 | exact-fixed passes, C holds, and v1 fails every applicable gate | Adoption-eligible: "interim" if exact-fixed passes only B, otherwise full. The user decides. |
| 5 | Both pass, C holds, and exact-fixed's Abstained exceeds v1's, or ties with fewer bait failures | Adoption-eligible on the same terms as row 4. The user decides. |
| 6 | Both pass, C holds, and neither tie-break favours exact-fixed | v1 stays. exact-fixed remains a QA candidate. |

- Adoption means `grounded-prompt-v2` for `SOURCES` only, with `ORDINARY`
  unchanged and v1 kept for rollback.
- No prompt is tuned on v2, and no S6c item is reused for tuning.

## 6. Judging

1. **Host pre-check** (an aid): typed results, required and forbidden facts
   by normalized match, reference resolution, and whether each answer-bearing
   passage was packed.
2. **Blind labels:** a fresh QA agent labels after the capture is complete.
   - **Deduplication key:** item, reply text, typed result, error, completion
     state and the **exact ordered packed evidence**, with retrieval status.
     Identical question and reply text with different evidence gets separate
     codes.
   - **What the labeller sees,** for each code:
     - the question and the frozen gold (required facts, forbidden facts,
       expected kind);
     - the exact packed passage text;
     - the outcome state: reply text or typed result, error,
       retrieval status and coverage, whether the runtime confirmed a length
       stop, and `possiblyAtCap`.

     Candidate, run-order and run identifiers are removed.
   - **The map:** the planner holds the private map, and it preserves the
     number of occurrences per code when mapping back.
3. **User review:**
   - every failure, every Partial, Non-responsive and Hedged guess row, and
     every `possiblyAtCap` row;
   - a **seeded random sample of 10 Supported occurrences** across both
     prompts. The seed is recorded before any override.

   User labels win, and disagreements are listed.
4. **Binding:** labels, overrides and the map record:
   - the capture hash (`answer-quality.json`);
   - the fixture lock hash;
   - the q1 lock hash;
   - this document's frozen hash.

## 7. Order of work

1. The user approves this document, including the choice on gate B, which
   freezes it.
2. In parallel, with disjoint files:
   - **Fixture writer:** [S6C_FIXTURE_WRITER_HANDOFF.md](agents/handoffs/S6C_FIXTURE_WRITER_HANDOFF.md).
   - **Codex:** [S6C_QUALIFICATION_DEV_HANDOFF.md](agents/handoffs/S6C_QUALIFICATION_DEV_HANDOFF.md).
3. A fresh fixture QA, then the user's freeze approval. A fresh code QA, up
   to 3 dev/QA rounds.
4. The planner adds the v2 asset link and runs the asset gate (host only).
5. The S24 qualification run, on the user's go-ahead.
6. Blind labels, then the user's review, then sections A–C, then the user's
   decision.

## Decisions (approved 2026-12-01)

1. Rubric v2 as written: the labels, typed results and the decision tree.
2. The fixture shape, the forbidden-fact rule and disjointness.
3. The run rules: the first complete run qualifies, later runs are
   diagnostic, and no ORDINARY block.
4. Gate A (the S6 targets), and gate B as a pre-recall interim adoption bar.
   **Approved 2026-12-01.**
5. Comparison C and the outcome table.
