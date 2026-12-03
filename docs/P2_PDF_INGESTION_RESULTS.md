# P2 Text-PDF Ingestion Results (Track C)

Date: 2026-12-02. Branch `dev`, uncommitted above `621d700`. Track C of the
[P2 unblock handoff](../planning/agents/handoffs/P2_UNBLOCK_TRACKS.md).

**Status: independent QA passed the development checkpoint.** The four PDF
instrumentation classes passed 22/22 on an API 37, arm64 emulator using an
arm64-only, debug-key re-signed APK. The unmodified APK install remained
blocked by storage. That evidence predates the PDF QA follow-up below.
The platform parser still runs in process, and the heavy-document limit,
real API 31–34 coverage, S24 behaviour and P2 acceptance remain unverified.
OCR and scanned-image interpretation are outside this text-PDF path.

## Implemented behaviour

- **Streamed protected intake.** `ProtectedDocumentFiles.write(binding, input, limitBytes)`
  streams provider bytes through Tink streaming AEAD into a staging file and
  promotes it only after the whole stream is accepted. Actual bytes are enforced:
  an unknown length is admitted up to the reservation (default 20 MiB) and aborted
  on the first byte beyond it; a declared length must match exactly. Too small
  fails mid-stream (`SIZE_MISMATCH`), too large fails at end of stream, and a
  declared length above the limit fails before any read. Staging is deleted on
  every failure. `removeAbandonedStaging()` removes staging left by process death
  and never touches keys or promoted documents.
- **Authenticated parser access.** `AndroidPdfTextExtractor` gives the platform
  parser only a `ProtectedDocumentDescriptor`. The whole document is authenticated
  before the descriptor exists, and every later seek re-authenticates its segment.
  No plaintext file is written. A read that fails authentication marks the descriptor,
  so a parser error after tampering is reported as `INTEGRITY`, not `MALFORMED`.
- **API coverage.** API 35+ uses `PdfRenderer.Page.getTextContents()`. API 31–34
  uses `PdfRendererPreV`, which exists only with S SDK extension ≥ 13 (an updated
  `framework-pdf` mainline module). Evidence: `api-versions.xml` lists
  `sdks="31:13,33:13,34:13,35:13,0:35"` for `PdfRendererPreV`,
  `PdfPageTextContent` and `LoadParams`. A device without either path gets a typed
  `UNSUPPORTED_VERSION` before any file is read if called directly, and the
  Sources picker offers text only on that device. `PdfRendererPreV` also exists on
  API 35+, so the instrumentation tests run both classes on one device. That is
  not evidence for real 31–34 mainline versions.
- **Limits.** 20 MiB per file, 100 pages (checked before any page is read), and
  500,000 normalized UTF-16 units. The Kotlin raw-text accumulation bound is 2×
  that limit. Intake and extraction both request cancellation at 120 s.
  **Library admission is narrower today:** normalized text must fit in 64 KiB of
  UTF-8 (`INDEX_CAPACITY`). The reason is that the existing passage index (Track A's
  `PassageRules`) validates revisions against the text-pilot ceiling and 256
  passages per source. The text-pilot limits for pasted and UTF-8 text are unchanged.
- **Typed outcomes** (`ImportFailure`): too large, size mismatch, empty, not a PDF
  (magic check after intake; the parser stays authoritative), unsupported version,
  password-protected/encrypted (`SecurityException`), malformed, too many pages,
  text limit, index capacity, no text layer, quota, integrity, storage, provider,
  timeout, busy, interrupted. A document with no text on any page fails as
  `NO_TEXT_LAYER` ("OCR is not available") and is never reported as a success.
  Pages without text within an otherwise textual PDF keep their page identity
  (`NO_TEXT`) and are listed in source detail.
- **Cancellation.** All parser calls run on one thread. On cancellation or
  deadline, descriptor reads are aborted (EIO). A native call that stops reading
  can delay cleanup. The thread stops between pages and closes the page, renderer,
  descriptor and reader in order. The coordinator also closes a stalled provider
  stream from outside the copy loop.
