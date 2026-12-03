# P2 S1 retrieval study, phase 1 (development diagnostics)

Date: 2026-12-02. Branch `dev`, baseline HEAD `621d700`. Scope: `planning/P2_SLICE_PLAN_V1.md`
"S1" (2026-12-02 rescope and "Measures") and `planning/P2_SEMANTIC_SEARCH_CONTRACT.md`
"Prospective amendment".

**Status.** These are development diagnostics on fixtures that have already been seen. They are
not qualification. They say nothing about S24 behaviour, latency, abstention, Supported rates,
semantic enablement, M1 acceptance or P2 completion. `answer-quality-v2` is excluded entirely:
the tooling refuses it before opening any file. A test runs `prepare` and `retained-only` under a
file-access guard and checks that neither reads a v2 path, and that `score answer-quality-v2` is
refused without reading one. (The phase-1 QA guard probe also covered the other modes.)

## Configurations

| Name | What it is | Inputs |
| --- | --- | --- |
| `lexical` | **Production retriever**: FTS4 with custom weighted term coverage (`PassageIndex`, `PassageRules`, `PassageRanking`, real `Library.sq` schema), run through `SourcesRepository.retrievePassages` on the JVM SQLDelight driver. It is not BM25. | All three allowed fixtures |
| `use-qa` | Retained USE-QA vectors, cosine descending, exact ties broken by passage ID ascending (the fixture's `rankingPolicy`), top 50, no cutoff | `semantic-retrieval-v1` only |
| `use-qa-calibrated` | Same ranking after the existing calibrated cutoff (0.8422642668438602, calibration split only, existing `calibrationPolicy`) | `semantic-retrieval-v1` only |
| `rrf` | Equal-weight reciprocal rank fusion of `lexical` (as returned, at most 8, original status kept) and cutoff-free `use-qa` top 50. Score = Σ 1/(60 + rank), rank 1-based. Exact ties by passage ID ascending. No cutoff. Rule fixed in code before any lexical export existed. | `semantic-retrieval-v1` only |

No BM25 candidate was added. Dense and fusion comparisons on `answer-quality-v1` and
`answer-quality-dev-v1` are **UNAVAILABLE**: no retained vectors exist for those inputs, and none
were generated, reused or substituted. The Android encoder is not a host encoder.

## Packing (same for every configuration)

Each configuration's candidates go through the production packer `GroundedPrompt.assemble` with the
app's defaults: `ChatContextProfile.EXTENDED_4096` (the app's `CHAT_CONTEXT_TOKENS` = 4096, output
512), `RequestScope.SOURCES`, `SourcesPromptText.V1` (`grounded-prompt-v1`), budget
`gemma4-e2b-byte-bound-v2`, single-turn (no history), retrieval text budget
`GroundedPrompt.retrievalTextBudget` = 3,360 UTF-8 bytes. The instruction and delimiters cost 417
bound units on every query. grounded-prompt-v1 renders no titles, so title cost is 0 (recorded
per query). For `lexical`, the packer gets the retriever's returned passages. For `use-qa` and the
calibrated variant, the first 8 candidates pass an in-test Kotlin copy of the production
whole-passage text-admission rule (3,360 bytes), then the same packer. That copy has no differential
check against the production fetch and was never exercised: it dropped no candidate in any of the
120 dense rows (largest offered text 973 bytes). The phase-1 `rrf` row used the same copy; the
current `hybrid` row goes through the production retriever instead (see the phase-2 checkpoint).

**All-required-evidence packing coverage (single-turn)**: an answerable query counts only if every required
passage is among the passages the packer actually placed (at most four, whole passages). A relevant
fifth hit, or one of two required passages, does not count. It is measured with an empty history
(the current question only), not "after real history costs" as the S1 Measures define coverage, so
it is an upper bound for follow-up turns.

On these fixtures the four-passage cap, not the token budget, is what stops packing: whenever four
or more passages were offered, four were packed (largest bound 2,262 of 3,584 input units).

