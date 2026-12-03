import { readFileSync } from 'node:fs';
import { deepStrictEqual } from 'node:assert/strict';
import { fixtureDirectory, loadFixture } from '../answer-quality.mjs';
import { digest, loadSemanticFixture, validateQualityCollection } from '../semantic-quality.mjs';

export const semanticName = 'semantic-retrieval-v1';
export const fixtureNames = Object.freeze([semanticName, 'answer-quality-v1', 'answer-quality-dev-v1']);
// Overridable only so tests can write to a temporary directory.
export const workDir = process.env.RETRIEVAL_BAKEOFF_WORK_DIR || 'build/retrieval-bakeoff';
export const retainedDir = 'benchmarks/results/p2-semantic-gate-8SCUVh';

const semanticSha256 = '32f9d6d231fb5f5acca593eb27e128bc0f09266e311375db82cff100b6325abe';
const collectionSha256 = '356e76e26fe0aa795c6dfe455a437c9ea0f35bdb61e56df79b3438ca0a5711a4';
// SHA-256 of the retained 2026-10-21 quality.json; the reproduction check refuses any other recorded result.
const qualitySha256 = '8bea0201d297117dfb6de341e388d548d0c756d4caa251422e3298a1aa8c682f';
const recordedLanguageFields = Object.freeze(['answerable', 'falseMatchRate', 'ndcgAt10', 'passed', 'queries',
  'recallAt5', 'scope', 'unanswerable']);
const collectionRun = {
  runId: 'e1671616-0078-4139-9699-9b46677e2f0f',
  fixtureSha256: semanticSha256,
  policyId: 'memory-android-pressure-test-v1',
  startedAtMs: 1792614534421,
};

// No entity grouping: the earlier capitalised-word rule flagged every answer-quality item (92/92 and 40/40),
// so it did not discriminate and was withdrawn (S1P1-F3). Entity analysis needs a rule declared before new data.
// Multi-field: more than one distinct required retrieval unit (one of two does not count as found or packed).
export const multiField = required => required.length > 1;

export function check(condition, message) {
  if (!condition) throw new Error(message);
}

export function allowFixture(name) {
  check(fixtureNames.includes(name), 'Excluded or unknown fixture: ' + name);
  return name;
}

export function readJson(path) {
  return JSON.parse(readFileSync(path, 'utf8'));
}

export function loadStudyFixture(name) {
  allowFixture(name);
  if (name === semanticName) {
    const { fixture, sha256 } = loadSemanticFixture();
    check(sha256 === semanticSha256 && fixture.passages.length === 34 && fixture.queries.length === 60,
      'Retained semantic fixture hash or passage/query count mismatch');
    return {
      name, sha256, semantic: fixture, languages: fixture.languages,
      sources: fixture.passages.map(({ id, text }) => ({
        id, text, title: id, units: [{ id, startUtf16: 0, endUtf16: text.length }],
      })),
      queries: fixture.queries.map(query => ({
        ...query, required: Object.keys(query.grades), multiField: multiField(Object.keys(query.grades)),
      })),
    };
  }

  const { items, library, lock, lockSha256 } = loadFixture(fixtureDirectory(name), name);
  const sources = Object.keys(library).sort().map(id => ({
    id, text: library[id], title: id.slice('library/'.length, -'.txt'.length),
    units: lock.passageBoundaries[id].map(([startUtf16, endUtf16]) =>
      ({ id: id + ':' + startUtf16 + '-' + endUtf16, startUtf16, endUtf16 })),
  }));
  const sourcesById = new Map(sources.map(source => [source.id, source]));
  const queries = items.map(item => {
    const required = [...new Set(item.answerSpans.map(span => {
      const source = sourcesById.get(span.file);
      const start = source.text.indexOf(span.text);
      check(start >= 0 && start === source.text.lastIndexOf(span.text),
        'Missing or ambiguous locked evidence span: ' + item.id);
      const unit = source.units.find(({ startUtf16, endUtf16 }) =>
        startUtf16 <= start && start + span.text.length <= endUtf16);
      check(unit, 'Locked evidence crosses a passage boundary: ' + item.id);
      return unit.id;
    }))];
    return {
      id: item.id, text: item.question, language: 'en', set: item.set,
      split: item.set === 'tuning' ? 'tuning' : item.expected === 'diagnostic' ? 'diagnostic' : 'evaluation',
      required, grades: Object.fromEntries(required.map(id => [id, 1])),
      multiField: multiField(required),
      unanswerable: item.expected === 'abstain',
    };
  });
  return { name, sha256: lockSha256, sources, queries, languages: { en: 'development' } };
}

