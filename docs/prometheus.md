# Replay a Prometheus export

BurnReplay reads two files offline. Each file holds a single series of **counts per completed minute** for the same service and traffic population. The denominator includes failed requests. Decide what counts as a failure before querying.

## Export one day

In this example, the checkout service exposes a request counter by HTTP status. A 5xx response counts as a failure. Adjust the names, labels, service scope and date to match your deployment.

```sh
prom=http://localhost:9090
export_counts() {
  curl -fsSG "$prom/api/v1/query_range" \
    --data-urlencode "query=$1" \
    --data-urlencode 'start=2026-01-12T00:01:00Z' \
    --data-urlencode 'end=2026-01-13T00:00:00Z' \
    --data-urlencode 'step=60' -o "$2"
}

export_counts 'round(sum(increase(http_requests_total{job="checkout"}[1m])))' total.json
export_counts 'round(sum(increase(http_requests_total{job="checkout",status=~"5.."}[1m])))' failed.json

burnreplay replay --requests total.json --errors failed.json --config policy.json --out results
```

Use a policy file for the same dates. If the longest rule looks back six hours, include six extra hours before the period of interest for warm-up.

The [range query API](https://prometheus.io/docs/prometheus/latest/querying/api/#range-queries) includes both endpoints. To replay midnight to midnight, start at 00:01 and end at 00:00 the next day. The first returned value belongs to the minute beginning at 00:00. A complete day has 1,440 pairs.

## Check the inputs

- Use the same one-minute step and UTC minute boundaries for both exports. BurnReplay cannot infer the query step from the result alone.
- Apply [`increase`](https://prometheus.io/docs/prometheus/latest/querying/functions/#increase) to each counter before summing so resets are handled per series. It extrapolates from scrapes. Rounding after aggregation yields approximate counts and can affect decisions near the threshold. A short scrape interval such as 15 seconds helps provide enough samples. Prefer exact request counts when available.
- Pass counts, never raw cumulative counters or per-second rates. The files do not record the PromQL expression, so a plausible integer alone cannot establish its meaning.
- Expose zero-valued error counters even before the first failure. A missing series can also mean a scrape problem. If both files omit the same minute, it stays missing. If only one file omits it, replay stops. Gaps at either edge are invisible without knowing the intended range.
- Each file needs one successful [matrix result](https://prometheus.io/docs/prometheus/latest/querying/api/#range-vectors). The importer rejects warnings, native histograms, duplicate or unordered times, fractional counts, non-finite values and more errors than requests. Sample pairs contain Unix seconds and a quoted number such as `[1768176060, "800"]`.
- Keep each file within 32 MiB and 525,600 samples. A minute can hold up to 1,000,000,000 requests. Prometheus may impose a lower query limit. If you split the export, account for warm-up at each boundary.
