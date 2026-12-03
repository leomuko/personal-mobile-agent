// Run: node --test scripts/retrieval_bakeoff/
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { digest } from '../semantic-quality.mjs';
import { allowFixture, checkRecordedReproduction, loadRecordedQuality, loadStudyFixture, multiField, readJson,
  retainedDir, validateRecordedQuality, validateRetainedCollection } from './fixtures.mjs';
import { validateAlternativePacks, validateLexical, validatePack } from './exports.mjs';
import { candidateRankings, fuse, fusionK, packingCoverage, reportConfiguration, scoreQuery, summarize, tiesWithin,
  unavailableConfigurations } from './scoring.mjs';
import { main, semanticRows, table } from './run.mjs';

const close = (actual, expected) => assert.ok(Math.abs(actual - expected) < 1e-12, `${actual} != ${expected}`);
const query = (grades, extra = {}) => ({ id: 'q', grades, required: Object.keys(grades), language: 'en',
  split: 'evaluation', multiField: Object.keys(grades).length > 1, ...extra });
const hits = (...ids) => ids.map((id, index) => ({ id, score: 1 - index / 100 }));

test('Recall@5 and nDCG@10 keep the declared definitions', () => {
  const row = scoreQuery(query({ a: 3, f: 3 }), hits('a', 'b', 'c', 'd', 'e', 'f'));
  assert.equal(row.recallAt5, 0.5); // the relevant sixth hit does not count at 5
  const gain = 2 ** 3 - 1;
  close(row.ndcgAt10, (gain + gain / Math.log2(7)) / (gain + gain / Math.log2(3)));
  const graded = scoreQuery(query({ a: 1, b: 3 }), hits('a', 'b'));
  close(graded.ndcgAt10, (1 + 7 / Math.log2(3)) / (7 + 1 / Math.log2(3)));
  const none = scoreQuery(query({}), hits('a'));
  assert.equal(none.recallAt5, null);
  assert.equal(none.unanswerableWithHits, true);
  assert.equal(scoreQuery(query({}), []).unanswerableWithHits, false);
});

test('reciprocal rank fusion uses k = 60 and breaks exact ties by passage ID', () => {
  assert.equal(fusionK, 60);
  const fused = fuse(hits('a', 'b'), hits('b', 'c'));
  assert.deepEqual(fused.map(hit => hit.id), ['b', 'a', 'c']);
  close(fused[0].score, 1 / 62 + 1 / 61);
  close(fused[1].score, 1 / 61);
  // Mirror-image inputs tie exactly; ID order decides, independent of input order.
  assert.deepEqual(fuse(hits('y', 'x'), hits('x', 'y')).map(hit => hit.id), ['x', 'y']);
  assert.deepEqual(fuse(hits('x', 'y'), hits('y', 'x')).map(hit => hit.id), ['x', 'y']);
  assert.equal(tiesWithin([{ id: 'x', score: 1 }, { id: 'y', score: 1 }, { id: 'z', score: 0.5 }]), 1);
  assert.equal(tiesWithin(hits('a', 'b', 'c')), 0);
});

test('fusion refuses oversized or duplicated inputs', () => {
  const many = Array.from({ length: 51 }, (_, index) => ({ id: 'p' + index, score: 1 }));
  assert.throws(() => fuse(many, []), /candidate cap/);
  assert.throws(() => fuse([], many), /candidate cap/);
  assert.throws(() => fuse(hits('a', 'a'), []), /Duplicate/);
});

test('all-required packing: a relevant fifth hit or one of two required passages does not count', () => {
  const packed = ['a', 'b', 'c', 'd'];
  assert.equal(packingCoverage(['e'], packed), false); // fifth hit, never packed
  assert.equal(packingCoverage(['a', 'x'], packed), false); // partial multi-required
  assert.equal(packingCoverage(['a', 'd'], packed), true);
  assert.equal(packingCoverage([], packed), null);
  assert.throws(() => packingCoverage(['a'], ['a', 'b', 'c', 'd', 'e']), /four/);
  // A query that is perfect at Recall@5 can still fail packing.
  const row = scoreQuery(query({ a: 3, e: 3 }), hits('a', 'b', 'c', 'd', 'e'), { packedIds: packed });
  assert.equal(row.recallAt5, 1);
  assert.equal(row.allRequiredPacked, false);
  assert.deepEqual(row.missingFromPack, ['e']);
});

