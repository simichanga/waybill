-- Track and Trace, write side (increment 9). Design: architecture.md, "Event
-- storage and retention", "Schema (increment 8)" and "Ingestion".

-- Set when a device clock ran more than 10 minutes ahead of us: occurred_at is
-- then clamped to received_at so the scan can't pin a status, and this keeps
-- what the device said. Nullable with no default, so adding it rewrites nothing.
ALTER TABLE tracking.tracking_event ADD COLUMN device_occurred_at timestamptz;

-- Scans with no live item to attach to: the number wasn't created yet or was
-- archived, or the scan predates the item that now holds the number.
-- Ingestion never guesses a month, so these are kept by code. When a birth
-- scan creates the number, the item adopts its NO_ITEM rows (inside the same
-- window as any scan); the rest wait for the staff tool and change no status.
-- Not partitioned, and small. reason maps to LateEventReason.
CREATE TABLE tracking.late_event (
    occurred_at        timestamptz NOT NULL,
    received_at        timestamptz NOT NULL,
    device_occurred_at timestamptz,
    id                 uuid        NOT NULL DEFAULT uuidv7() PRIMARY KEY,
    source_event_id    uuid        NOT NULL,
    code               text        NOT NULL,
    facility_id        integer,
    utc_offset_minutes smallint    NOT NULL,
    event_type         smallint    NOT NULL,
    source             smallint    NOT NULL,
    reason             smallint    NOT NULL,
    CONSTRAINT late_event_dedup UNIQUE (source, source_event_id, code)
);

CREATE INDEX late_event_code ON tracking.late_event (code);
