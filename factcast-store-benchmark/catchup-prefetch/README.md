# Catchup prefetch

[FetchingQueryBenchmark](FetchingQueryBenchmark.java) compares synchronous and asynchronous
PostgreSQL catchup scans with different amounts of row processing.

## Run

Use Java 21, Python 3.12+, Git, `mvn-lite` and Docker. Point the runner at a local FactCast
checkout where `PreFetchingQuery` preserves the configured fetch size. An older implementation
that halves it internally would halve both async cases again.

From the factcast-benchmarks root, run the following command with your FactCast checkout path.

```sh
python3 -B factcast-store-benchmark/catchup-prefetch/run.py /path/to/factcast
```

The runner copies the local working tree, including uncommitted changes and non-ignored untracked
files, into a temporary directory under `/tmp/agents`. It adds the benchmark to the copy and runs
the FactCast store test build there. It prints the results before removing the copy.
Set `pg_url` to a PostgreSQL JDBC URL for a dedicated test database to use it instead of Docker.
The benchmark uses a session-local temporary table.

## Method

Each scan reads ordered JSONB facts using `PgConstants.PROJECTION_FACT` and `PgFactExtractor`.
The timer covers `executeAndProcess`, including query startup, page transfers, mapping and the last row.
Setup and commit are outside the timer. Each scan verifies the count, serial order and fact IDs.
Three warmup rounds precede nine measured rounds with rotating execution order.
`speedup` divides the sync median by the async median. `wins` counts rounds where async finished sooner.

| Runner option | Default | Meaning |
| --- | --- | --- |
| `--rows` | `10000` | Rows in one query |
| `--payload-bytes` | `8192` | ASCII bytes inside the JSON payload's data field |
| `--pages` | `50,500` | Configured page sizes |
| `--work-micros` | `0,2,5,10,50` | Extra busy-wait time per mapped row in microseconds |

The `async` line compares both implementations at the same JDBC fetch size. The benchmark also
runs `asyncHalfJdbc` with half the configured page size (minimum one) to reproduce the previous
behavior. Both lines share the same full-size sync baseline. Compare their `asyncMs` values
to see the effect of removing the adjustment.

With `factcast.store.catchup-async-fetch` enabled, the producer copies each full page into a
`CachedRowSet`. It can fill another page while one is queued and one is being processed.
Allow for the extra heap usage when choosing a page size, especially for concurrent catchups.

## When should it help?

For many equal pages, sync spends roughly `fetch + process` per page. With perfect overlap, async
approaches `max(fetch, process)` after the first page. That gives an ideal 2× speedup when both stages
take equally long and costs stay unchanged. A 10:1 imbalance leaves only 1.1×. In practice copying
and queue handoffs must cost less than the time saved by overlapping work.

The benchmark models steady work on the consuming thread. It excludes the full subscription pipeline,
client backpressure, competing subscriptions and held-cursor setup. Compare against a tuned sync page
size before enabling async. Repeat on the intended database path with representative row sizes and work.

## Example measurements

On a Core i9-13900H with local PostgreSQL 15.12 in Docker, pgJDBC 42.7.15 and Java 21.0.5,
the same 100,000-row query gave opposite results depending on consumer work. To reproduce the
workloads, add `--rows 100000 --pages 50 --payload-bytes 512 --work-micros 0,10` to the command above.

| Work per row | Sync (50 rows) | Previous async (25 rows) | Full-size async (50 rows) | Full-size async wins vs sync |
| --- | ---: | ---: | ---: | ---: |
| Mapping only | 366 ms | 818 ms | 595 ms | 0/9 |
| 10 µs after mapping | 1,789 ms | 1,093 ms | 1,089 ms | 9/9 |

With mapping alone, full-size pages cut async elapsed time by 27%, though sync still finished
first. With 10 µs of extra work per row, both async variants took about 39% less time than sync.

The 10,000-row run with `--payload-bytes 512` shows how the crossover shifts with page size. Each cell gives the
ratio of sync to async median time at the same configured size. Values above 1 favor async.

| Page size | Mapping only | +2 µs | +5 µs | +10 µs | +50 µs |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 50 | 0.72× | 0.86× | 1.48× | 1.65× | 1.18× |
| 500 | 0.79× | 1.31× | 1.39× | 1.27× | 1.08× |

At +5 µs with a configured page size of 50, full-size pages reduced the async median from
100 to 79 ms. At 500, the two async medians were close (59 and 60 ms).

For the larger 8,192-byte payload, the 100,000-row run with
`--rows 100000 --pages 500 --work-micros 0,10` gave these medians.

| Work per row | Sync (500 rows) | Previous async (250 rows) | Full-size async (500 rows) | Full-size async wins vs sync |
| --- | ---: | ---: | ---: | ---: |
| Mapping only | 1,570 ms | 1,688 ms | 1,643 ms | 1/9 |
| 10 µs after mapping | 2,696 ms | 1,732 ms | 1,691 ms | 9/9 |
