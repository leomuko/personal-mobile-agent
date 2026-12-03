# P2 Explicit Memory Results (Track B, 2026-12-02)

Feature-readiness record for the P2-07 explicit Memory checkpoint on `dev`
(baseline `621d700`, uncommitted). Host, build and API 37 debug-emulator
evidence is scoped by round below. No S24 run or P2 acceptance is claimed.

## Implemented

- **Schema (migration 8, schema v9).** `Memory.sq`, `migrations/8.sqm`, snapshot
  `8.db` (v8). Tables `memory` (stable ID, status `CONFIRMED`/`FORGOTTEN`,
  current revision, timestamps), `memory_revision` (status
  `CONFIRMED`/`SUPERSEDED`, origin `USER_ENTRY`/`USER_MESSAGE`/`ASSISTANT_MESSAGE`/`CORRECTION`
  (+ reserved `SOURCE`), opaque origin IDs) and FTS4 `memory_search`. Only the
  confirmed revision holds text, enforced by a CHECK constraint. All
  statements use `IF NOT EXISTS`, so the existing downgrade/reopen tests still
  work. Track C's migration 9 follows it.
- **Repository** (`core/memory/data/MemoryRepository.kt`). Synchronous owner on
  the session's serial lane. Covers list/search (keyset, literal AND terms),
  detail with revision metadata and origin visibility, create (explicit entry,
  or a reviewed message selection whose role is read from the database),
  correct (supersede, old text cleared, search row replaced, superseded
  metadata capped at 10), forget (search row and revisions deleted, text-free
  tombstone, ID never reused), the 1,000 confirmed-record quota, `STALE`
  optimistic revision checks, and bounded recall (at most 20 confirmed
  candidates matching content terms, read with the context epoch in one
  transaction).
- **Context fences.** Correct and forget call the existing
  `libraryQueries.advanceContext()` in the same transaction as the memory
  change. Every pre-existing message is fenced from
  automatic reuse but stays visible. An unchanged correction does not advance
  the epoch.
- **Admission barrier** (`ConversationSession`). Correct and forget run a
  pre-check first, so a stale, missing or invalid request does not interrupt
  chat. They then use the existing `ConversationAssistant.mutateContext`:
  revoke the active identity, commit, cancel/join, finish INTERRUPTED. Late
  completions fail the existing attempt context-epoch check. Uncertain native
  cleanup keeps the durable change, reports `CHAT_RESTART` and quarantines chat
  (existing `RESTART_REQUIRED`).
- **Recall in prompts** (`ConversationAssistant`, `GroundedPrompt`).
  This applies to ORDINARY requests, including retries. Recall runs after the
  attempt is durable, and the request is interrupted if the recall epoch
  differs from the snapshot epoch. The memory block (at most 360 UTF-8 bytes,
  unusable and marker text skipped) shares the verified `GemmaChatBudget`
  with the current message, recent turn, passages and older history. The
  saved message is never rewritten. Explicit SOURCES requests stay passage-only.
- **UI** (`ui/memory/**`, `values/memory_strings.xml`). Memory list with
  search, empty state and paging; detail with provenance, "Stored on this
  device" and revision history; Add, Correct (explains the context reset) and
  Forget confirmation (explains that recall stops, prior chat context is no
  longer reused, and visible chat and the draft are not erased). In both hosts,
  a chat message exposes "Remember this" through a touch-and-hold menu and
  accessibility action. That action opens a prefilled review dialog. The
  assistant-message wording asks the user to confirm
  the fact is true. Additive wiring is in `CompanionScreen`, `ConversationScreen`,
  `ConversationList`, `AppModule`, `MainActivity` and `SharedModule` (logged).

## Initial checkpoint checks