## Identity checks on the retained vectors (all refuse with a non-zero exit)

- `benchmarks/results/p2-semantic-gate-8SCUVh/encoder.json` SHA-256 `356e76e2…11a4`; run
  `e1671616-0078-4139-9699-9b46677e2f0f`; complete collection, cleanup confirmed.
- Fixture `semantic-retrieval-v1.json` SHA-256 `32f9d6d2…5abe`; the retained `fixture.lock.json`
  equals `planning/fixtures/semantic-retrieval-v1.lock.json`.
- Encoder identity equals the fixture's candidate: artifact `89ad3c74…9749`, tokenizer
  `ab32418a…c420`, runtime `com.google.mediapipe:tasks-text:1.1.1`, format
  `USE_RESPONSE_TEXT_SDK_BYTES_V1`, transport `mediapipe-packet-bytes-v1`, head 0, 100 dimensions,
  `SDK_L2` normalization, token limit 192.
- 94 rows in order (34 passages, 60 queries): ID, kind, and `textSha256` equal to SHA-256 of the
  exact fixture text (so no title prefix and no changed text). Every vector has 100 finite values
  with L2 norm within 0.01 of 1.
- **Reproduction**: the recomputed cutoff and calibrated per-language Recall@5/nDCG@10 must equal
  the recorded `quality.json` exactly (English 0.45/0.45). They do. Since S1P1-F1 the check also
  requires the recorded languages to equal the fixture's (en, sw, ja), compares every recorded field
  (counts, false-match rate against unanswerable-with-hits, the pass flag against the fixture
  thresholds) and refuses an unknown or missing field, and `quality.json` is pinned by SHA-256
  `8bea0201…c682f`.

Production segmentation was compared with the fixture units: 0 differences on all three fixtures
(each semantic passage is one production passage; answer-quality units equal the locked golden
boundaries). Any difference would be written to `segmentationDifferences` and the scorer refuses.

## Results

Recall@5 and nDCG@10 use the existing definitions (`scripts/semantic-quality.mjs` `queryMetrics`:
graded gain 2^g − 1; answer-quality required passages are grade 1). All rows are cutoff-free except
`use-qa-calibrated`. Lexical returns at most 8 passages, so its nDCG@10 is over at most 8 hits.
"Unanswerable with hits" counts unanswerable queries that got any result. It is not a calibrated
false-match rate: no configuration other than `use-qa-calibrated` has an abstention boundary.

| Fixture | Configuration | Group | Answerable / unanswerable | Recall@5 | nDCG@10 | All-required packed (single-turn) | Unanswerable with hits |
| --- | --- | --- | --- | --- | --- | --- | --- |
| semantic-retrieval-v1 | lexical | en (required) | 20/20 | 0.950 | 0.913 | 19/20 | 19/20 |
| semantic-retrieval-v1 | use-qa | en | 20/20 | 1.000 | 0.963 | 20/20 | 20/20 |
| semantic-retrieval-v1 | use-qa-calibrated | en | 20/20 | 0.450 | 0.450 | 9/20 | 0/20 |
| semantic-retrieval-v1 | rrf | en | 20/20 | 0.950 | 0.947 | 19/20 | 20/20 |
| semantic-retrieval-v1 | all four | sw (diagnostic) | 3/1 | 0.000 | 0.000 | 0/3 | lexical 0/1, use-qa 1/1, calibrated 0/1, rrf 1/1 |
| semantic-retrieval-v1 | all four | ja (diagnostic) | 3/1 | 0.000 | 0.000 | 0/3 | lexical 0/1, use-qa 1/1, calibrated 0/1, rrf 1/1 |
| answer-quality-v1 | lexical | evaluation | 50/20 | 0.860 | 0.843 | 43/50 | 20/20 |
| answer-quality-v1 | lexical | tuning | 8/2 | 1.000 | 0.954 | 8/8 | 2/2 |
| answer-quality-v1 | lexical | diagnostic | 6/0 | 1.000 | 1.000 | 6/6 | - |
| answer-quality-dev-v1 | lexical | evaluation | 14/20 | 1.000 | 1.000 | 14/14 | 20/20 |
| answer-quality-dev-v1 | lexical | diagnostic | 3/0 | 1.000 | 1.000 | 3/3 | - |
| answer-quality-v1, answer-quality-dev-v1 | use-qa, use-qa-calibrated, rrf | all | - | UNAVAILABLE | UNAVAILABLE | UNAVAILABLE | - |

