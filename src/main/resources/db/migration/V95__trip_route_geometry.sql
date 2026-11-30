-- Driving route stored beside the pins the trip already keeps.
ALTER TABLE trips ADD COLUMN IF NOT EXISTS route_geometry text;
ALTER TABLE trips ADD COLUMN IF NOT EXISTS estimated_duration_seconds integer;
