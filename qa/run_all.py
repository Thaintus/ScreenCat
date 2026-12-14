"""Run all host-only regression tests; no TV or external media server required."""
from pathlib import Path
from subprocess import run
import sys

root = Path(__file__).resolve().parent
checks = [
    [sys.executable, str(root / 'playback' / 'run.py')],
    [sys.executable, str(root / 'relay' / 'run.py')],
    [sys.executable, str(root / 'service' / 'run.py')],
    [sys.executable, str(root / 'ui' / 'check.py'), '--integration'],
]
for command in checks:
    run(command, check=True)
print('All host regression checks passed')