answer-quality-v1 by set (lexical): answer-one 30/30 packed, answer-two 10/10, answer-paraphrase
3/10. The 7 misses are paraphrases 01, 02, 05, 06, 07, 08 and 10. In each, the gold passage is
missing from the top 5 and from the pack. `answer-paraphrase-06` misses **only because of tie
order**: its gold passage (`neruvett-side-notes.txt:0-383`) scores 0.100030517578125, exactly the
same as the passages at ranks 3 to 8, and ascending row ID (import order) puts it at rank 7. Under
another import order it could pack, which would give 44/50. The other six are not tie-dependent in
this way.

**Differential check against history.** These lexical v1 numbers match the earlier S6 host
estimate and the S6 device result in `docs/P2_ANSWER_QUALITY_RESULTS.md` (43/50 gold packed,
paraphrase 3/10, the same 7 items). They also match its 3,360-byte text budget. The dev export
packs every gold passage, which agrees with the JavaScript host estimate that the dev fixture
validator (`scripts/answer-quality.mjs`) already requires.

**semantic-retrieval-v1 English, per query.** Lexical misses `eval12` (gold ranked outside the
returned 8). It ranks the gold second for `eval10` and `eval15`. USE-QA ranks the gold first or
second on all 20. RRF fixes `eval10` but still misses `eval12` (gold at fusion rank 9), and it keeps
`eval15` at rank 2.

**Multi-field failures.** Multi-field queries need two or more required passages: 2 semantic, 16
v1 and 7 dev.

- No configuration fails a multi-field query on the cutoff-free rows.
- `use-qa-calibrated` fails `eval01` and `eval07` (multi-field).
- On v1, no answer-two item fails.

**Entity grouping withdrawn (S1P1-F3).** The phase-1 entity rule (a capitalised word after the first
word, ignoring "I") flagged 7 of the semantic queries but every answer-quality item (92/92 v1,
40/40 dev), because every answer-quality question names a fictional project or person. On those
sets the "entity failures" were therefore just the full failure list and carried no information.
The rule was chosen after the hand-picked list it replaced, so it cannot be shown to have been
declared before scoring. The tooling no longer reports an entity column. An entity analysis
needs a discriminating rule declared before it is applied to new data.

**Ties and bounded work.** Every ranking is deterministic: two export runs were byte-identical.

- Lexical breaks exact ties by ascending passage row ID, which is import order. 47 of 60 semantic
  queries and all 92 v1 items have at least one exact tie in their top 10, so import order decides
  some positions.
- USE-QA had no exact ties. RRF had ties in 6 queries, broken by passage ID.

Lexical work against the contract limits:

| Bound | Contract limit | Largest value |
| --- | --- | --- |
| Posting rows scanned (observed) | 4,096 | 169 |
| Keyword candidates (computed bound `min(scanned, passages, 50)`, not observed) | 50 | 50 |
| Passages fetched | 8 | 8 |
| Fetched text | 64 KiB | 2,961 bytes |
| Open cursors | 1 | 1 |

No query was incomplete. No query hit `QUERY_LIMIT`: none of these fixtures has more than 8
content terms.

Dense work: 34 cosine comparisons per query, 94 vectors (37,600 float32 bytes), within the
128-vector / 2 MiB batch, 50 vector candidates and 100 merged candidates. No reranking.

## What this can and cannot support