- **Provenance.** `pdf-text-v1` converts CR, CRLF, VT, FF, U+2028 and U+2029 to LF.
  It removes other C0 controls except LF and TAB, DEL/C1 controls including NEL
  U+0085, and U+FFFE/U+FFFF. It applies no general noncharacter filter. Lone
  surrogates become U+FFFD, trailing line whitespace is trimmed and blank runs
  collapse. There is no case or compatibility folding. Pages are joined with a
  blank line.
  `source_page` stores page number, status and UTF-16 spans
  `[start, end)` into the immutable revision text. `source_revision.normalization`
  is set to `pdf-text-v1`. The document separately records the parser version,
  implementation path, SDK and S-extension version. Inspection chunks are page-aligned. Passages from
  Track A's splitter can cross pages, so a passage maps to a page range.
- **Jobs, quota and reconciliation.** `PdfImportCoordinator` allows one active job
  per process and owns it in the foreground: it uses a process-lifetime scope, with
  no OS background work. Persisted stages are IMPORTING → EXTRACTING → CHUNKING →
  KEYWORD_READY, or FAILED/CANCELLED. Page count and pages done are
  checkpointed when extraction ends; progress within a stage is held in memory only. Admission is one transaction: it checks live counts and the footprint, then
  inserts the job with a reservation. An unknown length reserves the maximum:
  20 MiB + 64 KiB encryption overhead + 16 × the indexed text bound. While a
  reservation is outstanding, it is charged against every other library write,
  including text imports. Ceilings: 500 sources, 1,000 revisions, 20,000 chunks,
  one active job, 100 terminal job records, the 512 MiB library budget with 64 MiB
  transaction headroom, and the 512 MiB free-disk reserve. There is no eviction.
  When a job fails or is cancelled, its reservation is released and its encrypted
  original is queued for cleanup (`document_cleanup`). The cleanup is retryable,
  and the bytes stay charged while the file exists. On first use in a new process,
  reconciliation removes abandoned staging, marks unfinished rows `INTERRUPTED`,
  processes cleanup and prunes terminal records. Encrypted storage is never reset.
  If reconciliation fails, new imports are refused with `STORAGE`.
- **Commit.** One SQLite transaction writes the source (`PDF` kind), the revision,
  page spans, page-aligned chunks, the source keyword FTS, passages (through the
  existing `PassageIndex.publish`), document metadata (bytes, stored bytes,
  SHA-256, pages, normalization and extractor identity) and the job's `KEYWORD_READY` state. It also
  re-checks row ceilings and capacity. Deleting a PDF source removes page and
  document rows in the same transaction, and queues its encrypted original for
  cleanup.
- **Schema.** Migration `9.sqm` (schema v9 → v10) adds `ingestion_job`,
  `source_document`, `source_page` and `document_cleanup`. `9.db` is the
  pre-migration snapshot. Track C left existing table definitions and
  `Library.sq` untouched.
- **UI.** The Sources import button opens the system picker for text or PDF; PDFs
  take the new path. An import panel shows copy/extract progress with Cancel, a
  typed message for each failure, Retry for retryable failures (same in-memory URI
  grant) and Dismiss. List rows show "PDF · Keyword-ready". Detail shows the page
  count, pages without a text layer ("OCR is not available") and page labels above
  the text. The panel uses the existing header/nav and Material theme colours, so
  it follows Light/Dark/System. It has not been checked visually on a device.

## Measured limits

Independent QA measured a 135,114-byte synthetic text PDF with 100 pages and
486,098 normalized UTF-16 units on the API 37 emulator. The modified APK took
295 ms with PLATFORM and 309 ms with PLATFORM_EXTENSION. Sampled native peak
deltas were 2,288 and 2,459 KiB, and sampled Java deltas were 1,700 and 3,080 KiB,
respectively. In the stalled-extraction test, cancellation after page 2 stopped
in 5 ms and 3 ms. These observations cover the tested input. A 20 MiB,
image/font-heavy 100-page fixture and a native call that stops reading are
outside that evidence. The 20 MiB, 100-page, 500,000-unit and 120 s limits remain
provisional. The encryption overhead reserve comes from the pinned Tink format.

