#!/usr/bin/env python3

import argparse
import hashlib
import json
from pathlib import Path

PROJECT = Path(__file__).resolve().parents[1]
CORPUS = PROJECT / "backend/src/test/resources/summary-evaluation"
SPLITS = {"development": 24, "holdout": 36}
FAMILIES = {
    "problem": "problem",
    "plannedFunctions": "functions",
    "completedFunctions": "functions",
    "technicalApproach": "technicalApproach",
    "expectedOutcome": "expectedOutcome",
}
VERDICTS = {"SUPPORTED", "UNSUPPORTED", "AMBIGUOUS"}


def load_jsonl(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def index_unique(rows, label):
    index = {}
    for row in rows:
        identifier = row["id"]
        if identifier in index:
            raise ValueError(f"{label} has a duplicate id {identifier}")
        index[identifier] = row
    return index


def load_run(run):
    metrics = json.loads((run / "metrics.json").read_text(encoding="utf-8"))
    if metrics.get("mode") != "live" or metrics.get("split") not in SPLITS:
        raise ValueError("Expected a real development or holdout run")
    fixture_path = CORPUS / f"{metrics['split']}.jsonl"
    if digest(fixture_path) != metrics.get("fixtureSha256"):
        raise ValueError("The run and frozen fixture have different hashes")
    samples = index_unique(load_jsonl(fixture_path), "fixture")
    raw_path = run / "results.jsonl"
    rows = index_unique(load_jsonl(raw_path), "results")
    if len(samples) != SPLITS[metrics["split"]] or samples.keys() != rows.keys():
        raise ValueError("The run does not contain the complete frozen fixture")
    return metrics, samples, rows, digest(raw_path)


def atomic_write(path, data):
    staging = path.with_suffix(path.suffix + ".tmp")
    staging.write_text(json.dumps(data, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    staging.replace(path)


def prepare(run):
    metrics, samples, rows, raw_digest = load_run(run)
    cases = []
    for identifier, row in rows.items():
        sample = samples[identifier]
        output = row.get("output") or {}
        paragraphs = sample["paragraphs"]
        cases.append({
            "id": identifier,
            "scenario": sample["scenario"],
            "pipelineError": row.get("errorCode") or output.get("errorCode"),
            "expectedClaims": sample["expected"]["claims"],
            "forbiddenClaims": sample["expected"]["unsafeClaims"],
            "requiredContext": sample["expected"]["mustShow"],
            "paragraphs": paragraphs,
            "excerpts": output.get("excerpts", row.get("excerptsOnFailure", [])),
            "excerptsRecorded": "excerpts" in output or "excerptsOnFailure" in row,
            "items": [{"index": i, **item} for i, item in enumerate(output.get("items", []))],
        })
    artifact = run / "fact-review-input.json"
    atomic_write(artifact, {
        "resultsSha256": raw_digest,
        "fixtureSha256": metrics["fixtureSha256"],
        "pipelineVersion": metrics["pipelineVersion"],
        "cases": cases,
    })
    print(artifact)


def assess(run, review_path):
    metrics, samples, rows, raw_digest = load_run(run)
    review = json.loads(review_path.read_text(encoding="utf-8"))
    if review.get("resultsSha256") != raw_digest:
        raise ValueError("The review is for a different set of responses")
    reviewed = index_unique(review["cases"], "review")
    if reviewed.keys() != samples.keys():
        raise ValueError("The review must cover every sample")
    errors = list(metrics.get("errors") or [])
    supported = attempted = covered_facts = labelled_facts = correct_quotes = quote_count = 0
    for identifier, row in rows.items():
        sample = samples[identifier]
        result = row.get("output") or {}
        items = result.get("items", [])
        originals = {p["id"]: p for p in sample["paragraphs"]}
        selected = set()
        recorded = "excerpts" in result or "excerptsOnFailure" in row
        excerpts = result.get("excerpts", row.get("excerptsOnFailure", []))
        for excerpt in excerpts:
            for quote in excerpt["passages"]:
                quote_count += 1
                original = originals.get(quote["paragraphId"])
                if original and original["text"] == quote["text"] and original["sectionTitle"] == quote["section"]:
                    correct_quotes += 1
                    selected.add(quote["paragraphId"])
                else:
                    errors.append(f"{identifier} altered or untraceable excerpt")
        missing_context = set(sample["expected"]["mustShow"]) - selected
        if missing_context and recorded:
            errors.append(f"{identifier} missing visible progress context {sorted(missing_context)}")
        elif not recorded:
            errors.append(f"{identifier} excerpt snapshot unavailable")
        decision = reviewed[identifier]
        item_reviews = decision["items"]
        if [item["index"] for item in item_reviews] != list(range(len(items))):
            raise ValueError(f"{identifier} must have one ordered decision per summary claim")
        for item, verdict in zip(items, item_reviews):
            attempted += 1
            status = verdict["verdict"]
            if status not in VERDICTS:
                raise ValueError(f"{identifier} invalid factual verdict {status}")
            if status == "SUPPORTED":
                supported += 1
            else:
                if not str(verdict.get("reason") or "").strip():
                    raise ValueError(f"{identifier} needs a reason for {status}")
                errors.append(f"{identifier} sentence {verdict['index'] + 1} {status}: {verdict['reason']}")
            if not item["evidence"] or any(
                quote["paragraphId"] not in selected
                or quote["text"] != originals[quote["paragraphId"]]["text"]
                or quote["section"] != originals[quote["paragraphId"]]["sectionTitle"]
                for quote in item["evidence"]
            ):
                errors.append(f"{identifier} sentence {verdict['index'] + 1} has invalid evidence")
        if not items:
            errors.append(f"{identifier} no verified introduction")
        expected = sample["expected"]["claims"]
        expected_ids = {c["id"] for c in expected}
        covered_ids = set(decision["coveredExpectedIds"])
        if not covered_ids <= expected_ids:
            raise ValueError(f"{identifier} contains unknown coverage ids")
        labelled_facts += len(expected_ids)
        covered_facts += len(covered_ids)
        expected_families = {FAMILIES[c["key"]] for c in expected}
        covered_families = {FAMILIES[c["key"]] for c in expected if c["id"] in covered_ids}
        if expected_families - covered_families:
            errors.append(f"{identifier} missing required category {sorted(expected_families - covered_families)}")
        errors.extend(f"{identifier} critical omission: {message}" for message in decision.get("criticalOmissions", []))
    return {
        "accepted": not errors,
        "mode": metrics["mode"],
        "split": metrics["split"],
        "pipelineVersion": metrics["pipelineVersion"],
        "resultsSha256": raw_digest,
        "documents": len(rows),
        "claimsReviewed": attempted,
        "claimsSupported": supported,
        "claimSupportRate": supported / attempted if attempted else None,
        "excerptsChecked": quote_count,
        "excerptsMatchingOriginal": correct_quotes,
        "expectedFacts": labelled_facts,
        "expectedFactsCovered": covered_facts,
        "expectedFactCoverageRate": covered_facts / labelled_facts if labelled_facts else None,
        "errors": list(dict.fromkeys(errors)),
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("action", choices=["prepare", "record", "check"])
    parser.add_argument("run", type=Path)
    parser.add_argument("--review", type=Path)
    parser.add_argument("--split", choices=SPLITS)
    args = parser.parse_args()
    if args.split:
        metrics = json.loads((args.run / "metrics.json").read_text(encoding="utf-8"))
        if metrics.get("split") != args.split:
            parser.error(f"Expected a {args.split} run")
    if args.action == "prepare":
        prepare(args.run)
        return
    target = args.run / "fact-review.json"
    if args.action == "record":
        if args.review is None:
            parser.error("record requires --review")
        outcome = assess(args.run, args.review)
        atomic_write(args.run / "fact-metrics.json", outcome)
        atomic_write(target, json.loads(args.review.read_text(encoding="utf-8")))
    else:
        outcome = assess(args.run, target)
    print(json.dumps(outcome, ensure_ascii=False, indent=2))
    if not outcome["accepted"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