test('summary withholds packing coverage unless every answerable query has a pack', () => {
  const packedRow = scoreQuery(query({ a: 3 }), hits('a'), { packedIds: ['a'] });
  const missRow = scoreQuery(query({ b: 3 }), hits('a'), { packedIds: ['a'] });
  assert.deepEqual(summarize([packedRow, missRow]).allRequiredEvidencePacking, { packed: 1, total: 2, coverage: 0.5 });
  assert.equal(summarize([packedRow, scoreQuery(query({ a: 3 }), hits('a'))]).allRequiredEvidencePacking, null);
});

test('failure listings separate misses, packing failures and unanswerable hits', () => {
  const rows = [
    scoreQuery(query({ a: 3, b: 3 }, { id: 'two' }), hits('a', 'c', 'd', 'e', 'f', 'b'),
      { packedIds: ['a', 'c', 'd', 'e'] }),
    scoreQuery(query({ a: 3 }, { id: 'one' }), hits('b', 'c', 'd', 'e', 'f', 'a'), { packedIds: ['b', 'c', 'd', 'e'] }),
    scoreQuery(query({}, { id: 'none', unanswerable: true }), hits('a'), { packedIds: ['a'] }),
  ];
  const report = reportConfiguration({ languages: { en: 'required' } }, rows);
  // Only queries with more than one required unit are multi-field; the withdrawn entity grouping is absent.
  assert.deepEqual(report.multiFieldFailures, { missedAt5: ['two'], notAllRequiredPacked: ['two'], unanswerableWithHits: [] });
  assert.equal(report.entityFailures, undefined);
  assert.equal('entity' in rows[0], false);
});

test('multi-field means more than one distinct required unit', () => {
  assert.equal(multiField([]), false);
  assert.equal(multiField(['a']), false);
  assert.equal(multiField(['a', 'b']), true);
  const study = loadStudyFixture('semantic-retrieval-v1');
  assert.ok(study.queries.every(row => row.multiField === (row.required.length > 1)));
  assert.ok(study.queries.some(row => row.required.length === 1 && row.multiField === false));
});

test('the comparison table labels packing coverage and diagnostic languages', () => {
  const diagnostic = { scope: 'diagnostic', answerable: 1, unanswerable: 0, recallAt5: 0, ndcgAt10: 0,
    unanswerableWithHits: { count: 0, total: 0 } };
  const body = table({ fixtures: { semantic: { configurations: { lexical: {
    status: 'REPORTED', byLanguage: { ja: diagnostic, sw: diagnostic }, otherSplits: {}, incompleteQueries: [],
  } } } } });
  assert.match(body, /All-required packed \(single-turn\)/);
  assert.match(body, /\| ja diagnostic \|/);
  assert.match(body, /\| sw diagnostic \|/);
});

test('answer-quality-v2 and unknown fixtures are refused before anything is opened', () => {
  assert.throws(() => allowFixture('answer-quality-v2'), /Excluded or unknown fixture/);
  assert.throws(() => loadStudyFixture('answer-quality-v2'), /Excluded or unknown fixture/);
  assert.throws(() => main(['score', 'semantic-retrieval-v1', 'answer-quality-v2']), /Excluded or unknown fixture/);
  assert.throws(() => main(['score', 'semantic-retrieval-v1', 'semantic-retrieval-v1']), /Duplicate/);
});

