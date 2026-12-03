import { deepStrictEqual } from 'node:assert/strict';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { digest } from '../semantic-quality.mjs';
import { check, readJson, semanticName, workDir } from './fixtures.mjs';
import { fuse, limits } from './scoring.mjs';

const base64 = text => Buffer.from(text, 'utf8').toString('base64');
const isCount = (value, max) => Number.isInteger(value) && value >= 0 && value <= max;

/** Paths and byte hashes are newline-delimited and shared with the JVM exporter. */
export function productionSourceSha256() {
  const manifest = new URL('./production-sources.txt', import.meta.url);
  const root = new URL('../../', manifest);
  const paths = readFileSync(manifest, 'utf8').trimEnd().split('\n');
  return digest(paths.map(path => `${path}\t${digest(readFileSync(new URL(path, root)))}\n`).join(''));
}

export function prepare(study) {
  const rows = [
    ['H', study.name, study.sha256],
    ...study.sources.flatMap(source => [
      ['S', source.id, source.title, base64(source.text)],
      ...source.units.map(unit => ['E', source.id, unit.id, unit.startUtf16, unit.endUtf16]),
    ]),
    ...study.queries.map(query => ['Q', query.id, base64(query.text)]),
  ];
  mkdirSync(workDir, { recursive: true });
  writeFileSync(workDir + '/' + study.name + '-inputs.tsv', rows.map(row => row.join('\t')).join('\n') + '\n');
}

function fixtureUnits(study) {
  return study.sources.flatMap(source => source.units.map(unit => ({
    ...unit,
    source: source.id,
    text: source.text.slice(unit.startUtf16, unit.endUtf16),
  })));
}

function orderedSubset(ids, allowed) {
  if (!Array.isArray(ids)) return false;
  let previous = -1;
  return ids.every(id => {
    const position = allowed.indexOf(id, previous + 1);
    if (position < 0) return false;
    previous = position;
    return true;
  });
}

export function validatePack(pack, candidateIds, textById, profile, label) {
  deepStrictEqual(pack?.candidateIds, candidateIds, 'Packing candidate order mismatch: ' + label);
  check(orderedSubset(pack.offeredIds, candidateIds) && orderedSubset(pack.packedIds, pack.offeredIds) &&
    pack.packedIds.length <= limits.packedPassages &&
    pack.packedIds.length + pack.excludedPassages + pack.unfitPassages === pack.offeredIds.length,
  'Invalid shared packer passage IDs or counts: ' + label);
  const expectedBytes = pack.offeredIds.reduce((sum, id) => sum + Buffer.byteLength(textById.get(id)), 0);
  const charged = pack.packedIds.length > 0 ? pack.instructionAndDelimitersBound + pack.passageAndLabelsBound : 0;
  check(isCount(pack.excludedPassages, limits.fetchedPassages) && isCount(pack.unfitPassages, limits.fetchedPassages) &&
    pack.textUtf8Bytes === expectedBytes && expectedBytes <= profile.retrievalTextBudget &&
    isCount(pack.inputBound, profile.contextTokens - profile.outputTokens) &&
    isCount(pack.plainInputBound, pack.inputBound) && isCount(pack.instructionAndDelimitersBound, profile.contextTokens) &&
    isCount(pack.passageAndLabelsBound, pack.inputBound) && pack.inputBound === pack.plainInputBound + charged &&
    pack.inputBound + pack.remainingInputBudget === profile.contextTokens - profile.outputTokens &&
    pack.historyMessages === 0 && pack.titleBytes === 0, 'Invalid shared packing budget: ' + label);
}