Evidence is retained in `build/qa-p2-pdf-2026-12-02/review.md` and
`build/qa-p2-pdf-2026-12-02/logcat-PdfSpike.txt`.

## Checks

Independent QA passed 39 focused JVM tests, 247 Android host tests, 45 UI JVM
tests, baseline and test APK assembly, lint with zero errors, and migration
verification. The four instrumentation classes passed 22/22 using the modified
API 37 APK. The unmodified emulator APK installation was blocked by storage.
Real API 31–34, S24 and device accessibility checks were not run.

Earlier pre-emulator Gradle checkpoint (shared lock):

| Command | Result |
| --- | --- |
| `:shared:testAndroidHostTest --tests '*TinkDocumentFilesTest*'` | 12 tests, 0 failures. Includes new false/unknown size, reservation and staging tests |
| `:shared:testAndroidHostTest --tests '*PdfImportCoordinatorTest*' --tests '*PdfTextRulesTest*'` | 11 + 6 tests, 0 failures |
| `:shared:jvmTest --tests '*PdfIngestionRepositoryTest*' '*PdfImportCoordinatorTest*' '*PdfTextRulesTest*' '*SourcesRepositoryTest*'` | 8 + 11 + 6 + 8 tests, 0 failures |
| `:ui:jvmTest --tests '*Sources*'` | 23 tests (4 new PDF VM tests), 0 failures |
| `:shared:verifySqlDelightMigration` (rerun) | Passed |
| `:androidApp:assembleDebug :shared:jvmTest :shared:testAndroidHostTest :androidApp:lintDebug` | Passed. jvmTest 352 tests (2 skipped), host 241 tests, 0 failures. Lint 0 errors, 35 warnings, none in Track C files |
| `:androidApp:compileDebugAndroidTestKotlin` | Passed (new instrumentation tests compile) |

## What remains

- Repeat the updated instrumentation with an unmodified APK when emulator
  storage permits.
- **User decision (C-F2, 2026-12-02):** PDF import stays enabled with the
  in-process platform parser while heavy-document time and memory bounds are
  unproven. This is a rollout decision, not evidence that the bounds hold. The
  heavy-document time and memory measurement is still owed before P2 acceptance.
- **Degraded-page flag (R4-F6):** the user decided on 2026-12-02 that pages
  extracted as single characters are flagged as degraded for search. Round 6
  implements it (see "2026-12-02 round 6" below); device confirmation is pending.
- Keep the 64 KiB indexed-text ceiling until passage capacity has its own
  evidence and review.
- Not implemented: an isolated parser process (the platform documentation recommends
  one for untrusted files), resume after process death, an import queue (beyond one
  active job), Add to Sources from existing attachments, deduplication by hash,
  and real 31–34 mainline verification.

## 2026-12-02 Integration follow-up

- Intake admits one job before opening a provider, including the interval while
  a first provider is opening. A second pick across either host keeps the
  active job and its Cancel control. Retry is tied to the admitted job ID and
  can reopen only that job's provider. A whole-document descriptor prevents a
  short declared length from clipping the stream before the size check.
  Cancellation closes an already owned input, including before task dispatch
  and when the Android dispatcher cannot deliver an opened handle.
- PDF database operations use the existing conversation session storage lane.
  Provider streaming, crypto and parsing remain outside that lane. Publishing
  a PDF emits the existing library change signal after commit. Cancellation
  after commit cannot schedule cleanup for its protected original.
- Migration 9 and the new table definition record CHUNKING between extraction
  and commit. It holds the same active reservation and reconciles as INTERRUPTED
  after restart. Reconciliation exposes the interrupted status when no new
  import owns the panel. The source, revision and inspection chunk reservation
  stays charged during another text import. Both storage and free-space checks
  account for outstanding reservations. The production Tink writer checks
  live disk headroom with projected ciphertext and text-index growth before
  staging, roughly every MiB streamed and before promotion. The 64 KiB
  indexed-text admission ceiling remains.
