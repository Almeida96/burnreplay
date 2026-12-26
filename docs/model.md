# Replay model

A replay answers two questions about a single request population. When would each policy have been firing? Which of those episodes overlap the supplied incident labels?

## Input contract

Use a UTF-8 CSV with three columns in this order. Each row describes a minute that **starts** at the timestamp. The total includes errors.

```csv
timestamp,requests,errors
2026-04-15T10:00:00Z,1000,0
2026-04-15T10:01:00Z,820,32
2026-04-15T10:03:00Z,0,0
```

The example has a missing minute at 10:02 and a measured idle minute at 10:03. Keep them distinct. A missing minute invalidates every window containing it. An idle minute contributes a count of zero to the window.

- Use whole counts from 0 to 1,000,000,000 per minute. Errors cannot exceed the total.
- Use ISO 8601 timestamps with a UTC offset, aligned to minutes. Rows must increase strictly after conversion to UTC. Keep the fields unquoted. For a Prometheus export, use the [paired JSON input](prometheus.md) instead.
- Each file covers one service. Combine counts from the same population before running the tool. Changing sampling or failure definitions during the replay can change the outcome.

## Clock and windows

A bucket from 10:00 to 10:01 first affects the decision at 10:01. The replay holds that decision until 10:02. With N consecutive input minutes there are N one-minute decisions. The report's start is the first bucket close. Its exclusive end is one minute after the last close. No future observations enter a decision.

For an SLO of 99.9%, the allowed error fraction is 0.001. A window with 180 failed requests out of 30,000 has a burn rate of 6×.

```text
allowed fraction = (100 - sloPercent) / 100
burn rate        = sum(errors) / sum(requests) / allowed fraction
```

The engine sums requests across the window before dividing. It compares counts against the exact decimal threshold by cross multiplication. The displayed burn rates use floating point. The overall rate in the header covers observed traffic only.

Use [policy.json](../examples/policy.json) as a starting point. The baseline and candidate may each have 1–12 rules with unique IDs.

| Field | Meaning |
| --- | --- |
| `sloPercent` | Common request success target, strictly between 0 and 100. |
| `shortMinutes`, `longMinutes` | Positive lookbacks ending at the same decision time. Short must be smaller. Long is at most 10,080 minutes. |
| `threshold` | Positive burn multiple up to 1,000,000. Equality qualifies. The SLO and threshold allow up to four decimal places. |
| `minRequests` | Minimum request count in each window. The nested short window is the limiting one. |
| `holdMinutes` | Consecutive qualifying evaluations needed to fire, from 1 to 10,080. A hold of 1 fires on the first qualifying minute. |

Both windows must reach the threshold. Missing coverage, warmup or insufficient traffic make a rule unknown and clear its streak. A below-threshold minute also clears its streak. A policy fires whenever **any** rule fires. If none fire and at least one is unknown, the policy is unknown. Include at least the longest lookback plus the longest hold before the first incident to give both policies time to settle.

Adjacent firing minutes merge into one page, including handoffs between rules. Evidence identifies all firing rules at the opening minute. `CLEARED` means the policy became quiet. `DATA_GAP` means it became unknown, which includes low traffic. `END_OF_INPUT` means the page was still active at the final decision. No recovery is inferred.

## Incident matching

Each optional incident has a unique ID and a half-open UTC interval within the decision range. An alert starting exactly at the end of an incident does not count. A page already open when an incident starts counts with zero delay. One page may overlap several labels and an incident may overlap several pages. Only the first overlap sets delay.

A known overlap gives `DETECTED`. Without an overlap, any unknown decision during the incident gives `UNKNOWN`. Otherwise the result is `MISSED`. For a miss, inspect the highest value reached by the weaker of the two windows and the longest threshold streak ending inside the incident. A streak may start before the label. A detected incident only establishes a time overlap. It cannot prove what caused the page.

The comparison reports gained and lost detections, faster and slower responses, unchanged outcomes and inconclusive pairs. Both policies missing the same incident counts as unchanged. An unlabeled run leaves incident scores and unmatched counts null. An unmatched alert may correspond to a real event omitted from the labels.

## Limits

The simulation has one-minute resolution. It omits notification routing, silences, retries, grouping by label sets and delivery latency. A modeled page is a continuous firing episode. Actual notification counts can differ.

The engine builds prefix counts once per series. Evaluating R rules over N minutes takes O(N × R) time. Incident matching uses a binary search on disjoint episodes. Only fully observed misses need an additional scan of the incident and its hold history.

The replay accepts up to 525,600 elapsed input minutes, including gaps, 2,000 labels and 2,102,400 minutes of combined label duration. Each policy supports 10,000 alert episodes, fewer than 25,000 unknown intervals and 50,000 alert-label overlaps. The CSV limit is 48 MiB, configuration 2 MiB and JSON output 64 MiB. Split larger histories with enough overlapping input to warm up each part.