test('no bakeoff mode reads an answer-quality-v2 path', () => {
  const work = mkdtempSync(join(tmpdir(), 'bakeoff-v2-'));
  try {
    const guard = join(work, 'guard.mjs');
    writeFileSync(guard, `import fs from 'node:fs'; import { syncBuiltinESMExports } from 'node:module';
for (const name of ['readFileSync', 'readdirSync', 'lstatSync', 'statSync', 'existsSync', 'openSync']) {
  const original = fs[name];
  fs[name] = (path, ...rest) => { if (String(path).includes('answer-quality-v2')) throw new Error('v2 read: ' + path); return original(path, ...rest); };
}
syncBuiltinESMExports();\n`);
    // Positive control: the guard does intercept an ESM named import of a v2 path.
    const control = spawnSync(process.execPath, ['--import', guard, '--input-type=module', '-e',
      "import { existsSync } from 'node:fs'; existsSync('planning/fixtures/answer-quality-v2');"], { encoding: 'utf8' });
    assert.notEqual(control.status, 0);
    assert.match(control.stderr, /v2 read/);
    for (const mode of ['prepare', 'retained-only']) {
      const result = spawnSync(process.execPath, ['--import', guard, 'scripts/retrieval_bakeoff/run.mjs', mode],
        { encoding: 'utf8', env: { ...process.env, RETRIEVAL_BAKEOFF_WORK_DIR: work } });
      assert.equal(result.status, 0, result.stderr);
    }
    const refused = spawnSync(process.execPath, ['--import', guard, 'scripts/retrieval_bakeoff/run.mjs', 'score',
      'answer-quality-v2'], { encoding: 'utf8', env: { ...process.env, RETRIEVAL_BAKEOFF_WORK_DIR: work } });
    assert.equal(refused.status, 1);
    assert.match(refused.stderr, /Excluded or unknown fixture: answer-quality-v2/);
    assert.doesNotMatch(refused.stderr, /v2 read/);
  } finally {
    rmSync(work, { recursive: true, force: true });
  }
});

test('dense and fusion comparisons are UNAVAILABLE where no retained vectors exist', () => {
  const marked = unavailableConfigurations();
  assert.deepEqual(Object.keys(marked), ['use-qa', 'use-qa-calibrated', 'hybrid']);
  assert.ok(Object.values(marked).every(row => row.status === 'UNAVAILABLE'));
});

const encoderPath = retainedDir + '/encoder.json';
const retained = existsSync(encoderPath);

test('retained USE-QA vectors refuse any identity, text, dimension or normalization mismatch', { skip: !retained &&
  'retained encoder.json is absent (git-ignored benchmark result)' }, () => {
  const study = loadStudyFixture('semantic-retrieval-v1');
  const bytes = readFileSync(encoderPath);
  const fixtureLock = readJson('planning/fixtures/semantic-retrieval-v1.lock.json');
  const retainedLock = readJson(retainedDir + '/fixture.lock.json');
  const run = (mutate = () => {}, lock = retainedLock, sha = digest(bytes)) => {
    const evidence = JSON.parse(bytes);
    mutate(evidence);
    return validateRetainedCollection(study, evidence, lock, fixtureLock, sha);
  };
  const ok = run();
  assert.equal(ok.vectors.size, 94);
  assert.equal(ok.identity.dimensions, 100);
  const cases = [
    [e => { e.rows[0].textSha256 = digest('Title: ' + study.semantic.passages[0].text); }, /text hash/],
    [e => { e.rows[40].id = 'eval99'; }, /ID, kind/],
    [e => { e.rows[3].kind = 'query'; }, /ID, kind/],
    [e => { e.rows[5].vector.pop(); }, /dimension/],
    [e => { e.rows[6].vector = e.rows[6].vector.map(value => value * 1.1); }, /normalization/],
    [e => { e.rows[7].vector[0] = Number.NaN; }, /Nonfinite/],
    [e => { e.candidate.headIndex = 1; }, /encoder identity/],
    [e => { e.candidate.artifactSha256 = '0'.repeat(64); }, /encoder identity/],
    [e => { e.candidate.tokenizerSha256 = '0'.repeat(64); }, /encoder identity/],
    [e => { e.candidate.format = 'TITLE_PREFIXED'; }, /encoder identity/],
    [e => { e.rows.pop(); }, /count/],
  ];
  for (const [mutate, message] of cases) assert.throws(() => run(mutate), message);
  assert.throws(() => run(undefined, { ...retainedLock, sha256: '0'.repeat(64) }), /lock mismatch/);
  assert.throws(() => run(undefined, retainedLock, '0'.repeat(64)), /SHA-256 mismatch/);
});