Passed (final checkpoint run, 09:33Z, with Track C's migration 9 present):
- `./gradlew :androidApp:assembleDebug :ui:jvmTest :androidApp:lintDebug :shared:verifySqlDelightMigration :androidApp:assembleDebugAndroidTest :shared:jvmTest`,
  exit 0. `:shared:jvmTest` 352 tests, 0 failures, 2 skipped. `:ui:jvmTest` 37 tests, 0 failures.
- New suites: `MemoryRepositoryTest` 8, `MemorySessionTest` 8, `MemoryViewModelTest` 6. Existing
  session/grounding/migration suites remain green, including `SourcesSessionTest`,
  `GroundedSessionTest`, `GroundingMigrationTest` and `PassageBackfillTest` (version guards now 10).
- `:shared:verifySqlDelightMigration` also passed earlier on migration 8 alone, before Track C's migration 9.

Failed: none in the final run. An intermediate run at 09:30Z had 3 failures, all in
Track C's in-progress `PdfIngestionRepositoryTest`; they no longer fail.

Blocked:
- At this checkpoint, emulator instrumentation was blocked: `MemoryPresentationTest` (Compose: empty, add,
  inspect, correct, forget-confirm, reviewed Remember) and `MemoryRestartTest`
  (seed/verify across `am force-stop`; run like
  `scripts/verify-conversation-restart.sh` with `-e memoryRestartPhase`). No
  emulator was attached and the AVD system image was missing (Track C log
  09:20Z). The later round 3 checks record the emulator runs.

Not run: `:shared:testAndroidHostTest` (androidMain unchanged), S24, native Gemma.

## Test coverage (fake runtime, request snapshots)

The tests prove that forgotten and corrected facts and fenced turns are absent
from later ordinary requests, retries and restart reconstruction, including a
process death right after the forget transaction. Visible history, the unsent
draft and independent memories survive. A forget during streaming discards the
late completion and blocks queued and retried requests. A new explicit user
message can reintroduce a fact, and post-fence turns become eligible again.
Stale or missing forgets do not interrupt a reply. SOURCES requests carry no
memories. The memory block stays within both its sub-budget and the verified
budget. The migration from `8.db` preserves messages, attempts, attachments,
the draft and draft scope, message search, sources and source search, and the
epoch and fence.

## Not done / open

- Explicit SOURCES requests intentionally use passage evidence only. The bounded
  memory slot is active for ORDINARY requests, including when they use passages.
- Source-origin memories and their retrieval exclusion on forget. (Optional linked chat-message removal was built in round 6; see below.)
- Chips showing which memories an answer used; model-proposed memory suggestions (out of scope).
- S24, a visual review against `02-conversation-memory.png`, both themes, 200% text and TalkBack.
- Forgotten-memory tombstones are small but unbounded.

## 2026-12-02 follow-up to Memory QA

- **B-F1.** Correction and forget rebuild the FTS4 table from the at most
  1,000 current confirmed revisions inside the same transaction as the
  revision change and context fence. A single-row FTS4 delete can leave old
  terms in logical shadow segments. The rebuild retains independent facts
  and does not claim to erase free pages, journals or other forensic remnants.
- **B-F2.** The save limit is derived from the actual 360-byte rendered memory
  slot. A single fact can use 217 UTF-8 bytes after the header, bullet and
  separators. It can still be excluded when the current message or a recent
  turn consumes the shared prompt budget.
- **B-F6.** Saved text folds Unicode line separators and allowed whitespace to
  spaces and rejects remaining control and format characters. This matches
  the prompt's single-line memory contract.
- **Prompt priority.** The current session uses the bounded `GroundedPrompt`
  slot for ORDINARY requests. It keeps the most recent eligible complete
  turn if it fits beside the current message, then tries memories against
  that same budget before whole passages or older history. Explicit SOURCES
  requests remain passage-only.

A focused in-memory SQLite probe ran the actual clear and rebuild statements
and passed correction, forget, rollback and independent-term retention checks
against the FTS shadow tables. Added JVM regressions cover the same shadow
invariant, the multibyte save boundary through actual prompt assembly, and
control-character handling. The session regression holds native cleanup open
during correction and checks that late output is discarded and the next
request carries only the corrected value. Follow-up JVM and SQLDelight checks
are separate from the baseline results above.

Earlier development records that exceed the shorter save limit remain visible
and editable. Their text can be shortened explicitly to fit the current slot.

## 2026-12-02 round 3 (stand-in dev, QA findings B-F3, B-F4, B-F7, B-F8 and the Remember placement decision)

Host, build and debug-emulator evidence for this round is listed below. No S24
run or P2 acceptance is claimed.

- **B-F1, B-F2, B-F6 regression tests confirmed present.** `MemoryRepositoryTest`
  `correctionAndForgetRemoveLogicalFtsShadowTermsWithOtherMemoriesPresent` scans
  `memory_search_segdir.root` and `memory_search_segments.block` with a second memory present;
  `individuallyRecallableByteLimitAgreesWithThePromptAssembler` saves a 217-byte multibyte fact, recalls it
  through `GroundedPrompt.assemble` and rejects 218 bytes on create and correct;
  `savedWhitespaceMatchesTheOneLinePromptContract` folds U+0085/U+2028/U+2029 and rejects U+001C–U+001F.
- **B-F3 (Unicode recall).** `memory_search` now uses `fts4(text TEXT, tokenize=unicode61)` in
  `Memory.sq` and the still-uncommitted `migrations/8.sqm`. The `9.db` snapshot's `memory_search` was
  recreated with the same definition (empty table, `PRAGMA user_version` still 9, integrity ok).
  unicode61 applies Unicode case folding and default Latin diacritic handling, so "МОСКВА", "москва", "ÉMILE" and
  "emile" match stored "Москва"/"Émile" in recall and in Memory search. JVM proof:
  `recallAndSearchFoldCaseAndDiacriticsForNonAsciiScripts` (also asserts the tokenizer in
  `sqlite_master`). SQLCipher proof: new `MemorySqlCipherTest` (androidTest) runs the same checks on
  `EncryptedDatabaseFactory`; it later passed 3/3 on the API 37 emulator (development evidence, see
  Round 3 checks). Risk: a development install that already applied the earlier migration 8 keeps the
  old tokenizer because the statement is `CREATE ... IF NOT EXISTS`; such installs need fresh app data.
  Planner decision (2026-12-02): no repair migration, because migration 8 never shipped.
- **B-F4 (relevance before the cap).** Recall now scores each confirmed memory by how many distinct
  content terms it matches (one literal FTS lookup per term, at most 8 terms × at most 1,000 rows,
  IDs and timestamps only), orders by coverage, then most recently updated, then newest ID, and reads
  text only for the best 20 (`recallTermMatches`, `recallTexts`). Test
  `recallRanksRelevanceBeforeTheCandidateCapWhenTheBestMatchIsOldest` (best match created first,
  30 newer one-term matches).
- **B-F7 (UI).** Errors in the Memory screen and the editor are polite live regions. New typed
  messages: `SEARCH_LIMIT` (more than 8 search words or 256 units; was the "memory too long" text),
  `UNAVAILABLE` and `BUSY` (were "local storage could not be read"). A session mutation that fails
  before anything is written now reports `UNAVAILABLE` instead of a raw model error. A STALE
  correction re-reads the memory and binds the open editor to the current revision, keeps the user's
  text and shows "Current saved version: …", so the next explicit Save succeeds; a memory forgotten
  elsewhere closes the editor with `MISSING`. Tests: `MemoryViewModelTest`
  `staleCorrectionRebindsTheOpenEditorSoTheNextExplicitSaveCanSucceed`,
  `staleCorrectionOfAMemoryForgottenElsewhereClosesTheEditor`,
  `searchAndAvailabilityErrorsKeepTheirOwnTypes`; `overlongSearchesReportASearchLimitNotAMemoryLimit`.
  **Linked-history removal (P2-07) is not implemented:** there is no single-turn delete in the
  conversation store or session. It would need a new session-owned operation that removes a user
  message and its paired reply, attempts, grounding, references, attachments (with file cleanup) and
  search rows under the admission barrier, which does not fit cleanly in this round. The Forget dialog
  still points to clearing chat history.
- **Remember placement (user decision 2026-12-02).** The per-message bookmark button is removed.
  Touch-and-hold on a message opens a menu with "Remember this", in the drawer and the full app (both
  use `ConversationList`). It still only opens the review dialog, and assistant messages keep the
  "written by the assistant" wording. TalkBack: the message bubble is one merged node that reads its
  text, exposes a long-click action ("Show message actions") and a custom accessibility action
  "Remember this", so the review is reachable without a long-press. The bookmark icon stays free for
  the approved "Your saved preference" chip, which is not implemented and was not touched. The empty
  hint now says to touch and hold a message. Test: `MemoryPresentationTest`
  `rememberLivesInTheMessageLongPressMenuAndAnAccessibilityActionInBothHosts` passed on the API 37 debug emulator.
- **B-F8.** `MemoryRestartTest` now opens its own encrypted database (`memory-restart-test.db`) and its
  own `ConversationSession`/controller, never the app's Koin graph, so the app's chat, draft, fences and
  memories are not read or written. Seed deletes any leftover isolated database first; verify checks
  exact epoch 2 and deletes the database, key files and Keystore entry. Because it is isolated it may
  run in the debug or secureQa test app (`BuildConfig.DEBUG` required). Seed and verify passed on the API 37 debug emulator.

### Round 3 checks

Passed:
- `:shared:jvmTest --tests 'dev.edgecompanion.core.memory.*' --tests '…GroundedPromptMemoryTest'`:
  MemoryRepositoryTest 14/0, MemorySessionTest 9/0, GroundedPromptMemoryTest 6/0.
- `:ui:jvmTest` 45/0 (MemoryViewModelTest 9), `:androidApp:compileDebugAndroidTestKotlin`,
  `:shared:verifySqlDelightMigration` (with the updated `8.sqm` and `9.db`),
  `:androidApp:assembleSecureQa :androidApp:assembleSecureQaAndroidTest -PtestBuildType=secureQa`,
  `:androidApp:assembleDebug :androidApp:assembleDebugAndroidTest`.
- Checkpoint baseline: see the handover note `build/p2-unblock/handover-round3.md`.

Failed: none in host checks.

Emulator instrumentation (`emulator-5554`, Pixel_7_Pro AVD, API 37, `arm64-v8a`; run with
`adb shell am instrument -w -r`, not `connectedDebugAndroidTest`, so nothing is uninstalled afterwards).
After the user approved removing the stale 2026-09-28 secureqa app, `/data` had about 529 MB free. The
Gradle debug APK (138 MB, both ABIs) still failed with `INSUFFICIENT_STORAGE`. What ran is a scratchpad
copy of that same build with `lib/x86_64/*` deleted, page-aligned and re-signed with the same debug key
(106 MB). Dex, resources and arm64 libraries are byte-identical to the Gradle output. No per-test
assumption skips (status -4) occurred.

Passed (debug variant, API 37 emulator only):
- `MemoryPresentationTest` 3/3, including
  `rememberLivesInTheMessageLongPressMenuAndAnAccessibilityActionInBothHosts`.
- `MemorySqlCipherTest -e p2MemorySqlCipher true` 3/3: unicode61 folding on SQLCipher, ranking before
  the cap, and no shadow terms after correction or forget.
- `MemoryRestartTest`: seed 1/1, then `am force-stop` (no process left), then verify 1/1. Afterwards
  only `companion.db` remained, so the isolated database was cleaned up.

Failed: none.

Blocked: `GroundingSqlCipherTest` and `PassageSqlCipherTest` need the secureQa app. Even a copy with
only arm64 libraries is 141 MB, and its install failed with `INSUFFICIENT_STORAGE` at 509 MB free, after
I had uninstalled the debug app and test app I installed earlier this round. No other app was removed
and nothing was wiped. The emulator is still running, with no `dev.edgecompanion` packages installed.

Not run: S24, TalkBack by hand, 200% text, both themes on a device, API 31–34.

## 2026-12-02 round 4 (remaining Memory QA findings)

- **B-F9.** Memory recall and search preserve combining marks in query words.
  The Devanagari case includes unrelated evidence with matching fragments
  separated by other words. Both JVM and SQLCipher regressions exercise the
  full-word recall and search path. Saved facts deliberately reject ZWNJ
  (U+200C), including in Persian text, and ZWJ (U+200D), including in emoji
  sequences. This is a user decision (2026-12-02): memories keep rejecting
  ZWNJ and ZWJ, and no change is planned. Supplementary format characters are rejected by the same check
  used by prompt assembly. Printable text and the existing whitespace folding
  remain supported.
- **B-F10.** Removed the unused `MemoryPrompt` renderer and its duplicate
  budget test. Session assertions and budget regressions now use
  `GroundedPrompt`, which owns production packing.
- **B-F12.** The Remember editor preserves the full draft as it is edited and
  shows the normalized UTF-8 cost or a request to shorten very long input.
  Save is unavailable while the fact exceeds the 217-byte slot. The original
  message is preserved and a user still explicitly confirms a fact before
  saving. The state test covers the full draft, pre-save refusal, and the
  multibyte boundary. The reviewed-edit Compose test asserts that Save is
  disabled while the counter reports an over-budget fact.
- **B-F13.** Seed retains its isolated encrypted fixture only after success.
  Failure during open or seeding and every verify exit attempt cleanup of the
  isolated database, sidecars, wrapped key files and Keystore alias. The
  regression injects a seed failure after those artifacts exist, using a
  separate test database. A forced process exit that prevents cleanup leaves
  the next seed to clean its own isolated fixture.

Round 4 host probes passed against the JDK regex and actual host SQLite
`unicode61` recall/search SQL, and `xmllint --noout` and `git diff --check`
passed. The changed JVM and Android tests are separate from the round 3
results. They have not run in this dev checkpoint.

A future memory-use chip that survives restart would need durable consulted
memory IDs and revision IDs, with optional positions, written against the
completed assistant attempt or reply under its captured context epoch.
Ephemeral packing indices do not survive restart. The UI would resolve only
currently allowed references or mark them unavailable, without copying memory
text. That evidence records what reached the prompt and cannot establish that
the model relied on it.

## 2026-12-02 round 6: linked chat-message removal (B-F11, P2-07)

User decision (2026-12-02): build the separate, optional linked-history removal
now. Memories keep rejecting ZWNJ and ZWJ (user decision; no change).

User decision (2026-12-03): removing a linked turn keeps the same context fence
as Forget. The current memory revision must have a message origin to offer
removal. A correction takes away both removal choices, even when older revisions
still record the original message.

- **Where.** A memory's detail shows "Remove linked chat" while the turn linked
  to its current revision still exists. The Forget dialog opened from that
  detail adds an unticked "Also remove the linked chat turn" choice. Both paths
  confirm in a dialog that lists exactly what is deleted: each message with its
  role ("Your message", "Assistant reply") and text, and the names of the turn's
  sent attachments. Forgetting from the list, or a memory typed by hand, offers
  no chat removal. Nothing is removed without that confirmation.
- **What is removed: the paired turn.** Removal takes the whole turn, whether the memory came
  from the user message or from its reply: the user message, every assistant
  reply linked to it, all of that turn's attempts (any status) with their
  grounding records and consulted-passage references, the turn's request-scope
  rows, its message-search rows, its sent attachment rows and, after commit,
  those attachments' protected files. Removing only one side would leave a reply
  without its question, or a question whose answer silently vanished. Legacy
  assistant rows without a turn link are not offered for removal.
- **What stays.** The unsent draft, its scope, its attachments and the draft
  epoch stay as they were, so in-flight draft imports remain valid. Other turns,
  sources and other memories stay too. A memory from the same turn keeps its
  text, and its detail then says the origin message was removed. The selected
  memory stays unless the Forget path's choice is ticked. In that case the
  forget and the removal commit in one transaction.
- **Session-owned, under the admission barrier.** `ConversationSession.removeLinkedChat`
  first re-validates the reviewed snapshot without writing.
  - A changed or forged snapshot is rejected and does not interrupt chat: a
    changed turn, a different memory, or changed attachments give `LINK_CHANGED`;
    a snapshot taken before a correction gives `STALE`; a forgotten memory gives
    `MISSING`. A snapshot with the corrected revision and an obsolete origin link
    gives `LINK_CHANGED`.
  - It then uses the same `mutateContext` as forget: revoke the active reply,
    commit, then cancel/join and finish INTERRUPTED.
  - The transaction re-checks the exact snapshot. It advances the
    context-eligibility epoch and fence while the turn still exists, so the fence
    takes the high-water mark even when the removed reply is the newest row. Only
    then are the rows deleted. Message IDs use AUTOINCREMENT and are never reused.
  - As with forget, every message saved up to that point leaves automatic prompt
    history. Kept turns stay visible.
- **No resurrection.**
  - A late completion fails: the attempt row is gone and the context epoch moved.
  - A request queued during the barrier is not admitted, and its text stays in
    the draft.
  - A retry of the removed user message finds no message and is at or below the
    fence.
  - After a restart the rows are absent, and an interrupted later turn stays fenced.
  - File deletion runs after commit, non-cancellably. Startup retention removes
    any file that a process exit left behind.
- **No forensic-erasure claim.** Rows are deleted from the encrypted database.
  Freed SQLite pages, FTS4 segment data and the journal may keep old bytes until
  they are reused. The removal is not described as secure erasure.
- **Tests.**
  - `LinkedChatRemovalTest` (12, JVM). Covers paired-turn resolution from
    user and assistant origins, withholding the link after a correction, and exact-scope deletion
    with draft, draft scope, draft epoch, draft attachment, other turn and memory
    kept. It also checks the fence at the removed newest reply and no ID reuse,
    and that forget plus removal is one transaction, including rollback when
    either the final message delete or the memory revision delete fails.
  - Stale and forged snapshots write nothing. The pre-correction snapshot test
    also verifies that the active reply can finish normally after rejection.
  - Fake-runtime cases cover removing the streaming turn: revoked, the late
    completion discarded, the queued request not admitted, retry refused and the
    next request snapshot free of the turn while the memory is still recalled. A
    stale link does not interrupt an active reply. Restart after the removal
    commit is covered, and sent attachment files are deleted while the draft
    attachment file is kept.
  - `MemoryViewModelTest`: forget keeps chat unless explicitly chosen, the
    combined single write, detail removal with confirmation and the shown-snapshot
    guard, no option from the list, and `LINK_CHANGED` re-reads the current turn.
    Corrected memories offer neither the detail action nor the Forget checkbox.
    A detail reload closes either open confirmation if its captured revision
    or linked turn changed. The revision-only regression covers an open Forget
    dialog for an unlinked memory corrected elsewhere. The user can review the
    updated details before taking another action.
- **Schema.** None. The deletes use existing tables, and migration 8 and the
  committed schema are unchanged.
- **Modified-APK emulator development evidence.** These runs used arm64-only
  re-signed APKs on API 37. The round-7 Pixel_7_Pro run passed 28/28 Memory and
  PDF tests, 3/3 `MemorySqlCipherTest` tests, and the `MemoryRestartTest`
  seed, force-stop and verify sequence. The round-7 P2_Test_API37 secureQa run
  passed 9/9 `GroundingSqlCipherTest` and `PassageSqlCipherTest` tests.
  [Round-7 Memory and PDF](../build/p2-unblock/emulator-r7-instrument.txt) · [Round-7 SQLCipher and restart](../build/p2-unblock/emulator-r7-memory.txt) · [Round-7 secureQa](../build/p2-unblock/emulator-api37-secureqa.txt)

  The round-8 P2_Test_API37 run passed 4/4 `MemoryPresentationTest` tests,
  including linked chat removal confirmation, and 5/5 `SourcesPresentationTest`
  tests, including the PDF import live-region test.
  [Round-8 Memory](../build/p2-unblock/emulator-r8-memory.txt) · [Round-8 Sources](../build/p2-unblock/emulator-r8-sources.txt)
- **Still owed.** S24 verification, TalkBack, 200% text and theme review for
  the new dialogs.

### 2026-12-03 round-9 regression follow-up

- **R8-F2.** Correcting a plain, unlinked memory elsewhere closes its open
  Forget confirmation. The regression isolates the revision comparison
  because the linked-chat snapshot stays null throughout.
- **R8-F3.** Added a second injected failure during memory revision deletion.
  The two tests now exercise failures on both the forget and the linked-chat
  delete steps. Both require the memory, paired turn, attempts, exact search
  rows, context epoch and fence to survive. Production transaction code
  stays unchanged.