export function validateLexical(study, evidence, sourceSha256 = productionSourceSha256()) {
  check(evidence?.schema === 1 && evidence.fixture === study.name && evidence.fixtureSha256 === study.sha256,
    'Wrong lexical export fixture identity: ' + study.name);
  check(evidence.sourceSha256 === sourceSha256,
    'Stale or unbound lexical production source; rerun the gated JVM export: ' + study.name);
  check(Array.isArray(evidence.segmentationDifferences) && evidence.segmentationDifferences.length === 0,
    'Production segmentation differs from locked fixture; see segmentationDifferences in ' + study.name + '-lexical.json');
  const expected = fixtureUnits(study);
  const textById = new Map(expected.map(row => [row.id, row.text]));
  const ids = new Set();
  check(Array.isArray(evidence.passages) && evidence.passages.length === expected.length,
    'Production passage count mismatch: ' + study.name);
  for (const [index, unit] of expected.entries()) {
    const actual = evidence.passages[index];
    check(actual?.id === unit.id && actual.source === unit.source && actual.startUtf16 === unit.startUtf16 &&
      actual.endUtf16 === unit.endUtf16 && actual.textSha256 === digest(unit.text) &&
      Number.isSafeInteger(actual.sqliteId) && actual.sqliteId > 0 && !ids.has(actual.sqliteId),
    'Production passage identity, span or text mismatch: ' + unit.id);
    ids.add(actual.sqliteId);
  }
  const sqliteIds = new Map(evidence.passages.map(row => [row.id, row.sqliteId]));
  const profile = evidence.budgetProfile;
  check(profile?.contextTokens === 4096 && profile.outputTokens === 512 && profile.maxPacked === limits.packedPassages &&
    profile.promptVersion === 'grounded-prompt-v1' && profile.budgetVersion === 'gemma4-e2b-byte-bound-v2' &&
    profile.scope === 'SOURCES' && isCount(profile.retrievalTextBudget, limits.fetchedBytes) &&
    profile.retrievalTextBudget > 0, 'Unexpected production packing profile: ' + study.name);
  check(isCount(evidence.peakOpenCursors, limits.openCursors), 'Lexical open cursor cap exceeded');
  check(Array.isArray(evidence.queries) && evidence.queries.length === study.queries.length,
    'Lexical query count mismatch: ' + study.name);
  for (const [index, query] of study.queries.entries()) {
    const row = evidence.queries[index];
    const label = study.name + '/' + query.id;
    check(row?.id === query.id && row.textSha256 === digest(query.text), 'Lexical query identity or text mismatch: ' + label);
    const { ranked, retrieval, pack } = row;
    check(Array.isArray(ranked) && ranked.length <= limits.fetchedPassages, 'Lexical result count cap exceeded: ' + label);
    const rankingIds = ranked.map(hit => hit.id);
    check(new Set(rankingIds).size === ranked.length && ranked.every(({ id, score }, i) =>
      sqliteIds.has(id) && Number.isFinite(score) && score > 0 &&
      (i === 0 || ranked[i - 1].score > score ||
        (ranked[i - 1].score === score && sqliteIds.get(ranked[i - 1].id) < sqliteIds.get(id)))),
    'Invalid or misordered production lexical ranking: ' + label);
    check(retrieval &&
      isCount(retrieval.scannedMatches, limits.postingRows) &&
      isCount(retrieval.keywordCandidatesUpperBound, limits.keywordCandidates) &&
      retrieval.keywordCandidatesUpperBound === Math.min(retrieval.scannedMatches, expected.length, limits.keywordCandidates) &&
      isCount(retrieval.fetchedPassages, limits.fetchedPassages) &&
      retrieval.fetchedPassages >= rankingIds.length && retrieval.keywordCandidatesUpperBound >= retrieval.fetchedPassages &&
      retrieval.textUtf8Bytes === pack?.textUtf8Bytes && typeof retrieval.queryTermsTruncated === 'boolean' &&
      retrieval.totalRevisions === study.sources.length && isCount(retrieval.indexedRevisions, retrieval.totalRevisions) &&
      retrieval.coverageComplete === (retrieval.totalRevisions === retrieval.indexedRevisions) &&
      retrieval.status === (retrieval.reason === null ? 'COMPLETE' : 'INCOMPLETE') &&
      (retrieval.reason === null || ['SCAN_LIMIT', 'DEADLINE', 'CANCELLED', 'CONTEXT_CHANGED', 'QUERY_LIMIT',
        'TEXT_BUDGET', 'REVISION_LIMIT', 'QUOTA'].includes(retrieval.reason)) &&
      (retrieval.reason !== 'QUERY_LIMIT' || retrieval.queryTermsTruncated) &&
      (!retrieval.queryTermsTruncated || retrieval.status === 'INCOMPLETE'), 'Invalid lexical work or status: ' + label);
    validatePack(pack, rankingIds, textById, profile, label);
    deepStrictEqual(pack.offeredIds, rankingIds, 'Lexical packer must see the production results: ' + label);
    if (row.titledPack !== undefined) validateTitled(row.titledPack, pack, textById, profile, label);
  }
  return { evidence, textById, rows: new Map(evidence.queries.map(row => [row.id, row])) };
}