test('recorded calibrated USE-QA result must be reproduced exactly', { skip: !retained &&
  'retained results are absent' }, () => {
  const recorded = loadRecordedQuality();
  const fixture = loadStudyFixture('semantic-retrieval-v1').semantic;
  const calibrated = Object.fromEntries(Object.entries(recorded.byLanguage).map(([language, row]) => [language,
    { scope: row.scope, recallAt5: row.recallAt5, ndcgAt10: row.ndcgAt10, answerable: row.answerable,
      unanswerable: row.unanswerable,
      unanswerableWithHits: { count: Math.round(row.falseMatchRate * row.unanswerable), total: row.unanswerable } }]));
  const check = (rec = recorded, actual = calibrated, calibration = recorded.calibration) =>
    checkRecordedReproduction(rec, calibration, actual, fixture);
  assert.equal(check().cutoff, recorded.calibration.cutoff);
  assert.deepEqual(check().languages, ['en', 'ja', 'sw']);
  assert.throws(() => check(recorded, calibrated, { cutoff: 0.5 }), /cutoff/);
  const changed = (language, field, value) => ({ ...calibrated, [language]: { ...calibrated[language], [field]: value } });
  assert.throws(() => check(recorded, changed('en', 'recallAt5', 0.5)), /not reproduced: en/);
  assert.throws(() => check(recorded, changed('en', 'ndcgAt10', 0.5)), /not reproduced: en/);
  assert.throws(() => check(recorded, changed('sw', 'answerable', 4)), /not reproduced: sw/);
  assert.throws(() => check(recorded, changed('sw', 'unanswerable', 2)), /not reproduced: sw/);
  assert.throws(() => check(recorded, changed('ja', 'unanswerableWithHits', { count: 1, total: 1 })), /not reproduced: ja/);
  // The recorded side: a missing language, a changed or extra field, or a flipped pass flag is refused.
  const recordedWith = mutate => { const copy = structuredClone(recorded); mutate(copy); return copy; };
  assert.throws(() => check(recordedWith(r => { r.byLanguage = {}; })), /languages differ/);
  assert.throws(() => check(recordedWith(r => { delete r.byLanguage.en; })), /languages differ/);
  assert.throws(() => check(recordedWith(r => { r.byLanguage.en.falseMatchRate = 0.05; })), /not reproduced: en/);
  assert.throws(() => check(recordedWith(r => { r.byLanguage.en.passed = true; })), /not reproduced: en/);
  assert.throws(() => check(recordedWith(r => { r.byLanguage.en.queries.pop(); })), /not reproduced: en/);
  assert.throws(() => check(recordedWith(r => { delete r.byLanguage.sw.passed; })), /fields changed: sw/);
  assert.throws(() => check(recordedWith(r => { r.byLanguage.ja.extra = 1; })), /fields changed: ja/);
  assert.throws(() => check(recordedWith(r => { r.thresholds.recallAt5 = 0.4; })), /thresholds/);
  // The recorded file itself is hash-pinned.
  const bytes = readFileSync(retainedDir + '/quality.json');
  assert.deepEqual(validateRecordedQuality(bytes), recorded);
  assert.throws(() => validateRecordedQuality(Buffer.concat([bytes, Buffer.from(' ')])), /quality.json SHA-256/);
});

// A tiny synthetic study and a consistent export, then targeted corruption of the export.
const syntheticSource = 'a'.repeat(64);
function syntheticLexical() {
  const sources = [
    { id: 's1', text: 'Alpha beta. Gamma delta.', units: [{ id: 's1:0-11', startUtf16: 0, endUtf16: 11 },
      { id: 's1:11-24', startUtf16: 11, endUtf16: 24 }] },
    { id: 's2', text: 'Epsilon zeta.', units: [{ id: 's2:0-13', startUtf16: 0, endUtf16: 13 }] },
  ];
  const study = { name: 'synthetic', sha256: 'f'.repeat(64), sources,
    queries: [{ id: 'q1', text: 'beta zeta' }] };
  const unitText = new Map(sources.flatMap(source => source.units.map(unit =>
    [unit.id, source.text.slice(unit.startUtf16, unit.endUtf16)])));
  const ranked = [{ id: 's1:0-11', score: 1 }, { id: 's2:0-13', score: 1 }];
  const bytes = ranked.reduce((sum, hit) => sum + Buffer.byteLength(unitText.get(hit.id)), 0);
  const evidence = {
    schema: 1, fixture: 'synthetic', fixtureSha256: 'f'.repeat(64), sourceSha256: syntheticSource,
    segmentationDifferences: [], peakOpenCursors: 1,
    budgetProfile: { contextTokens: 4096, outputTokens: 512, retrievalTextBudget: 3000, maxPacked: 4,
      scope: 'SOURCES', promptVersion: 'grounded-prompt-v1', budgetVersion: 'gemma4-e2b-byte-bound-v2' },
    passages: [...unitText].map(([id, text], index) => ({ id, source: id.split(':')[0],
      startUtf16: Number(id.split(':')[1].split('-')[0]), endUtf16: Number(id.split('-')[1]),
      textSha256: digest(text), sqliteId: index + 1 })),
    queries: [{ id: 'q1', textSha256: digest('beta zeta'), ranked,
      retrieval: { status: 'COMPLETE', reason: null, queryTermsTruncated: false, coverageComplete: true,
        indexedRevisions: 2, totalRevisions: 2, scannedMatches: 2, keywordCandidatesUpperBound: 2,
        fetchedPassages: 2, textUtf8Bytes: bytes },
      pack: { candidateIds: ranked.map(hit => hit.id), offeredIds: ranked.map(hit => hit.id),
        packedIds: ranked.map(hit => hit.id), excludedPassages: 0, unfitPassages: 0, textUtf8Bytes: bytes,
        plainInputBound: 30, instructionAndDelimitersBound: 100, passageAndLabelsBound: 40, inputBound: 170,
        remainingInputBudget: 3584 - 170, historyMessages: 0, titleBytes: 0 } }],
  };
  return { study, evidence };
}