- PDF citation detail shows the page or page range overlapping the exact UTF-16
  passage span. The parser bridge bounds its accumulated Kotlin text before
  joining page content and keeps the existing page-count and normalized-text
  limits. Cancellation aborts FD reads and ends work between calls. A platform
  call that stops reading can delay cleanup, and a native allocation before
  returning page content is outside the Kotlin text bound.

### Checks

- **Passed.** Applied migration 9 to a temporary copy of snapshot `9.db` with
  foreign keys enabled. SQLite accepted a CHUNKING job and preserved the
  synthetic context epoch/fence `7/9`. Foreign-key and integrity checks passed.
  `xmllint --noout ui/src/commonMain/composeResources/values/pdf_strings.xml`
  and `git diff --check` passed.
- **Blocked.** The updated Kotlin regressions and Android checks await a usable
  Gradle environment and emulator. Earlier host passes above refer to the
  handover checkpoint. The focused regressions cover pre-dispatch cancellation,
  busy provider ownership and cross-host retry, post-commit cancellation,
  session library notifications, byte and row reservations, live storage quota,
  false declared lengths, recovery in CHUNKING, and exact citation pages.

```sh
./gradlew --offline :shared:jvmTest --tests '*PdfIngestionRepositoryTest*' --tests '*PdfImportCoordinatorTest*' --tests '*PdfTextRulesTest*'
./gradlew --offline :shared:testAndroidHostTest --tests '*TinkDocumentFilesTest*'
./gradlew --offline :ui:jvmTest --tests '*SourcesPdfViewModelTest*'
./gradlew --offline :shared:verifySqlDelightMigration :androidApp:compileDebugAndroidTestKotlin
ANDROID_SERIAL=emulator-5554 ./gradlew --offline :androidApp:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=dev.edgecompanion.app.ProtectedPdfExtractionTest,dev.edgecompanion.app.PdfImportIntegrationTest,dev.edgecompanion.app.ProtectedPdfAccessTest,dev.edgecompanion.app.ProtectedDocumentKeyTest
```

Use the shared Gradle lock for each command. Parser process isolation, real
API 31–34 coverage, measurements on a working emulator, attachment-to-library
intake and content deduplication remain open. No SDK image was installed.

## 2026-12-02 round 3 (stand-in dev): emulator integration attempt

No PDF code changed in round 3. The emulator image now boots (`emulator-5554`, Pixel_7_Pro, API 37,
`sdk_gphone64_arm64`), but the PDF instrumentation could still not run:

- **Blocked.** `ProtectedPdfExtractionTest`, `PdfImportIntegrationTest`, `ProtectedPdfAccessTest` and
  `ProtectedDocumentKeyTest` (provider streaming, protected-FD parsing, corruption, wrong key,
  cancellation cleanup, password-protected and malformed files, page provenance). The debug app APK
  (138 MB) cannot be installed: `/data` has about 450 MB free and the install fails with
  `INSTALL_FAILED_INSUFFICIENT_STORAGE` (also with `--incremental`). `pm trim-caches` freed about 9 MB.
  Nothing was uninstalled or wiped. Freeing space or enlarging the AVD data partition needs the user's
  approval.
- **Passed (build only).** `:androidApp:assembleDebug :androidApp:assembleDebugAndroidTest` and the
  checkpoint baseline (see `build/p2-unblock/handover-round3.md`).
- **Not run.** Any PDF device measurement, API 31–34 coverage, S24.

API 37 is the level that would be tested once space is available. API 31–34 stay unverified.

### Round 3 update: instrumentation run after space was freed

The user approved removing the stale secureqa app, which left 529 MB free. The Gradle debug APK still
failed to install. The run used a scratchpad copy of the same debug build with `lib/x86_64/*` removed and
re-signed with the same debug key (106 MB). Dex and arm64 libraries are unchanged. The command was
`adb shell am instrument -w -r -e class ProtectedPdfExtractionTest,PdfImportIntegrationTest,ProtectedPdfAccessTest,ProtectedDocumentKeyTest`.
The four classes ran 21 tests in total, with no assumption skips. This is API 37 emulator evidence only.