export function loadLexical(study, sourceSha256) {
  return validateLexical(study, readJson(workDir + '/' + study.name + '-lexical.json'), sourceSha256);
}

/** Dense rankings for the JVM export: `configuration, query, id, score, id, score, ...` (scores round-trip exactly). */
export function writeDensePlan(study, rankings) {
  const rows = study.queries.flatMap(query => ['use-qa', 'use-qa-calibrated'].map(configuration => [
    configuration, query.id, ...rankings.get(query.id)[configuration].flatMap(hit => [hit.id, String(hit.score)]),
  ].join('\t')));
  mkdirSync(workDir, { recursive: true });
  writeFileSync(workDir + '/' + semanticName + '-dense.tsv', rows.join('\n') + '\n');
}

function validateTitled(titled, pack, textById, profile, label) {
  const inputLimit = profile.contextTokens - profile.outputTokens;
  check(titled?.titleVersion === 'source-titles-v1' && Array.isArray(titled.packedIds) &&
    titled.packedIds.length <= pack.packedIds.length && titled.packedIds.every((id, index) => id === pack.packedIds[index]) &&
    titled.packedIds.length + titled.unfitPassages === pack.packedIds.length + pack.unfitPassages &&
    Array.isArray(titled.offeredTitleUtf8Bytes) && titled.offeredTitleUtf8Bytes.length === pack.offeredIds.length &&
    titled.offeredTitleUtf8Bytes.every(bytes => bytes === 0 || (isCount(bytes, 135) && bytes >= 16)) &&
    isCount(titled.inputBound, inputLimit),
  'Invalid titled packing export: ' + label);
  const titleById = new Map(pack.offeredIds.map((id, index) => [id, titled.offeredTitleUtf8Bytes[index]]));
  const cost = (id, index) => Buffer.byteLength(`@@@ PASSAGE ${index + 1}\n${textById.get(id)}\n`);
  const passageBytes = titled.packedIds.reduce((sum, id, index) => sum + cost(id, index), 0);
  const shownTitles = titled.packedIds.map(id => titleById.get(id)).filter(bytes => bytes > 0);
  const titleBytes = shownTitles.reduce((sum, bytes) => sum + bytes, 0);
  const plain = pack.plainInputBound;
  const grounded = plain + pack.instructionAndDelimitersBound + passageBytes + titleBytes;
  check(titled.passageAndLabelsBound === passageBytes && titled.shownTitles === shownTitles.length &&
    titled.titleUtf8Bytes === titleBytes && titled.inputBound === (titled.packedIds.length ? grounded : plain),
  'Invalid titled packing cost: ' + label);
  const nextIndex = titled.packedIds.length;
  const next = pack.packedIds[nextIndex];
  if (next !== undefined) {
    const nextTitleBytes = titleById.get(next);
    const nextWithoutTitles = grounded - titleBytes + cost(next, nextIndex);
    check(nextWithoutTitles <= inputLimit && nextWithoutTitles + titleBytes + nextTitleBytes > inputLimit,
      'Invalid titled packing displacement: titles must push the next passage over budget: ' + label);
  }
}