test('lexical export validation accepts a consistent export and refuses corrupted ones', () => {
  const { study, evidence } = syntheticLexical();
  assert.equal(validateLexical(study, evidence, syntheticSource).rows.size, 1);
  const corrupt = mutate => {
    const copy = structuredClone(evidence);
    mutate(copy);
    return () => validateLexical(study, copy, syntheticSource);
  };
  assert.throws(corrupt(e => { e.segmentationDifferences = [{ source: 's1' }]; }), /segmentation differs/);
  assert.throws(corrupt(e => { e.fixtureSha256 = '0'.repeat(64); }), /fixture identity/);
  assert.throws(corrupt(e => { e.passages[0].endUtf16 = 12; }), /span or text/);
  // Equal scores must follow ascending row ID, the production heap order.
  assert.throws(corrupt(e => { e.passages[0].sqliteId = 9; }), /misordered/);
  assert.throws(corrupt(e => { e.queries[0].retrieval.reason = 'QUERY_LIMIT'; e.queries[0].retrieval.status = 'INCOMPLETE'; }),
    /work or status/);
  assert.throws(corrupt(e => { e.queries[0].retrieval.queryTermsTruncated = true; }), /work or status/);
  assert.throws(corrupt(e => { e.queries[0].retrieval.scannedMatches = 4097; }), /work or status/);
  assert.throws(corrupt(e => { e.peakOpenCursors = 2; }), /cursor/);
  assert.throws(corrupt(e => { e.queries[0].pack.titleBytes = 5; }), /budget/);
  assert.throws(corrupt(e => { e.queries[0].pack.historyMessages = 1; }), /budget/);
  assert.throws(corrupt(e => { e.queries[0].pack.packedIds = ['s2:0-13', 's1:0-11']; }), /passage IDs/);
  assert.throws(corrupt(e => { e.queries[0].pack.offeredIds = ['s1:0-11']; }), /passage IDs/);
  assert.throws(corrupt(e => { e.budgetProfile.promptVersion = 'exact-fixed'; }), /packing profile/);
  assert.throws(corrupt(e => { e.budgetProfile.contextTokens++; e.queries[0].pack.remainingInputBudget++; }), /packing profile/);
  assert.throws(corrupt(e => { e.budgetProfile.outputTokens++; e.queries[0].pack.remainingInputBudget--; }), /packing profile/);
  const { textById } = validateLexical(study, evidence, syntheticSource);
  assert.throws(corrupt(e => {
    const row = e.queries[0];
    row.pack = packOnlyFirst(row.pack, textById);
    row.retrieval.textUtf8Bytes = row.pack.textUtf8Bytes;
  }), /Lexical packer must see the production results/);
});

