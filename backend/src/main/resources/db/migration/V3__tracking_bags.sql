-- Bags (increment 9). Design: architecture.md, "Ingestion" and "Schema
-- (increment 8)". A bag is sealed once with a manifest of the items in it, and
-- each scan of the bag is written onto every item's timeline with the bag's id.
-- One level only: nothing holds bags yet.

-- One row per closing. The code is the bag's label, opaque text until there is
-- a spec, used once. Not partitioned: tens of thousands a day, and a scan finds
-- its bag by code. id is a uuidv7 carrying closed_at, which gives bag_item's
-- month.
CREATE TABLE tracking.bag (
    closed_at          timestamptz NOT NULL,
    received_at        timestamptz NOT NULL,
    id                 uuid        NOT NULL PRIMARY KEY,
    -- The closing's own id from its source, so a repeated closing is a no-op
    -- and a different one under the same code a conflict.
    source_event_id    uuid        NOT NULL,
    code               text        NOT NULL UNIQUE,
    facility_id        integer,
    item_count         integer     NOT NULL,
    utc_offset_minutes smallint    NOT NULL,
    source             smallint    NOT NULL
);

-- The manifest: item numbers, not item ids, since a bag can be sealed before an
-- item is announced. Expansion resolves them like any scan's number. About a
-- row per item per bag it travels in, so partitioned by the bag's month like
-- the events, and the primary key is the expansion's index range.
CREATE TABLE tracking.bag_item (
    bag_id    uuid NOT NULL,
    bag_month date NOT NULL,
    code      text NOT NULL,
    PRIMARY KEY (bag_id, code, bag_month),
    CONSTRAINT bag_item_month_matches_bag
        CHECK (bag_month = date_trunc('month', uuid_extract_timestamp(bag_id) AT TIME ZONE 'UTC')::date)
) PARTITION BY RANGE (bag_month);

-- Scans of a bag whose manifest hasn't arrived, expanded onto its items when it
-- does. Not partitioned, and small: a manifest usually comes first.
CREATE TABLE tracking.held_bag_scan (
    occurred_at        timestamptz NOT NULL,
    received_at        timestamptz NOT NULL,
    id                 uuid        NOT NULL DEFAULT uuidv7() PRIMARY KEY,
    source_event_id    uuid        NOT NULL,
    bag_code           text        NOT NULL,
    facility_id        integer,
    utc_offset_minutes smallint    NOT NULL,
    event_type         smallint    NOT NULL,
    source             smallint    NOT NULL,
    CONSTRAINT held_bag_scan_dedup UNIQUE (source, source_event_id, bag_code)
);

CREATE INDEX held_bag_scan_code ON tracking.held_bag_scan (bag_code);

-- So a bag scan for an item not yet announced keeps its bag when the item
-- adopts it. Nullable, no default: a catalog-only change.
ALTER TABLE tracking.late_event ADD COLUMN bag_id uuid;

-- As in V1, with bag_item added.
CREATE OR REPLACE FUNCTION tracking.ensure_partitions(months_ahead integer, from_month date DEFAULT NULL)
    RETURNS integer
    LANGUAGE plpgsql
AS $$
DECLARE
    this_month date := date_trunc('month', now() AT TIME ZONE 'UTC')::date;
    first_month date := coalesce(date_trunc('month', from_month::timestamp)::date, this_month);
    last_month date := (this_month + make_interval(months => months_ahead))::date;
    month date;
    created integer := 0;
BEGIN
    IF months_ahead < 0 THEN
        RAISE EXCEPTION 'months_ahead must not be negative, got %', months_ahead;
    END IF;

    PERFORM pg_advisory_xact_lock(hashtext('tracking.ensure_partitions'));
    PERFORM set_config('lock_timeout', '5s', true);

    FOR month IN SELECT generate_series(first_month, last_month, interval '1 month')::date LOOP
        created := created + tracking.create_partition('item', month,
            'fillfactor = 85, autovacuum_vacuum_scale_factor = 0.02, autovacuum_analyze_scale_factor = 0.02');
        -- An insert threshold, so vacuum keeps the visibility map current and
        -- timelines stay index-only scans on an append-only table.
        created := created + tracking.create_partition('tracking_event', month,
            'autovacuum_vacuum_insert_scale_factor = 0.005, autovacuum_analyze_scale_factor = 0.02');
        -- Append-only too.
        created := created + tracking.create_partition('bag_item', month,
            'autovacuum_vacuum_insert_scale_factor = 0.005, autovacuum_analyze_scale_factor = 0.02');
    END LOOP;

    RETURN created;
END;
$$;

SELECT tracking.ensure_partitions(3);