export function loadAlternativePacks(study, lexical, rankings) {
  return validateAlternativePacks(study, lexical, rankings, readJson(workDir + '/' + semanticName + '-packs.json'));
}

export function validateAlternativePacks(study, lexical, rankings, exportData) {
  check(exportData?.schema === 2 && exportData.fixture === study.name && exportData.fixtureSha256 === study.sha256 &&
    Array.isArray(exportData.rows) && exportData.rows.length === 2 * study.queries.length &&
    Array.isArray(exportData.hybrid) && exportData.hybrid.length === study.queries.length,
  'Wrong alternative pack export identity or count');
  check(/^[a-f0-9]{64}$/.test(exportData.sourceSha256) && exportData.sourceSha256 === lexical.evidence.sourceSha256,
    'Alternative packs production source does not match lexical export; rerun the gated JVM export');
  const packs = new Map(study.queries.map(query => [query.id, {}]));
  for (const { configuration, id, pack } of exportData.rows) {
    const entry = packs.get(id);
    check(entry && ['use-qa', 'use-qa-calibrated'].includes(configuration) && !Object.hasOwn(entry, configuration),
      'Unknown or duplicate alternative pack row');
    const expected = rankings.get(id)[configuration].slice(0, limits.fetchedPassages).map(hit => hit.id);
    validatePack(pack, expected, lexical.textById, lexical.evidence.budgetProfile, configuration + '/' + id);
    entry[configuration] = pack;
  }
  const sqliteIds = new Map(lexical.evidence.passages.map(row => [row.id, row.sqliteId]));
  let differential = 0;
  const hybrid = new Map();
  for (const row of exportData.hybrid) {
    const label = 'hybrid/' + row.id;
    const lexicalRow = lexical.rows.get(row.id);
    check(row.configuration === 'hybrid' && lexicalRow && !hybrid.has(row.id), 'Unknown or duplicate hybrid row');
    const { ranked, retrieval, pack } = row;
    check(Array.isArray(ranked) && ranked.length <= limits.fetchedPassages && ranked.every(({ id, score }, i) =>
      sqliteIds.has(id) && Number.isFinite(score) && score > 0 && (i === 0 || ranked[i - 1].score > score ||
        (ranked[i - 1].score === score && sqliteIds.get(ranked[i - 1].id) < sqliteIds.get(id)))),
    'Invalid or misordered hybrid ranking: ' + label);
    // Fusion never relabels or hides the lexical leg's status.
    check(retrieval?.requestedMode === 'HYBRID' && retrieval.executedMode === 'HYBRID' &&
      retrieval.semanticStatus === 'COMPLETED' && retrieval.reason === lexicalRow.retrieval.reason &&
      retrieval.status === lexicalRow.retrieval.status && retrieval.queryTermsTruncated === lexicalRow.retrieval.queryTermsTruncated,
    'Hybrid mode or status mismatch: ' + label);
    validatePack(pack, ranked.map(hit => hit.id), lexical.textById, lexical.evidence.budgetProfile, label);
    deepStrictEqual(pack.offeredIds, ranked.map(hit => hit.id), 'Hybrid packer must see the hybrid results: ' + label);
    // Differential check: when the lexical leg returned all of its candidates (fewer than eight, no text cap),
    // the shared Kotlin fusion must equal this script's declared rule exactly.
    if (lexicalRow.ranked.length < limits.fetchedPassages && lexicalRow.retrieval.reason !== 'TEXT_BUDGET') {
      const expected = fuse(lexicalRow.ranked, rankings.get(row.id)['use-qa']).slice(0, limits.fetchedPassages);
      check(expected.length === ranked.length && expected.every((hit, i) => hit.id === ranked[i].id &&
        Math.abs(hit.score - ranked[i].score) <= 1e-12), 'Shared fusion differs from the declared rule: ' + label);
      differential++;
    }
    hybrid.set(row.id, row);
  }
  return { packs, hybrid, differential };
}
