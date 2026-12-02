# Capacity estimates

Theoretical numbers for the Track and Trace schema (see
[architecture.md](architecture.md), "Schema (increment 8)") at the volume
targets. Nothing here is measured. Every figure follows from the stated
assumptions, and the load tests at the end are what confirm or replace it.

Assumptions: the volume targets in architecture.md (1M items a day, 3M on
a peak day, 10 scans and 5 lookups per item), 12 months in Postgres, one
primary plus a hot standby, NVMe storage.

## Row and index sizes

| Table | Per row | Notes |
|---|---|---|
| `tracking_event` heap | ~122 B | 24 B header, 4 B line pointer, ~94 B data (four uuids, two timestamps, a date, an int, three smallints) |
| Timeline primary key | ~85 B | ~60 B entry at ~70% leaf fill |
| Dedup index | ~70 B | |
| Event total | ~280 B | The text-typed first draft was ~410 B |
| `item` | ~150 B | at fillfactor 85, with the primary key |
| `item_number` | ~110 B | |

## Volume

| | Per day | 12 months | 24 months |
|---|---|---|---|
| Events, average day (10M rows) | 2.8 GB | 1.0 TB | 2.0 TB |
| Events, peak day (30M rows) | 8.4 GB | | |

`item` and `item_number` add about 95 GB a year. A monthly event
partition is about 300M rows, 84 GB (37 GB heap, 47 GB indexes), up to
twice that in December. Retention is 12 months, so 24 months is headroom,
not the plan.

## Memory

The hot set is the timeline indexes of the current and previous month
(25-35 GB), heap pages of recent events (20-37 GB), the hot `item`
partitions (~5 GB) and the upper levels of `item_number`. Random source
event ids would add 20-40 GB, which is why sources send time-ordered ids.
Size the primary at 128 GB RAM (64 GB minimum) with `shared_buffers` at
32 GB.

## Lookup

The path is one `item_number` probe (2 page reads), one `item` fetch (2)
and a timeline range scan (1-2 leaves).

| Case | Database time |
|---|---|
| All pages cached (~10 buffer hits) | 0.15-0.4 ms |
| Cold on NVMe (~5 reads, 0.1-0.2 ms each) | 0.7-3 ms |
| Cold on network storage (1 ms a read) | 5-15 ms |

Add 1-3 ms through the app. At about 0.3 ms of CPU per lookup, one core
serves 1.5-3k lookups/s. A 16-core primary with half its cores kept for
writes serves 12-24k/s, against about 4k/s needed at 2x the peak day:
3-6x headroom with no cache. Redis is there to flatten polling bursts,
not for capacity. With invalidation on write the TTL can be long
(10-60 min); at a 70-90% hit rate Postgres sees 400-1200 lookups/s at 2x
peak.

## Writes

| | Estimate |
|---|---|
| Multi-row `INSERT`, 500 rows | 15-30k rows/s per connection |
| `COPY` | 50-100k rows/s per connection |
| Conditional status `UPDATE ... FROM unnest` | 10-20k items/s per connection |
| Target at 2x peak | 3.4k/s sustained, 10k/s bursts |

2-4 writer connections give 5-10x headroom. A 5k-item bag scan is 5k
event rows, 5k status updates and 5k cache deletes: about 0.3-0.6 s split
over 5-10 transactions. Row lock contention is negligible, since one item
sees about 10 scans over days.

## WAL and the 5-minute RPO

- Logical WAL is about 300 B per event plus ~100 B for the HOT update:
  ~0.7 MB/s at 1.7k events/s, ~2 MB/s at 5k/s.
- Full-page writes dominate: with `checkpoint_timeout` at 15 min, about
  1M distinct leaf pages are dirtied per interval, ~9 MB/s raw and ~3 MB/s
  with `wal_compression=zstd`. Bursts reach 10-20 MB/s.
- 1 GbE carries ~110 MB/s and single-threaded standby replay should keep
  up at 10-20 MB/s.
- For the RPO, stream WAL to the archive (pgBackRest or WAL-G async, or
  `pg_receivewal`) or set `archive_timeout=60s`. Alert when replication
  lag passes 30 s.
- Total IOPS stays under ~5k (checkpoint flushes 1-2k, cold reads ~1k). A
  cloud volume with a 3k IOPS baseline would be the first wall.

## Connections

By Little's law, 4k lookups/s at 1 ms is about 4 busy connections, plus
2-4 writers. One app replica handles about 2k requests/s, so 3-4
replicas (N+1) at 2x peak. Hikari at 10 per replica gives ~40 client
connections, PgBouncer `default_pool_size` 20-30, `max_connections` 200.

## What fails first beyond the target

| Multiple of 3M peak items/day | First failure |
|---|---|
| ~2-3x | Restore from backup takes longer than the 4 h RTO: 1-1.5 TB at ~500 MB/s is 0.6-0.8 h, plus replaying up to a day of WAL (100-300 GB at 50-100 MB/s, 0.5-1.5 h) |
| ~5x | Hot indexes reach 150-300 GB, past RAM, and random reads multiply |
| ~10x | WAL at 100-200 MB/s saturates single-threaded replay and the network |
| >10x | CPU |

So "about ten times" in architecture.md holds for throughput, but not for
recovery time.

## Checked in a Postgres 18.7 container

- `DETACH PARTITION CONCURRENTLY` is refused when a default partition
  exists (the reason there is none).
- `INCLUDE` columns work on a partitioned primary key, and the timeline
  read is an index-only scan on one partition.
- `uuid_extract_timestamp` reads uuidv7 and is immutable;
  `uuidv7(interval)` backdates one, for migrated items.
- Storage options on a partitioned table are refused outright, not just
  left off new partitions, so each partition gets its own.
- `CREATE TABLE ... PARTITION OF` waits for `ACCESS EXCLUSIVE` on the
  parent behind a running read; `ATTACH PARTITION` of a standalone table
  doesn't.

## Load tests

All run against a database preloaded with at least three months of
realistic volume (~1B events); on a small database the cold numbers prove
nothing.

1. k6 lookups at 4k/s for 1 h: 60% recent, 25% older, 10% not found, 5%
   enumeration from a few addresses. Once with the cache, once without.
   Pass: p99 under 50 ms with the cache, under 100 ms without, database
   CPU under 50%.
2. RabbitMQ producer: 3.4k events/s for 4 h plus 10k/s bursts of 5k-item
   bags every minute. Pass: no deadlocks, no duplicate rows on replay,
   consumer lag under 10 s, replication lag under 10 s, archive lag under
   60 s.
3. 24 h soak at average volume. Pass: dead tuples on hot `item`
   partitions under 5%, index bloat under 30%, HOT update ratio over 90%.
4. Partition operations under load (`ensure_partitions`, detaching the
   oldest month, the batched `item_number` delete) while tests 1 and 2
   run. Pass: no lock wait over 1 s.
5. Failover under load. Pass: under 1 h end to end, at most 5 minutes of
   data lost, PgBouncer and Hikari reconnect without a redeploy.
6. Timed point-in-time restore of the full dataset. This sets the real
   RTO.
7. Bulk endpoint, 100 numbers per call. Pass: p99 under 30 ms with an
   empty cache, and `EXPLAIN` shows run-time partition pruning.
