#!/usr/bin/env python3
"""Record resident memory for processes in the document worker container, in KiB."""
import subprocess
import sys
import time

worker = sys.argv[1]
while True:
    sample = subprocess.run(
        ["docker", "top", worker, "-eo", "pid,rss"],
        capture_output=True, text=True, check=False,
    )
    if sample.returncode != 0:
        break
    rows = sample.stdout.splitlines()[1:]
    print(sum(int(row.split()[-1]) for row in rows if row.strip()), flush=True)
    time.sleep(0.5)
