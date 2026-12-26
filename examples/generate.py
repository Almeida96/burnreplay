"""Regenerate the synthetic checkout log. No dependencies or network calls."""

from datetime import datetime, timedelta, timezone
from pathlib import Path

start = datetime(2026, 4, 15, 7, tzinfo=timezone.utc)
bursts = [
    # Start minute, duration, failed requests per minute.
    (70, 1, 210),
    (150, 5, 300),
    (240, 12, 20),
    (330, 55, 7),
    (460, 1, 190),
]

with Path(__file__).with_name("minutes.csv").open("w", encoding="utf-8", newline="") as output:
    output.write("timestamp,requests,errors\n")
    for i in range(540):
        if i in (405, 406):
            continue
        errors = sum(n for offset, duration, n in bursts if offset <= i < offset + duration)
        minute = start + timedelta(minutes=i)
        output.write(f"{minute:%Y-%m-%dT%H:%M:%SZ},1000,{errors}\n")
