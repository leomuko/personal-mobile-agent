import { mkdirSync, writeFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { calibrateCutoff } from '../semantic-quality.mjs';
import { check, allowFixture, checkRecordedReproduction, fixtureNames, loadRecordedQuality, loadRetained,
  loadStudyFixture, semanticName, workDir } from './fixtures.mjs';
import { loadAlternativePacks, loadLexical, prepare, writeDensePlan } from './exports.mjs';
import { candidateRankings, configurations, fusionK, limits, reportConfiguration, scoreQuery,
  unavailableConfigurations } from './scoring.mjs';

const pending = { status: 'PENDING_EXPORT', reason: 'Run the gated JVM export' };
const usage = 'Usage: node scripts/retrieval_bakeoff/run.mjs <prepare|score|retained-only> [allowed fixtures]';

function semanticResults(study) {
  const { vectors, identity } = loadRetained(study);
  const calibration = calibrateCutoff(study.semantic, vectors);
  const vectorBytes = (identity.passages + identity.queries) * identity.dimensions * 4;
  check(identity.passages + identity.queries <= limits.vectorBatch && vectorBytes <= limits.vectorBatchBytes,
    'Vector batch cap exceeded');
  const rankings = new Map(study.queries.map(query => [query.id,
    candidateRankings(study, vectors, query, calibration.cutoff)]));
  return { identity, calibration, rankings, vectorWork: { passageComparisonsPerQuery: identity.passages,
    float32VectorBytes: vectorBytes, rerankingCandidates: 0 } };
}

/** Same production ranking, packed with opt-in source titles (source-titles-v1); not adopted. */
function titledReport(study, lexical) {
  const rows = lexical.evidence.queries;
  const config = reportConfiguration(study, study.queries.map(query => {
    const { ranked, titledPack, retrieval } = lexical.rows.get(query.id);
    return scoreQuery(query, ranked, titledPack, retrieval);
  }));
  return { ...config, cutoff: null, titleVersion: 'source-titles-v1',
    titles: { shown: rows.reduce((sum, row) => sum + row.titledPack.shownTitles, 0),
      maxTitleUtf8Bytes: Math.max(...rows.map(row => row.titledPack.titleUtf8Bytes)),
      maxInputBoundIncrease: Math.max(...rows.map(row => row.titledPack.inputBound - row.pack.inputBound)),
      queriesWithFewerPacked: rows.filter(row => row.titledPack.packedIds.length < row.pack.packedIds.length).length } };
}

function lexicalReport(study, lexical) {
  const config = reportConfiguration(study, study.queries.map(query => {
    const { ranked, pack, retrieval } = lexical.rows.get(query.id);
    return scoreQuery(query, ranked, pack, retrieval);
  }));
  const max = field => Math.max(...lexical.evidence.queries.map(row => row.retrieval[field]));
  return {
    ...config, cutoff: null, cutoffNote: 'No calibrated lexical cutoff exists; cutoff-free only',
    budgetProfile: lexical.evidence.budgetProfile,
    segmentationDifferences: lexical.evidence.segmentationDifferences,
    work: {
      maxPostingRows: max('scannedMatches'), maxKeywordCandidatesUpperBound: max('keywordCandidatesUpperBound'),
      maxFetchedPassages: max('fetchedPassages'), maxFetchedTextUtf8Bytes: max('textUtf8Bytes'),
      peakOpenCursors: lexical.evidence.peakOpenCursors,
      queryLimitQueries: lexical.evidence.queries.filter(row => row.retrieval.reason === 'QUERY_LIMIT').length,
    },
  };
}

/**
 * Scored rows for one retained-vector configuration. Hybrid uses only the shared fusion's own ranking, pack and
 * retrieval status (the lexical leg's status, QUERY_LIMIT included, is never removed); dense configurations use
 * their own rankings and packs.
 */
export function semanticRows(study, configuration, rankings, alternatives) {
  return study.queries.map(query => {
    if (configuration === 'hybrid') {
      const { ranked, pack, retrieval } = alternatives.hybrid.get(query.id);
      return scoreQuery(query, ranked, pack, retrieval);
    }
    return scoreQuery(query, rankings.get(query.id)[configuration], alternatives?.packs.get(query.id)[configuration]);
  });
}

function scoreSemantic(study, lexical) {
  const { identity, calibration, rankings, vectorWork } = semanticResults(study);
  const alternatives = lexical ? loadAlternativePacks(study, lexical, rankings) : undefined;
  const results = Object.fromEntries(configurations.map(configuration => {
    if (configuration === 'hybrid' && !lexical) return [configuration, pending];
    const scored = semanticRows(study, configuration, rankings, alternatives);
    return [configuration, {
      ...reportConfiguration(study, scored),
      cutoff: configuration === 'use-qa-calibrated' ? calibration.cutoff : null,
      packingStatus: alternatives ? 'REPORTED' : 'PENDING_EXPORT',
      ...(configuration === 'hybrid' ? { differentialQueries: alternatives.differential } : {}),
    }];
  }));
  const reproduced = checkRecordedReproduction(loadRecordedQuality(), calibration,
    results['use-qa-calibrated'].byLanguage, study.semantic);
  return {
    identity, calibration, reproduced, vectorWork,
    configurations: { lexical: lexical ? lexicalReport(study, lexical) : pending,
      'lexical-titled': lexical ? titledReport(study, lexical) : pending, ...results },
  };
}

const format = value => value === null || value === undefined ? 'n/a' : value.toFixed(3);

/** One line per fixture, configuration and reported group; full detail stays in report.json. */
export function table(report) {
  const lines = ['| Fixture | Configuration | Group | n (ans/unans) | Recall@5 | nDCG@10 | All-required packed (single-turn) | ' +
    'Unanswerable with hits | Incomplete queries |', '| --- | --- | --- | --- | --- | --- | --- | --- | --- |'];
  for (const [fixture, { configurations: configs }] of Object.entries(report.fixtures)) {
    for (const [name, config] of Object.entries(configs)) {
      if (config.status !== 'REPORTED') {
        lines.push(`| ${fixture} | ${name} | - | - | ${config.status} | ${config.status} | ${config.status} | - | - |`);
        continue;
      }
      const groups = [...Object.entries(config.byLanguage).map(([language, row]) =>
        [language + (row.scope === 'diagnostic' ? ' diagnostic' : ' evaluation'), row]),
        ...Object.entries(config.otherSplits).map(([split, row]) => [split, row])];
      for (const [group, row] of groups) {
        const packing = row.allRequiredEvidencePacking;
        lines.push(`| ${fixture} | ${name} | ${group} | ${row.answerable}/${row.unanswerable} | ` +
          `${format(row.recallAt5)} | ${format(row.ndcgAt10)} | ` +
          `${packing ? `${packing.packed}/${packing.total}` : (config.packingStatus ?? 'n/a')} | ` +
          `${row.unanswerableWithHits.count}/${row.unanswerableWithHits.total} | ${config.incompleteQueries.length} |`);
      }
    }
  }
  return lines.join('\n');
}

export function main(argv) {
  const [action, ...names] = argv;
  check(['prepare', 'score', 'retained-only'].includes(action), usage);
  // Check every argument before opening any fixture, including for mixed valid/invalid input.
  names.forEach(allowFixture);
  check(new Set(names).size === names.length, 'Duplicate fixture argument');
  check(action !== 'retained-only' || names.length === 0,
    action + ' only accepts its fixed fixture scope');
  const selected = names.length ? names : fixtureNames;
  if (action === 'prepare') {
    for (const study of selected.map(loadStudyFixture)) {
      prepare(study);
      // Dense rankings only from the identity-checked retained vectors, for exactly matching inputs.
      if (study.name === semanticName) writeDensePlan(study, semanticResults(study).rankings);
    }
    return;
  }
  const retainedOnly = action === 'retained-only';
  const fixtures = Object.fromEntries(selected.map(name => {
    if (retainedOnly && name !== semanticName) {
      return [name, { configurations: { lexical: pending, 'lexical-titled': pending, ...unavailableConfigurations() } }];
    }
    const study = loadStudyFixture(name);
    const lexical = retainedOnly ? undefined : loadLexical(study);
    return [name, name === semanticName ? scoreSemantic(study, lexical) : {
      configurations: { lexical: lexicalReport(study, lexical), 'lexical-titled': titledReport(study, lexical),
        ...unavailableConfigurations() },
    }];
  }));
  const report = {
    schema: 1, scope: 'exposed-fixture development diagnostics; not qualification',
    packingScope: 'single-turn: the current question with empty history (no recent-turn or memory cost)',
    excluded: ['answer-quality-v2'],
    fusion: { method: 'equal-weight reciprocal rank fusion (shared PassageFusion)', k: fusionK,
      tieBreak: 'passage ID ascending', cutoff: null,
      lexicalInput: 'production lexical candidates (<= 50) with original status',
      vectorInput: 'cutoff-free USE-QA top 50, retained vectors' },
    limits, fixtures,
  };
  mkdirSync(workDir, { recursive: true });
  const file = workDir + '/' + (retainedOnly ? 'report-retained-only.json' : 'report.json');
  writeFileSync(file, JSON.stringify(report, null, 2) + '\n');
  console.log(table(report));
  console.log('\nFull report: ' + file);
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    main(process.argv.slice(2));
  } catch (error) {
    console.error('Retrieval bakeoff refused: ' + error.message);
    process.exitCode = 1;
  }
}
