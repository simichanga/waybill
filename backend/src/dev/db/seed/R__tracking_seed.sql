-- Dev data for the tracking lookup. Never in the app jar: compose mounts this
-- folder and the tests point Flyway at it (SPRING_FLYWAY_LOCATIONS), so a
-- production image can't load it whatever its profile.
--
-- Repeatable, so Flyway reruns it whenever it changes, and everything here is
-- idempotent: facilities are upserted by code, and an item is only created if
-- its number doesn't exist yet. Items are dated relative to the first run.
--
-- The numbers are the Java enums' codes (EventType, TrackingStatus,
-- EventSource, FacilityKind, NumberKind). SeedDataTests checks every item's
-- stored status against its events using the enums, so a wrong number here
-- fails the build.

-- Room for items created up to two months back.
SELECT tracking.ensure_partitions(3, (now() - interval '2 months')::date);

-- kind: 1 post office, 2 sorting centre, 3 exchange office, 4 parcel locker.
-- Codes and names are made up for dev.
INSERT INTO tracking.facility (code, name, country_code, county_code, kind) VALUES
    ('RO-B-OP1',   'Bucharest Post Office 1',                  'RO', 'RO-B',  1),
    ('RO-B-SC',    'Bucharest Sorting Centre',                 'RO', 'RO-B',  2),
    ('RO-B-OE',    'Bucharest International Exchange',         'RO', 'RO-B',  3),
    ('RO-CJ-OP1',  'Cluj-Napoca Post Office 1',                'RO', 'RO-CJ', 1),
    ('RO-CJ-SC',   'Cluj Sorting Centre',                      'RO', 'RO-CJ', 2),
    ('RO-CJ-L01',  'Cluj-Napoca Centre Locker',                'RO', 'RO-CJ', 4),
    ('RO-IS-OP1',  'Iasi Post Office 1',                       'RO', 'RO-IS', 1),
    ('RO-IS-SC',   'Iasi Sorting Centre',                      'RO', 'RO-IS', 2),
    ('CN-OE',      'Exchange office, China',                   'CN', NULL,    3),
    ('DE-OE',      'Exchange office, Germany',                 'DE', NULL,    3)
ON CONFLICT (code) DO UPDATE
    SET name = excluded.name, country_code = excluded.country_code,
        county_code = excluded.county_code, kind = excluded.kind;

-- EventType code -> TrackingStatus code and precedence. IF NOT EXISTS and
-- ON CONFLICT because a test reruns this script on a pooled connection.
CREATE TEMP TABLE IF NOT EXISTS seed_event_type (code smallint PRIMARY KEY, status smallint, precedence smallint)
    ON COMMIT DROP;
INSERT INTO seed_event_type VALUES
    (1, 1, 10), (2, 2, 20), (3, 3, 30), (4, 3, 40), (5, 3, 50), (6, 3, 60),
    (7, 3, 70), (8, 3, 80), (9, 3, 90), (10, 4, 100), (11, 3, 110), (12, 5, 120),
    (13, 6, 130), (14, 7, 140), (15, 8, 150), (16, 9, 160), (17, 10, 170), (18, 11, 180)
ON CONFLICT DO NOTHING;

