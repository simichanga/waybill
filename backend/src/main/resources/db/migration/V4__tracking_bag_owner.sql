-- Who a bag belongs to. Design: architecture.md, "Ingestion". An API client's
-- scan of a bag lands on its items only if that client closed the bag, so one
-- integrator can't move another's parcels by knowing a bag code. Our own
-- sources carry no client and may scan any bag.

-- The client that closed the bag. Null when one of our own sources did.
ALTER TABLE tracking.bag ADD COLUMN client_id text;

-- The client that sent the scan, checked against the bag once it's closed.
ALTER TABLE tracking.held_bag_scan ADD COLUMN client_id text;