- **Passed:** 19 of 21. `ProtectedPdfAccessTest`, `ProtectedDocumentKeyTest` and the remaining
  extraction and import tests passed. The bounds log reported 100 pages and 486,098 characters in about
  300 ms in both PLATFORM and PLATFORM_EXTENSION modes.
- **Failed (deterministic; also failed when re-run alone):**
  - `ProtectedPdfExtractionTest.pagesKeepIdentityAndNoTextPagesAreReported`: an `AssertionError` at
    line 85. The text of page 3 does not contain "Gamma synthetic page three." in at least one
    extraction mode.
  - `PdfImportIntegrationTest.cancellingAStalledProviderReleasesEverything`: an `AssertionError` at
    line 127, `expected:<CANCELLED> but was:<FAILED>`. A cancel during a stalled provider read finishes
    as FAILED.

  Both were triaged and fixed later in round 3; see the next section.
- **Not run:** API 31–34, S24, and on-device PDF measurement beyond the bounds log.

### Round 3 triage and fixes (development evidence, modified APK)

The install method was the same: an arm64-only copy of the Gradle debug APK, re-signed with the debug
key, run with `am instrument` on `emulator-5554` (API 37). Final verification still needs an unmodified
install. A temporary diagnostic test was used during triage and then deleted.

**1. Page-3 text (fault in the test fixture; the platform behaviour is a known limitation).**
- *Root cause.* The extractor returned page 3 as one glyph per CRLF-separated line, with spaces
  dropped (`G\r\na\r\nm…`). Both `PdfRenderer` and `PdfRendererPreV` did this. Normalization
  turned CR LF into LF correctly, so the extractor and the normalizer are not at fault.
- *Evidence.* Single-page variants, with Skia `PdfDocument` writing each glyph as its own `Tj`:

  | Layout | Read normally? |
  |---|---|
  | Exactly two lines, 8-unit text, 12-unit spacing (also with equal or long second line, or short first line) | No: one glyph per line |
  | The same two lines at 24 or 40 spacing | Yes |
  | 12-unit text at 16 spacing | Yes |
  | Three lines | Yes |
  | One line | Yes |
  | The 60-line `dense` pages | Yes |

  This matches PDFium's page-level text-flow heuristic, which classifies a page's text as flowing
  vertically. It is a layout property, not a page-identity property.
- *Fix (test only; no assertion weakened).* Page 3 now has a third line, and the
  "Gamma synthetic page three." assertion is unchanged.
- *New test.* `twoTightLinesKeepEveryGlyphInOrder` keeps the two-line layout covered. It asserts page
  identity, TEXT status, and every letter present in order, and it logs the layout it observed. On
  API 37 it logged `horizontal=false lines=33` in both modes.
- *Product limitation (observed on API 37 only).* A page whose only text is two closely spaced lines is
  indexed as single characters, so keyword search misses words on that page. No glyph is lost.
  Recovering spaces is not possible from the platform text API. Other API levels are unverified.

**2. Cancelling a stalled provider read (fault in the product).**
- *Root cause.* On cancel, `PdfImportCoordinator.closeOnCancellation` closes the provider to unblock
  the copy. On Android the blocked read then throws `InterruptedIOException: read interrupted by
  close() on another thread`, and `TinkDocumentFiles` maps that to `DocumentException(STORAGE)`. A
  non-cancellation exception takes precedence over the scope's cancellation, so the job finished as
  FAILED/STORAGE. The probe logged exactly that.
- *Second instance.* An intake timeout during a stalled read was also misreported as STORAGE.
- *Fix.* In `closeOnCancellation`, a non-cancellation failure that arrives after the scope was
  cancelled is rethrown as that cancellation (`ensureActive()`). A user cancel now finishes as
  CANCELLED, and an intake deadline as TIMEOUT. Cleanup is unchanged:
  - the encrypted staging file is deleted in `finally`;
  - the job is abandoned with its reservation released;
  - the original is removed and cleanup is acknowledged;
  - the input is closed once;
  - the 1 KiB prefix buffer is zeroed.

  No plaintext file is ever written.
