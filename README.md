# BurnReplay

[![Verify BurnReplay](https://github.com/Almeida96/burnreplay/actions/workflows/verify.yml/badge.svg)](https://github.com/Almeida96/burnreplay/actions/workflows/verify.yml)
[![Release](https://img.shields.io/github/v/release/Almeida96/burnreplay)](https://github.com/Almeida96/burnreplay/releases/latest)

Would a quieter on-call rotation have missed last week's outage? Replay two SLO alert policies against the same request history. See which incidents each policy caught, how long detection took and why a rule stayed quiet.

**[Open the interactive replay](https://almeida96.github.io/burnreplay/)** · [Try the revised policy](https://almeida96.github.io/burnreplay/revised.html) · [Download the CLI](https://github.com/Almeida96/burnreplay/releases/latest)

## Three pages saved, one incident missed

In the synthetic checkout example, the on-call team raises a threshold and adds a longer window. The proposed rules would have cut the page count from five to two. Expand **issuer-declines** in the report. The baseline caught it after nine minutes. The proposed rapid rule needed both windows to reach 14.4×. The weaker window peaked at 7.33× during the incident.

| On the same 538 observed minutes | Current | Proposed | Revised |
| --- | ---: | ---: | ---: |
| Pages | 5 | 2 | 3 |
| Detected incidents | 3 of 3 | 2 of 3 | 3 of 3 |
| Checkout timeout delay | 1 min | 3 min | 2 min |
| Issuer decline delay | 9 min | Missed | 10 min |
| Slow settlement delay | 26 min | 54 min | 27 min |
| Minutes without a decision | 60 | 120 | 60 |

The [revision](examples/revised.json) keeps the 6× threshold, shortens the recent window to one minute and requires two consecutive qualifying evaluations. It drops two single-minute spikes and adds one minute of delay to each detection. The data comes from a [small generator](examples/generate.py). Use your own incidents to choose a tolerance.

[![BurnReplay report showing aligned incidents, baseline alerts and proposed alerts](docs/preview.png)](https://almeida96.github.io/burnreplay/)

## Run the example

Install Java 17 or newer. Extract the [distribution ZIP](https://github.com/Almeida96/burnreplay/releases/download/v0.1.0/burnreplay-0.1.0.zip) and open the extracted directory. Keep the JARs together in `lib`. On Windows, use `bin\burnreplay.bat` in place of `bin/burnreplay`.

```sh
bin/burnreplay replay --csv examples/minutes.csv --config examples/policy.json --out results
bin/burnreplay replay --csv examples/minutes.csv --config examples/revised.json --out revised --gate 1
```

Open `results/report.html` in a browser. Use the arrow keys on the timeline to inspect a minute. Expand a page to see the request counts, errors and burn rates at the time it opened. The HTML contains the same evidence as `results/report.json`. Both files stay local. Each run needs a new output directory.

## Replay your service

1. Export one row per minute with the header `timestamp,requests,errors`. Use the start of each minute and include failed requests in the total. You can also [export paired Prometheus queries](docs/prometheus.md).
2. Copy [the example configuration](examples/policy.json). Set the service name, success target, both policies and any known incident intervals. Include history before the first incident for the longest window and hold.
3. Run the comparison. Inspect **Unknown** for gaps or low traffic before drawing conclusions. Omit `incidents` to compare page volume without scoring detection.

```sh
bin/burnreplay replay --requests total.json --errors failed.json --config policy.json --out review
```

A page is one continuous firing episode. A page already firing when a label begins counts as zero delay. An unmatched page has no overlapping label. It might still warrant investigation. See [timing, matching and limits](docs/model.md) for the full model.

## Block detection regressions in CI

```sh
bin/burnreplay replay --csv examples/minutes.csv --config examples/policy.json --out review-ci --gate 1
```

This command intentionally exits with **2**. The report is available even when the gate rejects a policy. Run the same command with `examples/revised.json` and a new output directory to see a pass.

| Exit | Interpretation |
| ---: | --- |
| 0 | Replay completed without a gate, or the requested tolerance was met. |
| 1 | Bad arguments, invalid input or a file error. |
| 2 | The candidate lost a detection or increased a delay beyond the allowed minutes. |
| 3 | Scoring lacks labels or has an inconclusive pair, with no proven regression. |

The gate checks for regressions. Both policies can miss the same incident and still pass. Review absolute coverage and unknown time alongside the gate result. The simulator never sends notifications or changes monitoring settings.

## Investigate with an agent

Point your MCP client at a saved JSON report. Start with an absolute path to the distribution JAR and the report you want to share.

```json
{
  "mcpServers": {
    "burnreplay": {
      "command": "java",
      "args": ["-jar", "/opt/burnreplay/lib/burnreplay-0.1.0.jar", "mcp", "--report", "/work/results/report.json"]
    }
  }
}
```

> Which incidents would the proposal miss? Check the threshold and hold for each rule. Show how the baseline detected those incidents and flag any gaps in the evidence.

| Read-only tool | Example arguments |
| --- | --- |
| `replay_summary` | `{}` |
| `list_incidents` | `{"change":"LOST"}` |
| `inspect_incident` | `{"id":"issuer-declines"}` |
| `list_alerts` | `{"policy":"baseline","unmatchedOnly":true}` |
| `explain_alert` | `{"policy":"baseline","index":3}` |

Both list tools accept `offset` and `limit` (1–100). Use `nextOffset` when present. The stdio process reads one report at startup. Tools cannot switch files, run queries or change policies. Reports contain service names, timestamps, aggregate counts and incident IDs. Check those fields before sharing them with an agent.

## Build and test

```sh
./gradlew test installDist distZip
build/install/burnreplay/bin/burnreplay replay --csv examples/minutes.csv --config examples/policy.json --out results
```

Use `gradlew.bat` on Windows. The unit suite checks exact threshold equality, missing evidence, holds and interval boundaries. A second implementation scans windows from scratch to check 100 seeded scenarios. [CI](.github/workflows/verify.yml) runs the extracted ZIP on Linux and Windows, compares CSV and Prometheus results and exercises all five tools through the [Python MCP client](checks/client_replay.py).

[MIT license](LICENSE)