test('titled packing validates each charge and requires titles to account for displacement', () => {
  const { study, evidence } = syntheticLexical();
  const pack = evidence.queries[0].pack;
  // Each numbered label and its newlines cost 15 bytes, plus the 11- and 13-byte passage bodies.
  Object.assign(pack, { passageAndLabelsBound: 54, inputBound: 184, remainingInputBudget: 3400 });
  evidence.queries[0].titledPack = { titleVersion: 'source-titles-v1', packedIds: [...pack.packedIds], shownTitles: 2,
    offeredTitleUtf8Bytes: [20, 20], passageAndLabelsBound: 54, titleUtf8Bytes: 40,
    unfitPassages: 0, inputBound: pack.inputBound + 40 };
  assert.equal(validateLexical(study, evidence, syntheticSource).rows.size, 1);
  const corrupt = mutate => {
    const copy = structuredClone(evidence);
    mutate(copy.queries[0].titledPack);
    return () => validateLexical(study, copy, syntheticSource);
  };
  assert.throws(corrupt(t => { t.titleVersion = null; }), /titled packing/);
  assert.throws(corrupt(t => { t.packedIds = ['s2:0-13', 's1:0-11']; }), /titled packing/);
  assert.throws(corrupt(t => { t.shownTitles = 3; }), /titled packing/);
  assert.throws(corrupt(t => { t.inputBound = pack.inputBound - 1; }), /titled packing/);
  assert.throws(corrupt(t => { t.inputBound = 3585; }), /titled packing/);
  assert.throws(corrupt(t => { t.unfitPassages = 1; }), /titled packing/);
  assert.throws(corrupt(t => {
    Object.assign(t, { offeredTitleUtf8Bytes: [15, 20], titleUtf8Bytes: 35, inputBound: pack.inputBound + 35 });
  }), /titled packing/);

  const plainWithLittleRoom = 3584 - 100 - 54 - 7;
  Object.assign(pack, { plainInputBound: plainWithLittleRoom, inputBound: 3577, remainingInputBudget: 7 });
  const displaced = evidence.queries[0].titledPack;
  Object.assign(displaced, { packedIds: pack.packedIds.slice(0, 1), shownTitles: 1, offeredTitleUtf8Bytes: [16, 20],
    passageAndLabelsBound: 26, titleUtf8Bytes: 16, unfitPassages: 1, inputBound: 3565 });
  assert.equal(validateLexical(study, evidence, syntheticSource).rows.size, 1, 'title overhead can cause a lower final bound');
  assert.throws(corrupt(t => { t.inputBound = plainWithLittleRoom; }), /titled packing cost/);
  assert.throws(corrupt(t => { t.inputBound = 3564; }), /titled packing cost/);
  assert.throws(corrupt(t => { t.passageAndLabelsBound = 0; }), /titled packing cost/);
  assert.throws(corrupt(t => {
    Object.assign(t, { shownTitles: 0, offeredTitleUtf8Bytes: [0, 0], titleUtf8Bytes: 0, inputBound: 3549 });
  }), /titled packing displacement/);
  pack.plainInputBound -= 100;
  pack.inputBound -= 100;
  pack.remainingInputBudget += 100;
  displaced.inputBound -= 100;
  assert.throws(() => validateLexical(study, evidence, syntheticSource), /titled packing displacement/);

  // The first title alone can make the first passage unfit. The fallback renders no titles or instructions.
  Object.assign(pack, { plainInputBound: plainWithLittleRoom, inputBound: 3577, remainingInputBudget: 7 });
  Object.assign(displaced, { packedIds: [], shownTitles: 0, offeredTitleUtf8Bytes: [120, 20],
    passageAndLabelsBound: 0, titleUtf8Bytes: 0, unfitPassages: 2, inputBound: plainWithLittleRoom });
  assert.equal(validateLexical(study, evidence, syntheticSource).rows.size, 1);
  assert.throws(corrupt(t => { t.inputBound--; }), /titled packing cost/);
});

test('titled displacement honors the exact input boundary and requires the untitled passage to fit', () => {
  const { study, evidence } = syntheticLexical();
  const row = evidence.queries[0];
  const { pack } = row;
  // The fixture's framed passage sizes are 26 and 28. Title charges are 16 and 20.
  const inputLimit = evidence.budgetProfile.contextTokens - evidence.budgetProfile.outputTokens;
  const setBounds = (nextWithoutTitles, reportedUntitled = nextWithoutTitles) => {
    const plain = nextWithoutTitles - 100 - 26 - 28;
    Object.assign(pack, {
      plainInputBound: plain, passageAndLabelsBound: reportedUntitled - plain - 100,
      inputBound: reportedUntitled, remainingInputBudget: inputLimit - reportedUntitled,
    });
    row.titledPack = {
      titleVersion: 'source-titles-v1', packedIds: pack.packedIds.slice(0, 1),
      offeredTitleUtf8Bytes: [16, 20], passageAndLabelsBound: 26, shownTitles: 1,
      titleUtf8Bytes: 16, unfitPassages: 1, inputBound: plain + 100 + 26 + 16,
    };
  };
  const validate = () => validateLexical(study, evidence, syntheticSource);
  setBounds(inputLimit + 1 - 36); // Adding both titles takes the second passage one byte over.
  assert.equal(validate().rows.size, 1);
  setBounds(inputLimit - 36); // The assembler would have kept a second passage that exactly fits.
  assert.throws(validate, /titled packing displacement/);
  setBounds(inputLimit + 1, inputLimit); // The untitled export underreports its passage cost by a byte.
  assert.throws(validate, /titled packing displacement/);
});