-- One item: created hours_ago, each event {"h": hours after creation, "type",
-- "source", "facility" (code, optional), "zone" (optional, defaults from the
-- facility's country), "scan" (optional), "bag" (a bag code, optional)}. Events
-- with the same "scan" share a source event id, like the rows of one bag scan.
CREATE OR REPLACE FUNCTION pg_temp.seed_item(awb_code text, hours_ago integer, events jsonb)
    RETURNS void
    LANGUAGE plpgsql
AS $$
DECLARE
    new_id uuid;
    new_month date;
    created timestamptz;
    latest record;
BEGIN
    IF EXISTS (SELECT 1 FROM tracking.item_number n WHERE n.code = awb_code) THEN
        RETURN;
    END IF;

    new_id := uuidv7(make_interval(hours => -hours_ago));
    created := uuid_extract_timestamp(new_id);
    new_month := date_trunc('month', created AT TIME ZONE 'UTC')::date;

    INSERT INTO tracking.tracking_event (occurred_at, received_at, item_id, id, source_event_id,
        bag_id, item_month, facility_id, utc_offset_minutes, event_type, source)
    SELECT e.occurred_at, e.occurred_at + interval '2 minutes', new_id, uuidv7(),
        coalesce(md5('scan:' || e.scan)::uuid, uuidv7()), (SELECT b.id FROM tracking.bag b WHERE b.code = e.bag),
        new_month, f.id,
        (extract(epoch FROM (e.occurred_at AT TIME ZONE coalesce(e.zone,
            CASE f.country_code WHEN 'CN' THEN 'Asia/Shanghai' WHEN 'DE' THEN 'Europe/Berlin'
                ELSE 'Europe/Bucharest' END)) - (e.occurred_at AT TIME ZONE 'UTC')) / 60)::smallint,
        e.type, e.source
    FROM (
        SELECT created + make_interval(hours => (j ->> 'h')::integer) AS occurred_at,
            (j ->> 'type')::smallint AS type, (j ->> 'source')::smallint AS source,
            j ->> 'facility' AS facility, j ->> 'zone' AS zone, j ->> 'scan' AS scan, j ->> 'bag' AS bag
        FROM jsonb_array_elements(events) j
    ) e
    LEFT JOIN tracking.facility f ON f.code = e.facility;

    SELECT ev.occurred_at, t.status, t.precedence INTO latest
    FROM tracking.tracking_event ev
    JOIN seed_event_type t ON t.code = ev.event_type
    WHERE ev.item_id = new_id AND ev.item_month = new_month
    ORDER BY ev.occurred_at DESC, t.precedence DESC
    LIMIT 1;

    INSERT INTO tracking.item (status_occurred_at, id, item_month, status, status_precedence)
    VALUES (latest.occurred_at, new_id, new_month, latest.status, latest.precedence);

    INSERT INTO tracking.item_number (code, item_month, item_id, kind)
    VALUES (awb_code, new_month, new_id, 1);
END;
$$;

-- source: 1 counter, 2 handheld, 3 integrator, 4 partner post.

-- Domestic, Bucharest to Cluj, delivered.
SELECT pg_temp.seed_item('PA100000017RO', 72, '[
    {"h": 0,  "type": 1,  "source": 3},
    {"h": 2,  "type": 2,  "source": 1, "facility": "RO-B-OP1"},
    {"h": 6,  "type": 3,  "source": 2, "facility": "RO-B-SC"},
    {"h": 9,  "type": 4,  "source": 2, "facility": "RO-B-SC"},
    {"h": 20, "type": 3,  "source": 2, "facility": "RO-CJ-SC"},
    {"h": 23, "type": 4,  "source": 2, "facility": "RO-CJ-SC"},
    {"h": 28, "type": 12, "source": 2, "facility": "RO-CJ-OP1"},
    {"h": 29, "type": 13, "source": 2, "facility": "RO-CJ-OP1"},
    {"h": 33, "type": 16, "source": 2, "facility": "RO-CJ-OP1"}]');

-- Domestic, Iasi to Bucharest, in transit.
SELECT pg_temp.seed_item('PA100000025RO', 20, '[
    {"h": 0,  "type": 1, "source": 3},
    {"h": 1,  "type": 2, "source": 1, "facility": "RO-IS-OP1"},
    {"h": 4,  "type": 3, "source": 2, "facility": "RO-IS-SC"},
    {"h": 6,  "type": 4, "source": 2, "facility": "RO-IS-SC"},
    {"h": 15, "type": 3, "source": 2, "facility": "RO-B-SC"}]');

-- Nobody home, moved to a locker, waiting there.
SELECT pg_temp.seed_item('PA100000034RO', 96, '[
    {"h": 0,  "type": 1,  "source": 3},
    {"h": 1,  "type": 2,  "source": 1, "facility": "RO-B-OP1"},
    {"h": 5,  "type": 3,  "source": 2, "facility": "RO-B-SC"},
    {"h": 8,  "type": 4,  "source": 2, "facility": "RO-B-SC"},
    {"h": 19, "type": 3,  "source": 2, "facility": "RO-CJ-SC"},
    {"h": 22, "type": 4,  "source": 2, "facility": "RO-CJ-SC"},
    {"h": 27, "type": 12, "source": 2, "facility": "RO-CJ-OP1"},
    {"h": 28, "type": 13, "source": 2, "facility": "RO-CJ-OP1"},
    {"h": 32, "type": 14, "source": 2, "facility": "RO-CJ-OP1"},
    {"h": 50, "type": 15, "source": 2, "facility": "RO-CJ-L01"}]');

-- Two failed attempts, returned to the sender.
SELECT pg_temp.seed_item('PA100000048RO', 300, '[
    {"h": 0,   "type": 1,  "source": 3},
    {"h": 2,   "type": 2,  "source": 1, "facility": "RO-B-OP1"},
    {"h": 6,   "type": 3,  "source": 2, "facility": "RO-B-SC"},
    {"h": 9,   "type": 4,  "source": 2, "facility": "RO-B-SC"},
    {"h": 20,  "type": 3,  "source": 2, "facility": "RO-IS-SC"},
    {"h": 23,  "type": 4,  "source": 2, "facility": "RO-IS-SC"},
    {"h": 28,  "type": 12, "source": 2, "facility": "RO-IS-OP1"},
    {"h": 29,  "type": 13, "source": 2, "facility": "RO-IS-OP1"},
    {"h": 33,  "type": 14, "source": 2, "facility": "RO-IS-OP1"},
    {"h": 52,  "type": 13, "source": 2, "facility": "RO-IS-OP1"},
    {"h": 56,  "type": 14, "source": 2, "facility": "RO-IS-OP1"},
    {"h": 200, "type": 17, "source": 1, "facility": "RO-IS-OP1"},
    {"h": 260, "type": 18, "source": 1, "facility": "RO-B-OP1"}]');

-- Label printed, not scanned yet.
SELECT pg_temp.seed_item('PA100000051RO', 3, '[
    {"h": 0, "type": 1, "source": 3}]');

-- Two items in one bag, sealed in Bucharest four hours after they were created
-- and scanned three times on its way to Cluj. The first is out for delivery,
-- the second still at the Cluj sorting centre.
INSERT INTO tracking.bag (closed_at, received_at, id, source_event_id, code, facility_id, item_count,
    utc_offset_minutes, source)
SELECT uuid_extract_timestamp(b.id), uuid_extract_timestamp(b.id) + interval '2 minutes', b.id,
    md5('closing:SEED-B-CJ')::uuid, 'SEED-B-CJ', f.id, 2, 120, 2
FROM (SELECT uuidv7(interval '-26 hours') AS id) b
JOIN tracking.facility f ON f.code = 'RO-B-SC'
ON CONFLICT (code) DO NOTHING;
INSERT INTO tracking.bag_item (bag_id, bag_month, code)
SELECT b.id, date_trunc('month', uuid_extract_timestamp(b.id) AT TIME ZONE 'UTC')::date, c
FROM tracking.bag b, unnest(ARRAY['PA100000065RO', 'PA100000079RO']) c
WHERE b.code = 'SEED-B-CJ'
ON CONFLICT DO NOTHING;
SELECT pg_temp.seed_item('PA100000065RO', 30, '[
    {"h": 0,  "type": 1,  "source": 3},
    {"h": 1,  "type": 2,  "source": 1, "facility": "RO-B-OP1"},
    {"h": 5,  "type": 3,  "source": 2, "facility": "RO-B-SC",  "scan": "B-SC-in", "bag": "SEED-B-CJ"},
    {"h": 8,  "type": 4,  "source": 2, "facility": "RO-B-SC",  "scan": "B-SC-out", "bag": "SEED-B-CJ"},
    {"h": 18, "type": 3,  "source": 2, "facility": "RO-CJ-SC", "scan": "CJ-SC-in", "bag": "SEED-B-CJ"},
    {"h": 24, "type": 12, "source": 2, "facility": "RO-CJ-OP1"},
    {"h": 25, "type": 13, "source": 2, "facility": "RO-CJ-OP1"}]');
SELECT pg_temp.seed_item('PA100000079RO', 30, '[
    {"h": 0,  "type": 1, "source": 3},
    {"h": 2,  "type": 2, "source": 1, "facility": "RO-B-OP1"},
    {"h": 5,  "type": 3, "source": 2, "facility": "RO-B-SC",  "scan": "B-SC-in", "bag": "SEED-B-CJ"},
    {"h": 8,  "type": 4, "source": 2, "facility": "RO-B-SC",  "scan": "B-SC-out", "bag": "SEED-B-CJ"},
    {"h": 18, "type": 3, "source": 2, "facility": "RO-CJ-SC", "scan": "CJ-SC-in", "bag": "SEED-B-CJ"}]');

-- Our parcel to Germany, delivered there. Their delivery office isn't a
-- facility we know, so that event has none.
SELECT pg_temp.seed_item('CP100000082RO', 240, '[
    {"h": 0,   "type": 1,  "source": 3},
    {"h": 2,   "type": 2,  "source": 1, "facility": "RO-B-OP1"},
    {"h": 6,   "type": 3,  "source": 2, "facility": "RO-B-SC"},
    {"h": 9,   "type": 4,  "source": 2, "facility": "RO-B-SC"},
    {"h": 12,  "type": 5,  "source": 2, "facility": "RO-B-OE"},
    {"h": 30,  "type": 6,  "source": 2, "facility": "RO-B-OE"},
    {"h": 60,  "type": 9,  "source": 4, "facility": "DE-OE"},
    {"h": 80,  "type": 11, "source": 4, "facility": "DE-OE"},
    {"h": 110, "type": 16, "source": 4, "zone": "Europe/Berlin"}]');

-- A Chinese operator's number, arriving here and held by customs.
SELECT pg_temp.seed_item('RB200000010CN', 200, '[
    {"h": 0,   "type": 2,  "source": 4, "zone": "Asia/Shanghai"},
    {"h": 20,  "type": 5,  "source": 4, "facility": "CN-OE"},
    {"h": 40,  "type": 6,  "source": 4, "facility": "CN-OE"},
    {"h": 150, "type": 9,  "source": 2, "facility": "RO-B-OE"},
    {"h": 152, "type": 10, "source": 2, "facility": "RO-B-OE"}]');
