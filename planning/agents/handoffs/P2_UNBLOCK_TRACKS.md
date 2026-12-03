# P2 unblock: three parallel tracks (handoff, 2026-12-02)

Planner handoff for the user-approved P2 unblock prompt. The requirements
are the user's own words in `build/p2-unblock/user-prompt.md` (git-ignored
copy); read it in full. Plan context: `planning/P2_SLICE_PLAN_V1.md`
("M1" status, "S1" rescope, "Amended order"),
`planning/P2_SEMANTIC_SEARCH_CONTRACT.md` ("Prospective amendment"),
`planning/P2_IMPLEMENTATION_PLAN.md` (P2-03, P2-05, P2-07, P2-08), the route
review `build/qa-p2-unblock-route-2026-12-02/review-084726-670313/review.md`,
`AGENTS.md`, `planning/DEFERRED_ISSUES.md` and
`planning/agents/DEV_AGENT_BRIEF.md`.

Baseline: HEAD `621d700` on `dev`, clean tree. No commits, pushes, branch
changes, S24 workloads, model downloads or new dependencies without the
user's approval (see "Dependencies" below).

## Dev arrangement (user, 2026-12-02)

All dev work goes through Codex thread `01a20848-3a54-7bc0-ae3a-3a2075609686`
only. Codex coordinates and may start its own helper dev agents, one per
track, on the disjoint files below; Codex is the integration owner for
schema, quota and session changes. QA stays a fresh Claude agent per
checkpoint. If Codex runs out of usage, a Claude Opus dev continues until
Codex's usage resets, then work returns to this thread.

Partial work left by stopped agents (unreviewed; keep, rewrite or delete):
Track A `scripts/retrieval_bakeoff/` and
`shared/src/jvmTest/.../core/sources/bakeoff/`; Track B `Memory.sq`,
`migrations/8.sqm`, `8.db`; Track C `ProtectedDocuments.kt` (modified).

Fallback log: Codex hit its usage limit at 09:13 UTC on 2026-12-02 (reset
10:43 UTC). Opus devs hold the three tracks until then, then write handover
notes in `build/p2-unblock/handover-<track>.md` and work returns to Codex.

## Ownership (one writer per file)

| Track | Owner | Owns (may create and edit) |
| --- | --- | --- |
| A, phase 1 | Codex dev (or a Codex helper agent) | `scripts/retrieval_bakeoff/**` (new), a new export test under `shared/src/jvmTest/kotlin/dev/edgecompanion/core/sources/bakeoff/**` that runs the production retriever and packer, and `docs/P2_S1_RETRIEVAL_STUDY.md` (new) |
| A, phase 2 | Codex, after phase 1 | `core/sources/data/Passage*.kt`, `core/sources/model/PassageModels.kt`, `core/conversation/session/GroundedPrompt.kt` and their tests |
| B, Memory | a Codex helper dev agent | new `core/memory/**` (shared), new `Memory.sq`, the next migration number, `ui/memory/**`, memory tests; **integration owner** for `ConversationSession.kt`, `ConversationController.kt`, `ConversationAssistant.kt`, `conversation/data/**` and the `context_eligibility` queries |
| C, PDF | a Codex helper dev agent | `core/sources/storage/**`, `shared/src/androidMain/.../sources/storage/**`, `SourcesRepository.kt`, `SourceLibrary.kt`, `SourceTextRules.kt`, `core/sources/model/SourceModels.kt`, new `Ingestion.sq` if needed, the migration number after B's, `androidApp/.../app/sources/**`, `ui/sources/**`, PDF tests and new `docs/P2_PDF_INGESTION_RESULTS.md` |

Paths are under `shared/src/commonMain/kotlin/dev/edgecompanion/` or the
matching `ui`/`androidApp` source set unless written in full.

- **Shared wiring files** (`androidApp/.../di/AppModule.kt`,
  `ModelModule.kt`, `MainActivity.kt`, `ui/.../navigation/**`,
  `ui/.../app/CompanionScreen.kt`, `androidApp/src/main/AndroidManifest.xml`,
  `Library.sq`, `gradle/libs.versions.toml`, build scripts): small additive
  edits only. Re-read the file immediately before editing, never rewrite it
  wholesale, and log each edit in `build/p2-unblock/coordination.log`.
- **Schema.** B takes the next migration number and snapshot. C must not
  write a migration until B logs "schema landed" in the coordination log;
  then C takes the following number. Neither track changes an existing
  table definition without the planner's approval. Migration tests must
  prove existing messages, attempts, attachments, drafts, sources, search
  and the context-eligibility epoch survive.
- **Session.** Only B edits the session/controller files. Another track
  that needs a session change writes the request in the coordination log
  and reports it to the planner instead of editing.
- If you need a file another track owns, stop and report; do not edit it.

## Gradle and emulator

- One Gradle invocation at a time across all agents, using this lock (the
  same path for everyone):

  ```bash
  L=/Users/kezileo/Desktop/personal_mobile_agent/build/p2-unblock/gradle.lock
  until mkdir "$L" 2>/dev/null; do sleep 15; done
  echo "<track> $(date -u +%FT%TZ)" > "$L/owner"
  ./gradlew <tasks>; rc=$?
  rm -rf "$L"; exit $rc   # always release, even on failure
  ```

  If the lock's `owner` file is older than 45 minutes, report it to the
  planner; do not remove another agent's lock.
- Keep the shared tree compiling between edits. If a build fails only in
  files another track owns, wait and retry; report it if it persists for
  30 minutes. Do not edit their files.
- Prefer targeted tasks (`:shared:jvmTest --tests ...`,
  `:shared:testAndroidHostTest`, `verifySqlDelightMigration`) during
  development. The baseline set
  `:androidApp:assembleDebug :shared:jvmTest :androidApp:lintDebug` runs at
  each checkpoint.
- Emulator: AVD `Pixel_7_Pro`. If `adb devices` shows no emulator, start it
  detached (`~/Library/Android/sdk/emulator/emulator -avd Pixel_7_Pro
  -no-snapshot-save -no-boot-anim`) and log that you started it. Never wipe
  data, uninstall unrelated apps or stop an emulator. Always set
  `ANDROID_SERIAL=emulator-5554` (or the emulator's actual serial) for
  connected tests and adb, so nothing runs on the S24 if it is plugged in.
  Connected test runs are Gradle invocations and take the lock.
- `adb` is `~/Library/Android/sdk/platform-tools/adb`.

## Dependencies

No new library, model, runtime or Gradle plugin without the planner's
approval. Track C should first prove the platform `android.graphics.pdf`
text path (already used by the protected-FD prerequisite at API 35+) and
report its API-level coverage (minSdk is 31). If a third-party parser is
truly needed, stop and report the candidate, licence, ABI and size.

## Data rules

Synthetic fixtures only. No personal notes, receipts, audio, DB contents,
keys or tokens in tests, logs or reports. Do not read held-out payloads
beyond what a track needs (answer-quality-v2 is excluded from Track A
tuning and configuration choice entirely).

## Handback (each track)

Changed files; design summary; tests added; checks run with results split
into passed, failed, blocked and not run; what is not done; risks; open
questions for the planner. Feature readiness is reported separately from
qualification. Fresh independent QA reviews each coherent checkpoint; the
dev's self-review does not count.
