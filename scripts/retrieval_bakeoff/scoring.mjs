import { queryMetrics, ranked } from '../semantic-quality.mjs';
import { check } from './fixtures.mjs';

// Contract bounds (P2_SEMANTIC_SEARCH_CONTRACT.md "Runtime and Search") plus the production lexical bounds.
export const limits = Object.freeze({
  vectorBatch: 128, vectorBatchBytes: 2 * 1024 * 1024, vectorCandidates: 50, keywordCandidates: 50,
  mergedCandidates: 100, rerankingCandidates: 20, fetchedPassages: 8, fetchedBytes: 64 * 1024,
  packedPassages: 4, postingRows: 4096, queryTerms: 8, openCursors: 1,
});
// Fusion rule, fixed before any lexical export existed: equal-weight reciprocal rank fusion, k = 60,
// score = sum over input lists of 1 / (k + rank), rank 1-based; exact-score ties by passage ID ascending.
// Phase 2: 'hybrid' is the shared Kotlin PassageFusion inside the production retriever (lexical top-50 candidates
// plus cutoff-free USE-QA top 50). `fuse` is this rule in JavaScript, used as its differential reference.
export const fusionK = 60;
export const configurations = ['use-qa', 'use-qa-calibrated', 'hybrid'];
const compareId = (left, right) => left < right ? -1 : left > right ? 1 : 0;

export function denseRanking(study, vectors, query) {
  return ranked(study.semantic, vectors, query).slice(0, limits.vectorCandidates);
}

export function fuse(lexical, dense) {
  check(lexical.length <= limits.keywordCandidates && dense.length <= limits.vectorCandidates,
    'Fusion input exceeds candidate cap');
  const scores = new Map();
  for (const ranking of [lexical, dense]) {
    check(new Set(ranking.map(hit => hit.id)).size === ranking.length, 'Duplicate passage in a fusion input');
    for (const [index, { id }] of ranking.entries()) {
      scores.set(id, (scores.get(id) ?? 0) + 1 / (fusionK + index + 1));
    }
  }
  check(scores.size <= limits.mergedCandidates, 'Merged candidate cap exceeded');
  return [...scores].map(([id, score]) => ({ id, score }))
    .sort((left, right) => right.score - left.score || compareId(left.id, right.id));
}

export function candidateRankings(study, vectors, query, cutoff) {
  const dense = denseRanking(study, vectors, query);
  return { 'use-qa': dense, 'use-qa-calibrated': dense.filter(hit => hit.score >= cutoff) };
}

/** Exact-score ties among the first `depth` hits; the ranking's own tie rule already ordered them. */
export function tiesWithin(ranking, depth = 10) {
  const top = ranking.slice(0, depth);
  return top.slice(1).filter((hit, index) => hit.score === top[index].score).length;
}

/**
 * All-required-evidence packing: every required unit is among the passages the shared four-passage packer
 * actually placed. A relevant fifth hit, or one of two required units, is false. Null when nothing is required.
 */
export function packingCoverage(required, packed) {
  check(Array.isArray(packed) && packed.length <= limits.packedPassages, 'More than four packed passages');
  return required.length === 0 ? null : required.every(id => packed.includes(id));
}

export function scoreQuery(query, ranking, pack, retrieval) {
  const metrics = queryMetrics(query, ranking, -Infinity);
  const unanswerable = query.unanswerable ?? !metrics.answerable;
  const packed = pack?.packedIds;
  return {
    ...metrics, unanswerable, set: query.set, split: query.split, language: query.language,
    multiField: query.multiField, required: query.required, packed,
    unanswerableWithHits: unanswerable ? ranking.length > 0 : null,
    allRequiredPacked: packed === undefined ? null : packingCoverage(query.required, packed),
    missingAt5: query.required.filter(id => !metrics.top.slice(0, 5).includes(id)),
    missingFromPack: packed === undefined ? null : query.required.filter(id => !packed.includes(id)),
    candidateCount: ranking.length, tiesInTop10: tiesWithin(ranking),
    retrieval, pack,
  };
}

const mean = (items, value) => items.length === 0 ? null : items.reduce((sum, row) => sum + value(row), 0) / items.length;

export function summarize(rows) {
  const positives = rows.filter(row => row.answerable);
  const negatives = rows.filter(row => row.unanswerable);
  const covered = positives.filter(row => row.allRequiredPacked !== null);
  return {
    answerable: positives.length, unanswerable: negatives.length,
    recallAt5: mean(positives, row => row.recallAt5),
    ndcgAt10: mean(positives, row => row.ndcgAt10),
    allRequiredEvidencePacking: positives.length === 0 || covered.length !== positives.length ? null : {
      packed: covered.filter(row => row.allRequiredPacked).length, total: positives.length,
      coverage: mean(covered, row => Number(row.allRequiredPacked)),
    },
    unanswerableWithHits: { count: negatives.filter(row => row.unanswerableWithHits).length, total: negatives.length },
  };
}

function failureListing(rows) {
  return {
    missedAt5: rows.filter(row => row.answerable && row.missingAt5.length).map(row => row.id),
    notAllRequiredPacked: rows.filter(row => row.allRequiredPacked === false).map(row => row.id),
    unanswerableWithHits: rows.filter(row => row.unanswerableWithHits).map(row => row.id),
  };
}

export function reportConfiguration(study, rows) {
  const scored = rows.filter(row => row.split !== 'calibration');
  const sets = [...new Set(scored.map(row => row.set).filter(Boolean))].sort();
  return {
    status: 'REPORTED',
    byLanguage: Object.fromEntries(Object.entries(study.languages).map(([language, scope]) => [
      language, { scope, ...summarize(rows.filter(row => row.language === language && row.split === 'evaluation')) },
    ])),
    bySet: Object.fromEntries(sets.map(set => [set, summarize(scored.filter(row => row.set === set))])),
    otherSplits: Object.fromEntries(['tuning', 'diagnostic'].filter(split => rows.some(row => row.split === split))
      .map(split => [split, summarize(rows.filter(row => row.split === split))])),
    maxRankedCandidates: Math.max(0, ...rows.map(row => row.candidateCount)),
    queriesWithTiesInTop10: rows.filter(row => row.tiesInTop10 > 0).length,
    incompleteQueries: rows.filter(row => row.retrieval && row.retrieval.status !== 'COMPLETE')
      .map(row => ({ id: row.id, reason: row.retrieval.reason, queryTermsTruncated: row.retrieval.queryTermsTruncated })),
    multiFieldFailures: failureListing(scored.filter(row => row.multiField)),
    queries: rows,
  };
}

export function unavailableConfigurations() {
  return Object.fromEntries(configurations.map(name => [name, {
    status: 'UNAVAILABLE',
    reason: 'No retained vectors exist for this fixture; vectors are not generated, reused or substituted',
  }]));
}