- **Can:** on the exposed semantic-v1 English set, production lexical already reaches 0.95 Recall@5
  and 19/20 all-required packing. Cutoff-free USE-QA reaches 1.00 and 20/20. Equal-weight RRF
  improves nDCG (0.913 → 0.947) but not Recall@5 or packing. The control therefore shows at most
  a one-query ranking gap on English. That is not a meaningful gap to justify replacement-encoder
  work, so none was investigated.
- **Can:** on answer-quality-v1, packing failures are lexical paraphrase misses (7/10 paraphrases).
  This matches the documented S6 finding.
- **Cannot:** show whether dense or fused ranking would fix those paraphrase misses. No vectors
  exist for the answer-quality inputs, so that comparison is unavailable. It is not a pass.
- **Cannot:** support any abstention claim. Cutoff-free lexical, USE-QA and RRF return hits for
  nearly every unanswerable query. The calibrated cutoff removes those hits but packs only 9/20.
  Similarity is not factual support.
- **Cannot:** support any multilingual claim. Swahili and Japanese are 0 for every configuration
  (3 answerable queries each, diagnostic only).

## Limitations

- Small exposed sets: 20 English answerable semantic queries, 50 v1 and 14 dev answerable items.
  One query is 0.05 of English Recall@5. Treat differences as directional only.
- Semantic-v1 passages are one sentence each, one per source, so packing four of them is easy.
  Packing pressure on this set is far below real libraries.
- Fusion parameters were not tuned. That is deliberate: k = 60, equal weights, no cutoff. No other
  fusion was tried. Fusion with an abstention boundary is not defined here.
- Lexical tie order depends on import order. Here that is fixture order (semantic) and sorted file
  name (answer-quality). The device harness's order was not re-verified.
- The export runs the production code on JDBC SQLite in memory. That does not establish SQLCipher
  or Android parity, deadline behaviour (the export pins the monotonic clock so output does not
  depend on host speed) or cancellation. The five-second deadline and native ownership remain
  enablement prerequisites.
- The phase-1 table measures single-turn packing with no history or titles. Phase 2 adds a
  separate single-turn titled experiment. Packing with history remains unmeasured by the study.
- `QUERY_LIMIT` and scan caps were not exercised by any fixture. Their behaviour needs the planned
  synthetic long-query and multi-entity cases.

## How to reproduce

```bash
# 1. Prepare the fixture input and retained dense ranking plan.
node scripts/retrieval_bakeoff/run.mjs prepare
# 2. Export with the JVM test under the shared Gradle lock. The test starts no subprocesses.
P2_S1_EXPORT=1 ./gradlew --offline :shared:jvmTest \
  --tests 'dev.edgecompanion.core.sources.bakeoff.RetrievalBakeoffExportTest' --rerun
# 3. Score the export (writes build/retrieval-bakeoff/report.json and prints the table).
node scripts/retrieval_bakeoff/run.mjs score
# Retained-vector-only scoring, no export needed:
node scripts/retrieval_bakeoff/run.mjs retained-only
# Tests
node --test scripts/retrieval_bakeoff/*.test.mjs
```

The exports (`build/retrieval-bakeoff/<fixture>-lexical.json`, `semantic-retrieval-v1-packs.json`)
hold the ranked passage IDs with scores, status, reason, `queryTermsTruncated`, coverage, scan,
fetch and byte counts, and the offered and packed IDs with their budget figures. They are
deterministic: two runs were byte-identical.

## 2026-12-02 phase-2 checkpoint

Hybrid ranking and source titles remain opt-in plumbing. No semantic
producer calls the hybrid path, and the app still uses the untitled
`grounded-prompt-v1` passage format and lexical retrieval. The table above
comes from the phase-1 study. Its independent review applies to the start
snapshot identified in the QA report.

- Equal-weight RRF still uses k = 60. The dense leg orders finite scores
  descending and breaks ties by ascending passage ID. The final read
  transaction checks at most 50 semantic IDs for ready live rows before
  fetching text. A stale leg reports lexical fallback. Cancellation,
  deadline and context invalidation discard the result, and the existing
  lexical `QUERY_LIMIT` and scan-cap status remain visible.