test('lexical exports bound to another production source are refused as stale', () => {
  const { study, evidence } = syntheticLexical();
  assert.throws(() => validateLexical(study, evidence, 'b'.repeat(64)), /Stale or unbound/);
  assert.throws(() => validateLexical(study, { ...evidence, sourceSha256: undefined }, syntheticSource), /Stale or unbound/);
});

test('the production source manifest binds the JVM exporter and fixture database', () => {
  const sources = readFileSync(new URL('./production-sources.txt', import.meta.url), 'utf8').trim().split('\n');
  for (const name of ['bakeoff/RetrievalBakeoffExportTest.kt', 'data/PassageTestDatabase.kt'])
    assert.ok(sources.includes('shared/src/jvmTest/kotlin/dev/edgecompanion/core/sources/' + name));
});

// Consistent shared-packer output for the given offered IDs (at most four packed).
function syntheticPack(candidateIds, unitText) {
  const offeredIds = candidateIds.slice(0, 8);
  const packedIds = offeredIds.slice(0, 4);
  const bytes = offeredIds.reduce((sum, id) => sum + Buffer.byteLength(unitText.get(id)), 0);
  const inputBound = 30 + (packedIds.length ? 100 + 10 * packedIds.length : 0);
  return { candidateIds, offeredIds, packedIds, excludedPassages: 0, unfitPassages: offeredIds.length - packedIds.length,
    textUtf8Bytes: bytes, plainInputBound: 30, instructionAndDelimitersBound: 100,
    passageAndLabelsBound: packedIds.length ? 10 * packedIds.length : 0, inputBound,
    remainingInputBudget: 3584 - inputBound, historyMessages: 0, titleBytes: 0 };
}

function packOnlyFirst(pack, unitText) {
  return { ...syntheticPack(pack.candidateIds.slice(0, 1), unitText), candidateIds: pack.candidateIds };
}

test('shared pack verification rejects a self-consistent fifth packed hit', () => {
  const ids = ['a', 'b', 'c', 'd', 'e'];
  const unitText = new Map(ids.map(id => [id, id]));
  const pack = syntheticPack(ids, unitText);
  Object.assign(pack, { packedIds: ids, unfitPassages: 0, passageAndLabelsBound: 50, inputBound: 180,
    remainingInputBudget: 3404 });
  assert.throws(() => validatePack(pack, ids, unitText, { contextTokens: 4096, outputTokens: 512, retrievalTextBudget: 3360 },
    'five-packed'), /passage IDs or counts/);
});

test('the calibrated cosine cutoff includes an exactly equal score', () => {
  const study = { semantic: { passages: [{ id: 'match' }, { id: 'other' }] } };
  const vectors = new Map([['q', [1, 0]], ['match', [1, 0]], ['other', [0, 1]]]);
  assert.deepEqual(candidateRankings(study, vectors, { id: 'q' }, 1)['use-qa-calibrated'], [{ id: 'match', score: 1 }]);
});