- *JVM regressions* in `PdfImportCoordinatorTest`, using a fake storage whose read blocks without
  observing cancellation until closed:
  - `cancellingAStalledProviderReadRecordsCancelledNotStorage`;
  - `aStalledProviderReadPastTheIntakeDeadlineRecordsTimeoutNotStorage`.

  Both fail without the fix (FAILED instead of CANCELLED, STORAGE instead of TIMEOUT) and pass with it
  (15/15).

**Rerun:** the four classes passed 22/22 (the original 21 plus the new characterization test), with no
assumption skips. `cancellingAStalledProviderReleasesEverything` now passes, including no staging or
original files, no unfinished jobs, zero reservation, and the next import admitted. API 37 emulator
only; API 31–34 and S24 were not run.

## Round 4 PDF QA follow-up

- **C-F1.** The device confidentiality regression scans bounded app storage for
  a 64-byte window of a runtime-generated uncompressed PDF and for its extracted
  text marker. In-memory controls verify detection of both targets, including a
  PDF window crossing a scan-buffer boundary. The test creates no plaintext
  control file and fails if the file, depth or byte budget prevents completion.
  The scan checks persisted files within that scope.
- **C-F2.** The native parser rollout decision remained with the planner in
  round 4; the user decided it on 2026-12-02 (see "What remains" and round 6).
  Round 4 changed no native-parser gate or degradation policy.
- **C-F3.** The status, limits, and checks now distinguish independent API 37
  evidence from unverified inputs, platforms and follow-up code.
- **C-F4.** A failed abandonment invalidates the process reconciliation
  checkpoint. The next admission recovers the interrupted row and its
  reservation and cleans up the queued original before copying another PDF.
- **C-F5, C-F7, C-F10.** The picker and its label reflect platform capability.
  The import panel exposes a polite progress/error live region and page labels
  expose heading semantics. Missing provider titles use the localized app
  resource. The provider failure message describes Retry as well as reselection.
- **C-F6.** The immutable document records `android-pdf-v1:<path>:sdk<N>:ext<N>`
  with the existing normalization identity. The column is part of uncommitted
  migration 9. Snapshot `9.db` remains the source schema. A development
  database already on the earlier version-10 definition will not gain the
  column by reopening. Verification uses fresh isolated databases.
- **C-F8.** The `pdf-text-v1` documentation now names its exact control and
  noncharacter behavior. The normalized bytes and version stay unchanged.
- **C-F9.** The coordinator and Android factory require an explicit ingestion
  access adapter. The app supplies the existing conversation session lane;
  isolated test repositories supply their own adapter.

**Passed.** A temporary copy of `9.db` accepted migration 9, a CHUNKING job,
and a document carrying separate extractor and normalization identities. It
preserved the synthetic context epoch/fence, and foreign-key and integrity
checks passed. The pre-migration snapshot hash, resource XML validation and
`git diff --check` passed.

**Pending verification.** The commands in the integration follow-up below the
earlier checks select the updated host and device suites. No Gradle or emulator
test is claimed for the round 4 changes. Native PDF qualification and on-device
accessibility remain unverified.

## 2026-12-02 round 6 (user decisions, degraded pages, R4-F5)

- **C-F2, user decision.** PDF import stays enabled, using the in-process
  platform parser, while heavy-document time and memory bounds are unproven.
  The 20 MiB, 100-page, 500,000-unit and 120 s limits stay provisional. The
  heavy-document (20 MiB, image- and font-heavy, 100-page) time and memory
  measurement is still owed before P2 acceptance. No isolated parser process
  is added.