- Opt-in titles are omitted when they exceed 120 UTF-8 bytes or fail the
  existing marker and control checks. The shared assembler charges rendered
  title bytes against the request and records which title and passage span
  it actually used. Title provenance is in the assembly result. Adoption
  still requires session wiring and persisted grounding provenance.
- The ordinary memory slot preserves the current message and the most
  recent complete turn when it fits. It then considers at most 20 memories
  and at most 360 UTF-8 bytes of whole rendered memory text before admitting
  passages and older turns. Explicit SOURCES turns keep the passage-only
  contract. An empty memory slot preserves the existing request bytes.
- PDF import retains its 64 KiB UTF-8 indexed-text ceiling and typed
  `INDEX_CAPACITY` condition. Indexing 500,000 UTF-16 units would require
  up to about 1,954 passages per revision with the current nonfinal floor.
  A higher limit needs capacity, reservation and publication checks across
  the full library. The original PDF byte/page bounds are separate.

Synthetic JVM regressions cover query limits, multi-entity packing,
stale semantic IDs, cancellation, titles and memory budget priority.
Independent round-3 QA passed the gated JVM export, the 110 filtered JVM
tests and the 373-test full JVM suite with two opt-in skips. These were
host checks. The phase-2 hybrid differential check covered 24 of 60
semantic queries, where fewer than eight lexical results were available
and the lexical fetch had no text-budget stop. The other queries relied
on the exported shared implementation.

The round-3 titled experiment packed the same passages as untitled on
all three fixtures, with zero displaced queries. The largest observed
title cost was 72 bound units for semantic-v1, 143 for answer-quality-v1
and 148 for answer-quality-dev-v1. These measurements use the round-3
snapshot and single-turn prompts.

## 2026-12-02 round-3 QA fixes (S1P1-F1 to F6)

Scripts and this document only; `answer-quality-v2` stays excluded and no configuration was tuned.