function syntheticAlternatives(lexicalStatus = {}) {
  const { study, evidence } = syntheticLexical();
  Object.assign(evidence.queries[0].retrieval, lexicalStatus);
  const lexical = validateLexical(study, evidence, syntheticSource);
  const unitText = lexical.textById;
  const dense = [{ id: 's2:0-13', score: 0.9 }, { id: 's1:11-24', score: 0.8 }];
  const rankings = new Map([['q1', { 'use-qa': dense, 'use-qa-calibrated': dense.slice(0, 1) }]]);
  const fused = fuse(evidence.queries[0].ranked, dense);
  const exportData = { schema: 2, fixture: study.name, fixtureSha256: study.sha256, sourceSha256: syntheticSource,
    rows: ['use-qa', 'use-qa-calibrated'].map(configuration => ({ configuration, id: 'q1',
      pack: syntheticPack(rankings.get('q1')[configuration].map(hit => hit.id), unitText) })),
    hybrid: [{ configuration: 'hybrid', id: 'q1', ranked: fused,
      retrieval: { requestedMode: 'HYBRID', executedMode: 'HYBRID', semanticStatus: 'COMPLETED',
        status: evidence.queries[0].retrieval.status, reason: evidence.queries[0].retrieval.reason,
        queryTermsTruncated: evidence.queries[0].retrieval.queryTermsTruncated },
      pack: syntheticPack(fused.map(hit => hit.id), unitText) }] };
  return { study, lexical, rankings, exportData };
}

test('hybrid rows must keep the lexical status: fusion never drops QUERY_LIMIT or relabels COMPLETE', () => {
  const ok = syntheticAlternatives();
  assert.equal(validateAlternativePacks(ok.study, ok.lexical, ok.rankings, ok.exportData).differential, 1);
  const limited = syntheticAlternatives({ reason: 'QUERY_LIMIT', status: 'INCOMPLETE', queryTermsTruncated: true });
  assert.equal(validateAlternativePacks(limited.study, limited.lexical, limited.rankings, limited.exportData).hybrid.size, 1);
  for (const [field, value] of [['reason', null], ['status', 'COMPLETE'], ['queryTermsTruncated', false],
    ['semanticStatus', 'STALE']]) {
    const altered = structuredClone(limited.exportData);
    altered.hybrid[0].retrieval[field] = value;
    assert.throws(() => validateAlternativePacks(limited.study, limited.lexical, limited.rankings, altered), /status mismatch/);
  }
  const relabelled = structuredClone(ok.exportData);
  relabelled.hybrid[0].retrieval.executedMode = 'LEXICAL';
  assert.throws(() => validateAlternativePacks(ok.study, ok.lexical, ok.rankings, relabelled), /status mismatch/);
  const otherSource = structuredClone(ok.exportData);
  otherSource.sourceSha256 = 'c'.repeat(64);
  assert.throws(() => validateAlternativePacks(ok.study, ok.lexical, ok.rankings, otherSource), /production source/);
});

test('hybrid validation checks the exact fused score and all offered hits', () => {
  const { study, lexical, rankings, exportData } = syntheticAlternatives();
  const alteredScore = structuredClone(exportData);
  alteredScore.hybrid[0].ranked.at(-1).score /= 2; // Remains ordered and finite.
  assert.throws(() => validateAlternativePacks(study, lexical, rankings, alteredScore), /differs from the declared rule/);
  const omittedHit = structuredClone(exportData);
  omittedHit.hybrid[0].pack = packOnlyFirst(omittedHit.hybrid[0].pack, lexical.textById);
  assert.throws(() => validateAlternativePacks(study, lexical, rankings, omittedHit), /Hybrid packer must see the hybrid results/);
});

test('hybrid is scored with its own ranking, pack and status, never the use-qa pack', () => {
  const { study, lexical, rankings, exportData } = syntheticAlternatives({ reason: 'QUERY_LIMIT', status: 'INCOMPLETE',
    queryTermsTruncated: true });
  const alternatives = validateAlternativePacks(study, lexical, rankings, exportData);
  const studyQueries = { ...study, queries: [{ id: 'q1', required: ['s1:11-24'], grades: { 's1:11-24': 1 }, language: 'en',
    split: 'evaluation', multiField: false }] };
  const [hybridRow] = semanticRows(studyQueries, 'hybrid', rankings, alternatives);
  const [denseRow] = semanticRows(studyQueries, 'use-qa', rankings, alternatives);
  assert.deepEqual(hybridRow.packed, exportData.hybrid[0].pack.packedIds);
  assert.notDeepEqual(hybridRow.packed, denseRow.packed);
  assert.deepEqual(hybridRow.top, exportData.hybrid[0].ranked.map(hit => hit.id));
  assert.equal(hybridRow.retrieval.reason, 'QUERY_LIMIT');
  assert.equal(denseRow.retrieval, undefined);
});