export function validateRetainedCollection(study, evidence, retainedLock, fixtureLock, bytesSha256) {
  check(study.name === semanticName && study.sha256 === semanticSha256 &&
    study.semantic.passages.length === 34 && study.semantic.queries.length === 60, 'Wrong retained vector fixture');
  deepStrictEqual(retainedLock, fixtureLock, 'Retained fixture lock mismatch');
  check(fixtureLock.sha256 === semanticSha256 && fixtureLock.fixture === semanticName + '.json',
    'Retained fixture lock identity mismatch');
  const { candidate, passages, queries } = study.semantic;
  deepStrictEqual(evidence.candidate, candidate, 'Retained encoder identity mismatch');
  const entries = [...passages.map(row => ({ ...row, kind: 'passage' })),
    ...queries.map(row => ({ ...row, kind: 'query' }))];
  check(Array.isArray(evidence.rows) && evidence.rows.length === entries.length, 'Retained vector count mismatch');
  for (const [index, entry] of entries.entries()) {
    const row = evidence.rows[index];
    check(row?.id === entry.id && row.kind === entry.kind && row.textSha256 === digest(entry.text),
      'Retained vector ID, kind or UTF-8 text hash mismatch: ' + entry.id);
    check(Array.isArray(row.vector) && row.vector.length === candidate.dimensions,
      'Retained vector dimension mismatch: ' + entry.id);
    check(row.vector.every(Number.isFinite), 'Nonfinite retained vector: ' + entry.id);
    const norm = Math.hypot(...row.vector);
    check(Math.abs(norm - 1) <= 0.01, 'Retained vector normalization mismatch: ' + entry.id);
  }

  check(bytesSha256 === collectionSha256, 'Retained encoder.json SHA-256 mismatch');
  const vectors = validateQualityCollection(evidence, collectionRun, study.semantic);
  return {
    vectors,
    identity: {
      ...candidate, runId: evidence.runId, collectionSha256, fixtureSha256: semanticSha256,
      passages: passages.length, queries: queries.length, normalizationTolerance: 0.01,
      formatting: 'Recorded format ' + candidate.format + '; every row textSha256 equals SHA-256 of the exact ' +
        'fixture UTF-8 text (no title prefix, no other passage or query text).',
    },
  };
}

export function loadRetained(study) {
  const bytes = readFileSync(retainedDir + '/encoder.json');
  return validateRetainedCollection(study, JSON.parse(bytes),
    readJson(retainedDir + '/fixture.lock.json'),
    readJson('planning/fixtures/semantic-retrieval-v1.lock.json'), digest(bytes));
}

// Differential check: the cutoff and calibrated per-language metrics recorded by the 2026-10-21 run must
// be reproduced exactly from the retained vectors before any new configuration is scored beside them. The
// recorded languages must equal the fixture's, every recorded field is compared (false-match rate and the
// pass flag included), and an unknown or missing field refuses the check.
export function checkRecordedReproduction(recorded, calibration, calibratedByLanguage, fixture) {
  check(recorded?.runId === collectionRun.runId && recorded.fixtureSha256 === semanticSha256,
    'Recorded quality result identity mismatch');
  deepStrictEqual(recorded.thresholds, fixture.thresholds, 'Recorded thresholds differ from the fixture');
  check(recorded.calibration?.cutoff === calibration.cutoff, 'Recorded calibrated cutoff not reproduced');
  const languages = Object.keys(fixture.languages).sort();
  deepStrictEqual(Object.keys(recorded.byLanguage ?? {}).sort(), languages, 'Recorded languages differ from the fixture');
  const { recallAt5: minRecall, ndcgAt10: minNdcg, falseMatchRate: maxFalse } = fixture.thresholds;
  for (const language of languages) {
    const row = recorded.byLanguage[language];
    deepStrictEqual(Object.keys(row ?? {}).sort(), [...recordedLanguageFields], 'Recorded result fields changed: ' + language);
    const actual = calibratedByLanguage[language];
    const hits = actual?.unanswerableWithHits;
    const falseMatchRate = hits && hits.total > 0 ? hits.count / hits.total : Number.NaN;
    check(actual && actual.scope === fixture.languages[language] && row.scope === actual.scope &&
      actual.recallAt5 === row.recallAt5 && actual.ndcgAt10 === row.ndcgAt10 &&
      actual.answerable === row.answerable && actual.unanswerable === row.unanswerable &&
      hits.total === row.unanswerable && falseMatchRate === row.falseMatchRate &&
      row.passed === (actual.recallAt5 >= minRecall && actual.ndcgAt10 >= minNdcg && falseMatchRate <= maxFalse) &&
      Array.isArray(row.queries) && row.queries.length === row.answerable + row.unanswerable,
    'Recorded calibrated USE-QA result not reproduced: ' + language);
  }
  return { cutoff: recorded.calibration.cutoff, languages, qualitySha256 };
}

export function validateRecordedQuality(bytes) {
  check(digest(bytes) === qualitySha256, 'Retained quality.json SHA-256 mismatch');
  return JSON.parse(bytes);
}

export const loadRecordedQuality = () => validateRecordedQuality(readFileSync(retainedDir + '/quality.json'));