- **F1.** The reproduction check is stricter and `quality.json` is hash-pinned (see "Identity
  checks").
- **F2.** `answer-paraphrase-06` is named as tie-order-dependent (see "Results").
- **F3.** The non-discriminating entity rule and its report fields were removed.
- **F4.** The v2-guard, text-admission, keyword-candidate and single-turn wording above was
  corrected. The table's packing column is labelled "single-turn", in the printed table and here.
- **F5.** Exports record `sourceSha256`, a hash over the production files listed in
  `scripts/retrieval_bakeoff/production-sources.txt` (`PassageIndex`, `PassageRules`,
  `PassageRanking`, `PassageFusion`, `GroundedPrompt`, `Library.sq` and their budget inputs). The scorer
  recomputes it and refuses a lexical or pack export bound to other sources, so an UP-TO-DATE Gradle
  run cannot leave a silently stale export. The JVM export honours `RETRIEVAL_BAKEOFF_WORK_DIR`.
- **F6.** New Node tests kill the surviving mutations: hybrid dropping or relabelling the lexical
  status (`QUERY_LIMIT`, `queryTermsTruncated`, executed mode), hybrid scored with the `use-qa`
  pack, the multi-field rule changed to `>= 1`, and the reproduction check ignoring nDCG, counts,
  false matches, the pass flag, a language or a field. `node --test scripts/retrieval_bakeoff/*.test.mjs`:
  18/18 passed.

**Re-run (14:35Z).** `run.mjs prepare`, the gated JVM export (`P2_S1_EXPORT=1 … --rerun`, under the
shared lock) and `run.mjs score` all exited 0. The new exports are deep-equal to the previous ones
apart from the added `sourceSha256`. The printed comparison table is byte-identical to the one the
round-2 tooling produced; only the packing header label changed to "(single-turn)". The report
differs only by the removed entity fields, the new `packingScope` note and the reproduction block
(sorted languages plus the pinned hash). Against the phase-1 table above, the current tooling's
`hybrid` row (shared `PassageFusion` over the production lexical top 50) gives English nDCG@10
0.948 rather than the phase-1 script `rrf` 0.947 (at most 8 lexical hits); Recall@5, packing and
unanswerable-with-hits are unchanged. The phase-1 rows are kept as recorded.

## 2026-12-02 round-4 QA fixes

The titled export records separate passage and label costs and title costs
for the offered passages. The scorer checks the full bound for every pack
and, when a passage is displaced, verifies that the next untitled passage
would have fit and that the candidate's title costs put it over budget.
Opt-in titles share the trusted passage marker line. A bare `Source title:`
line is quoted passage text. Title and ordinary memory validation
reject BMP and supplementary format characters, including ZWNJ, ZWJ and
the Tags block. Default passage handling and explicit SOURCES scope are
unchanged.

The export manifest also binds the JVM export test and the fixture database
helper. A fresh gated export is required for the revised verifier. The
Node bake-off tests passed. The round-4 JVM regressions and export await
execution outside the Gradle-blocked sandbox. Historical results above
remain bound to their respective review snapshots.

## 2026-12-02 round-6 retrieval fixes

- **R4-F1.** Numbered label lookalikes with at-signs are rejected even with
  trailing words. A bare `PASSAGE n Source title:` lookalike is reserved in
  both titled and untitled packing. Ordinary numbered headings remain
  eligible, and the rendered `grounded-prompt-v1` format stays the same.
- **R4-F2.** Marker detection folds supplementary format characters using
  the same code-point check as title and memory validation. That comparison
  does not rewrite the text of a passage that passes validation.
- **R4-F3.** The cancellation regression uses the final lexical context
  read as its trigger. It requires cancellation before the semantic
  eligibility query and checks that no passage text was fetched.
- **R4-F4.** Verifier tests cover the exact input limit, one byte over it,
  and an untitled passage that would already be over budget. Each of the
  two round-4 Node mutants fails the new test in isolation.

The 23 Node bake-off tests passed. The round-7 planner baseline also passed
the JVM regressions, and the round-7 source-bound export reproduced the
round-5 comparison table. [Round-7 baseline](../build/p2-unblock/planner-baseline-r7.log) · [Round-7 export](../build/p2-unblock/planner-export-r7.log)

Round 8 widens the numbered-label exclusions to cover punctuation after a
number, case variants, and repeated spaces in `Source title:`. The ordinary
`PASSAGE 3 Reading notes` heading remains eligible.

The round-8 planner baseline and shared JVM rerun passed. The round-8 export
reproduced the round-7 comparison table.
[Round-8 baseline](../build/p2-unblock/planner-baseline-r8.log) · [Round-8 shared JVM](../build/p2-unblock/planner-baseline-r8-sharedjvm.log) · [Round-8 export](../build/p2-unblock/planner-export-r8.log)

### 2026-12-03 round-9 boundary follow-up

**R8-F1.** At-sign forms of `BEGIN PASSAGES` and `END PASSAGES` now accept
any ASCII case in the exclusion check. The marker regexes use explicit ASCII
case pairs for numbered labels and title fields too, so JVM and Android
regex case folding cannot widen the set. Bare uppercase boundaries remain
reserved. Bare mixed-case prose and non-ASCII case lookalikes such as `ſ`
remain eligible and are packed verbatim.

The round-9 planner baseline passed with 402 shared JVM tests (2 skipped),
57 UI JVM tests and 254 Android host tests. The debug APK, lint, SQLDelight
migration verification and Android test APK tasks also passed. The export
reproduced the round-8 comparison table. Fresh round-9 QA passed at host scope
with no findings.
[Round-9 baseline](../build/p2-unblock/planner-baseline-r9.log) · [Round-9 export](../build/p2-unblock/planner-export-r9.log) · [Round-9 QA](../build/qa-p2-round9-2026-12-03/review.md)