- **Degraded pages for search (user decision; R4-F6).** A page whose extracted
  text comes out as one glyph per line (the PDFium two-tight-lines layout
  observed on API 37) is stored with page status `SEARCH_DEGRADED` instead of
  `TEXT`. The rule is `PdfTextRules.searchDegraded`, identity
  `single-glyph-lines-v1`, applied to each normalized non-empty page:
  - a *glyph line* is a trimmed non-blank line of at most 2 code points with at
    most one letter or digit (`e` and `e.` count; `ab` and `e.)` do not);
  - the page is flagged only with at least 12 glyph lines, glyph lines making
    up at least 90% of the non-blank lines, and both an upper-case and a
    lower-case letter among the glyph lines.

  The thresholds are conservative. Digit columns, single-letter indexes,
  bulleted lists, uncased scripts (for example CJK written one character per
  line) and every existing synthetic fixture page stay `TEXT`
  (`PdfTextRulesTest`). Well-extracted pages can still meet the rule when at
  least 90% of their non-blank lines are short, one-symbol lines and they
  include both uppercase and lowercase letters. Examples include answer keys,
  chord charts, symbol-only equation pages and acrostics. These pages receive
  only a warning and keep all their text.

  The modified-APK API 37 emulator run confirmed the two-tight-lines layout
  and its classification for both parser modes. It returned one glyph per
  line, as documented above. [Calibration log](../build/p2-unblock/emulator-api37-pdf-calibration.txt)

  ```text
  two-tight-lines sdk=37 mode=PLATFORM horizontal=false lines=33 status=SEARCH_DEGRADED
  two-tight-lines sdk=37 mode=PLATFORM_EXTENSION horizontal=false lines=33 status=SEARCH_DEGRADED
  ```

  The flag changes no text. The page keeps its normalized text, page identity,
  chunks and keyword rows, and page lookup and span page labels treat it like
  `TEXT`. Nothing is re-read or recognised, so this is not OCR. Source detail
  shows "Keyword search may miss words on these pages: N. The extracted text is
  available below." next to the existing no-text-layer line, and the cited-span
  view shows the same line for degraded pages inside the span. A finished import
  says "Imported. Keyword search may miss words on some pages."
- **Schema.** Uncommitted migration 9 (and `Ingestion.sq`) widen the new
  `source_page.status` CHECK to `('TEXT', 'SEARCH_DEGRADED', 'NO_TEXT')`. The
  table is new in migration 9, so no existing table changes. Snapshot `9.db`
  (the pre-migration v9 schema) is unchanged. As with C-F6, a development
  database created from an earlier migration-9 draft keeps the older CHECK and
  would fail to commit a degraded page; verification uses fresh databases.
- **R4-F5.** The polite live region now carries only stage text (copying,
  extracting, preparing, ready, ready with degraded pages, cancelled, failed).
  The KiB and page counters are a separate plain `Text` (`pdf-import-counter`),
  readable on focus but not announced on each update. Not checked with TalkBack.
  `SourcesPresentationTest.pdfImportAnnouncesStagesAndErrorsWhileCountersStayReadable`
  checks these semantics on Android. The UI module's host tests have no Compose
  test harness.
- **Tests.** `PdfTextRulesTest` (observed layout flagged with every glyph kept,
  all fixture pages unflagged, lookalikes unflagged, inclusive 12-line and 90%
  boundaries), `PdfImportCoordinatorTest`
  (`readyStatusReportsSearchDegradedPagesAndOrdinaryImportsReportNone`),
  `PdfIngestionRepositoryTest` (`searchDegradedPagesArePersistedLocatedAndReported`;
  the migration test now proves migration 9 accepts `SEARCH_DEGRADED` and rejects
  other values). Device tests updated: `ProtectedPdfExtractionTest`
  (`twoTightLinesKeepEveryGlyphInOrder` now requires `SEARCH_DEGRADED` for a
  single-glyph reading and `TEXT` for a horizontal one;
  `pagesKeepIdentityAndNoTextPagesAreReported` requires no degraded page) and
  `PdfImportIntegrationTest.singleGlyphPageIsCommittedAsSearchDegraded`. The
  device tests have not run in round 6.
