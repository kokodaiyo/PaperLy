#!/usr/bin/env python3
"""Record the worker process tree's peak resident-memory samples, in KiB."""
import subprocess
import sys
import time

worker = int(sys.argv[1])
while True:
    rows = subprocess.check_output(["ps", "-axo", "pid=,ppid=,rss="], text=True)
    processes = {int(pid): (int(parent), int(rss))
                 for pid, parent, rss in (row.split() for row in rows.splitlines())}
    if worker not in processes:
        break
    tree = {worker}
    while True:
        descendants = {pid for pid, (parent, _) in processes.items() if parent in tree}
        if descendants <= tree:
            break
        tree.update(descendants)
    print(sum(processes[pid][1] for pid in tree), flush=True)
    time.sleep(0.5)
