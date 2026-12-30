#!/usr/bin/env python3
"""Independently recompute browser percentiles and verify the recorded mock comparison."""
import csv
import json
import math
import sys
from pathlib import Path

root = Path(sys.argv[1])
rows = [json.loads(line) for line in (root / 'browser-results.jsonl').read_text().splitlines()]
metrics = json.loads((root / 'metrics.json').read_text())
measured = [row for row in rows if not row['warmup']]
errors = []
checks = []

def check(condition, message):
    checks.append(message)
    if not condition:
        errors.append(message)

check(len({(r['round'], r['sample'], r['delivery']) for r in measured}) == len(measured), 'No duplicate measured trials')
for sample in {r['sample'] for r in measured}:
    check(len({r['wordSha256'] for r in measured if r['sample'] == sample}) == 1, f'Identical Word bytes for sample {sample}')
for delivery in ['BULK', 'STAGED']:
    group = [r for r in measured if r['delivery'] == delivery]
    summary = metrics['groups'][delivery]
    check(len(group) == summary['trials'], delivery + ' sample count')
    for key in ['firstMs', 'allMs', 'summaryMs']:
        values = sorted(r['observed'][key] for r in group if r['observed'][key] is not None)
        for p, label in [(.5, 'p50Ms'), (.95, 'p95Ms')]:
            actual = values[math.ceil(p * len(values)) - 1] if values else None
            check(actual == summary['browser'][key][label], f'{delivery} {key} {label}')
    for field, label in [('model_calls', 'modelCalls'), ('prompt_tokens', 'promptTokens'), ('completion_tokens', 'completionTokens')]:
        check(sum(r['backend'][field] or 0 for r in group) == summary[label], delivery + ' ' + label)
    check(not any(r['cached'] for r in group), delivery + ' application cache misses')
    if metrics['metadata']['mode'] == 'mock':
        check(all(r['backend']['cache_usage_complete'] and r['backend']['cached_prompt_tokens'] == 0 for r in group), delivery + ' known provider cache misses')
        check(all(r['backend']['view']['status'] == 'SUCCEEDED' and r['observed']['summaryMs'] is not None for r in group), delivery + ' completion')
        check(all(r['quality']['exactQuotations'] == r['quality']['quotationCount'] and r['quality']['coveredEvidence'] == r['quality']['requiredEvidence'] and r['quality']['unsafePublished'] == 0 for r in group), delivery + ' source, position and coverage checks')
        if delivery == 'STAGED':
            check(all(r['observed']['firstCategories'] == ['项目问题'] and r['observed']['firstMs'] < r['backend']['all_persist_ms'] for r in group), 'First batch painted while remaining selection still incomplete (conservative relative-clock check)')

if metrics['metadata']['mode'] == 'mock':
    trace = [json.loads(line) for line in (root / 'model-exchanges.jsonl').read_text().splitlines()]
    offset = 0
    for i, row in enumerate(rows):
        count = row['backend']['model_calls']
        exchanges = trace[offset:offset + count]
        offset += count
        expected_stages = ['bulk', 'write', 'verify'] if row['delivery'] == 'BULK' else ['first', 'rest', 'write', 'verify']
        check([x['stage'] for x in exchanges] == expected_stages, f'Trial {i} stage order')
        check(sum(x['syntheticPromptTokens'] for x in exchanges) == row['backend']['prompt_tokens'], f'Trial {i} input usage')
        check(sum(x['syntheticCompletionTokens'] for x in exchanges) == row['backend']['completion_tokens'], f'Trial {i} output usage')
    check(offset == len(trace), 'No unaccounted model exchanges')

with (root / 'browser-observations.csv').open('w', newline='') as f:
    writer = csv.writer(f)
    writer.writerow(['round', 'sample', 'delivery', 'first_ms', 'all_ms', 'summary_ms', 'queue_ms', 'word_read_extract_ms', 'first_persist_ms', 'all_persist_ms', 'ready_ms', 'calls', 'input_tokens', 'output_tokens'])
    for r in measured:
        b, o = r['backend'], r['observed']
        writer.writerow([r['round'], r['sample'], r['delivery'], o['firstMs'], o['allMs'], o['summaryMs'], *[b[k] for k in ['queue_ms', 'extraction_ms', 'first_persist_ms', 'all_persist_ms', 'ready_ms', 'model_calls', 'prompt_tokens', 'completion_tokens']]])
result = {'mode': metrics['metadata']['mode'], 'measuredTrials': len(measured), 'checks': len(checks), 'errors': errors, 'passed': not errors}
(root / 'verification.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n')
print(json.dumps(result, ensure_ascii=False))
raise SystemExit(bool(errors))
