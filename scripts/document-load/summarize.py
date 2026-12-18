#!/usr/bin/env python3
import csv
import json
import math
from statistics import mean
import sys
from pathlib import Path

samples, verification, resources, users, mode = sys.argv[1:]
users = int(users)
with Path(samples).open(newline="") as file:
    rows = list(csv.DictReader(file))
by_label = {phase: [row for row in rows if row["label"] == phase]
            for phase in ("prepare", "burst", "accept", "complete")}
errors = [(row["label"], row["responseMessage"]) for row in rows if row["success"] != "true"]
assert not errors, errors[:10]
assert all(len(group) == users for group in by_label.values()), {key: len(group) for key, group in by_label.items()}
result = json.loads(Path(verification).read_text())
for key in ("users", "jobs", "succeeded", "correct", "uniqueWords", "uniquePdfs"):
    assert result[key] == users, result
assert result["maxAttempts"] == (2 if mode == "faults" else 1), result

def p95(values):
    return sorted(values)[math.ceil(len(values) * 0.95) - 1]

def window(rows):
    starts = [int(row["timeStamp"]) for row in rows]
    return max(starts) - min(starts)

starts = {row["threadName"]: int(row["timeStamp"])
          for row in by_label["burst" if mode == "upload" else "accept"]}
end_to_end = [int(row["timeStamp"]) + int(row["elapsed"]) - starts[row["threadName"]]
              for row in by_label["complete"]]
accept_times = [int(row["elapsed"]) for row in by_label["accept"]]
result.update(
    run=Path(verification).parent.name,
    scenario=mode,
    burstWindowMs=window(by_label["burst"] if mode == "upload" else by_label["accept"]),
    acceptMeanMs=round(mean(accept_times), 2),
    acceptP95Ms=p95(accept_times),
    pollWaitP95Ms=p95([int(row["elapsed"]) for row in by_label["complete"]]),
    endToEndP95Ms=p95(end_to_end),
)
if mode == "upload":
    result["uploadP95Ms"] = p95([int(row["elapsed"]) for row in by_label["burst"]])
rss = Path(resources).read_text().splitlines()
if rss:
    result["workerRssPeakMiB"] = round(max(map(int, rss)) / 1024, 1)
print(json.dumps(result, ensure_ascii=False))
