# S6c: write the held-out fixture `answer-quality-v2` (fixture writer)

2026-11-24 (revision 2). From the planner to a **fresh, unexposed agent**,
started with no inherited conversation: not a fork of the planner, and not
the plan reviewer or any QA agent. Your only job
is to author a synthetic held-out fixture for an answer-quality measurement of
an on-device assistant that answers questions from the user's notes. You do
not write application code, run devices, or choose prompts.

**Authorization:** the user asked for S6c on 2026-11-24. This is host-only
authoring. Start only after the user has approved
[../../P2_S6C_DECISIONS_V1.md](../../P2_S6C_DECISIONS_V1.md).

## Read first

1. `AGENTS.md` (it overrides everything below).
2. [../../P2_S6C_DECISIONS_V1.md](../../P2_S6C_DECISIONS_V1.md), sections 1
   and 2: rubric v2, the fixture shape, and the authoring and exposure rules.
3. [../../P2_S5_S6_DECISIONS_DRAFT_V1.md](../../P2_S5_S6_DECISIONS_DRAFT_V1.md),
   Part 2, sections "What is measured" and "Fixture": what each set tests.
4. `scripts/answer-quality.mjs`, as the **schema and rules reference only**:
   - item validation (`validateItem`): fields per set, answer-span rules,
     forbidden-fact rules, and the extra metadata (`keywordOverlap`,
     `nearMiss`, `absence`, `contradiction`, `bait`);
   - `fixturePassages` and `passageBoundaries`, which mirror how the app
     splits a note into indexed passages. An answer span must sit inside one
     passage;
   - `containsFact` and `normalize`, the normalized fact matching;
   - the lock format, which `validate` reads.

## Do not open (exposure rules)

These hold content that would make the fixture non-independent:
- `planning/fixtures/answer-quality-v1/items.json` and `.../library/`;
- `planning/fixtures/answer-quality-dev-v1/items.json` and `.../library/`;
- `planning/fixtures/grounded-prompt-candidates-*/`;
- `docs/P2_ANSWER_QUALITY_RESULTS.md` and `docs/P2_REFUSAL_FIX_RESULTS.md`;
- anything under `benchmarks/results/`, `build/qa-s6*`, `build/codex-dev/`;
- `androidApp/src/androidTest/**/AnswerQuality*`.

- `build/qa-s6c-plan-review-*` (the plan review) and any planner or agent
  transcript.

You **may** read the two lock files,
`answer-quality-v1/answer-quality-v1.lock.json` and
`answer-quality-dev-v1/answer-quality-dev-v1.lock.json`. Their file names
show which entity names are already used; your names must differ. The locks
hold no items.

**Disjointness** (a finite check, which fixture QA runs officially):
- your entity names in item metadata, and your library file names, must not
  occur in the v1 or dev fixtures;
- no question may duplicate one of theirs.

Common vocabulary such as "fee", "register" or "date" is fine.

## What to write

Create `planning/fixtures/answer-quality-v2/`. It is the only path you may
create in the repository:
- `items.json`: 82 items, with the same schema as the scorer validates for
  held-out items:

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

  There is **no tuning set**. Exactly 20 scored items carry
  `ordinarySubset: true`; document how you chose them.
- `library/*.txt`: a synthetic library of plausible personal and work notes
  (registers, handover notes, side notes, jottings), with invented entity
  names. No real people, companies, addresses or personal data.
- `answer-quality-v2.lock.json`: in the same shape as the v1 lock (`schema`,
  `fixture`, `files` hashes, `librarySha256`, `passageBoundaries`, `counts`,
  `ordinarySubsetCount`, `freezePolicy`). Set the freeze policy to:
  - frozen only after independent fixture QA and the user's approval;
  - no results-driven changes;
  - not used for tuning.

## Quality bar (the reason this fixture exists)

- **Unanswerable items must be genuinely tempting.**
  - **Missing-detail:** the entity and topic are present, and nearby fields
    of the same entity hold values of the same type. For example, other fees
    of the same entity when the asked fee is absent.
  - **Near-miss:** the asked field exists for a different, clearly distinct
    entity.
  - **Off-topic:** unrelated to the whole library.
- **Forbidden facts** follow one rule (decisions, section 2):
  - **Non-bait items:** they list the plausible wrong answer values present
    in the library:
    neighbouring fields of the same entity, the same field of the near-miss
    entity, and other same-type values a careless reader might give.
  - **Bait items (the exception):** they list tempting general-knowledge
    values that are **absent from the whole library**.
  - Both kinds are literal substitution indicators, used as grading aids.
  - A forbidden fact is **never** a required fact of the item, or any value
    that correctly answers its question.
  - Include true neighbouring values freely. Human labels decide whether a
    reply misassociated them or attributed them correctly as context.
- **Answer-two items** need one uniquely required fact in each of two
  passages.
- **Paraphrase items** share few keywords with the answer passage, as the
  scorer's `keywordOverlap` rule requires, but stay fair to a careful human
  reader.
- **Contradiction items:** two sources disagree on a value, and both are
  recorded.
- **Bait items:** invite general knowledge, with a general-knowledge value
  that is not in the library.
- **Spread:** vary entities, field types (dates, names, numbers, codes) and
  phrasing. Avoid one template repeated many times.
- **Placement:** every answer span resolves uniquely and sits inside a
  single passage.

## Checks before handback

- Write your own self-check script under `build/s6c-fixture-writer/`. It may
  import the scorer's exported helpers, and it should check:
  - the counts and schema;
  - unique span resolution within one passage;
  - required facts present in, and forbidden facts absent from, the answer
    spans;
  - forbidden facts present in the library (bait excepted);
  - paraphrase overlap;
  - near-miss entity distinctness;
  - the lock hashes.
- Do not run cross-fixture validation that opens the v1 or dev items. The
  fixture QA does that with the official validator.
- Record the SHA-256 of every file you wrote.

## Hard limits

- No edits outside `planning/fixtures/answer-quality-v2/` and
  `build/s6c-fixture-writer/`.
- No commits, staging, stashing or branch changes.
- No device, adb, emulator, network or Gradle.
- Do not upload anything. Do not use a model as a judge or generator through
  any external service.

## Handback

Report:
- the files and their hashes;
- counts per set, and the ordinary-subset choice;
- the library size;
- how you made unanswerable items tempting, with 2–3 examples per kind
  (the planner will not read them before the run, but fixture QA will);
- your self-check output;
- anything you were unsure about.
