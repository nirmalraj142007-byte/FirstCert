-- Watches the units that a killed worker held, by PostgreSQL's clock alone, until each has a new
-- epoch. Variables: job, owner, killed_at (before the kill command, so times are a little too long).
SELECT pg_sleep(0.2) \g /dev/null

CREATE TEMP TABLE held AS
SELECT unit_id, lease_epoch, end_idx - done_upto AS entries_left, NULL::timestamptz AS reclaimed_at
FROM work_units
WHERE job_id = :job AND owner = :'owner' AND state = 'leased';

DO $$
DECLARE
  deadline timestamptz := clock_timestamp() + interval '120 seconds';
BEGIN
  LOOP
    UPDATE held h SET reclaimed_at = clock_timestamp()
    FROM work_units u
    WHERE u.unit_id = h.unit_id AND u.lease_epoch > h.lease_epoch AND h.reclaimed_at IS NULL;
    EXIT WHEN NOT EXISTS (SELECT 1 FROM held WHERE reclaimed_at IS NULL)
      OR clock_timestamp() > deadline;
    PERFORM pg_sleep(0.05);
  END LOOP;
END $$;

WITH times AS (
  SELECT *, extract(epoch FROM reclaimed_at - :'killed_at'::timestamptz) AS s FROM held
)
SELECT json_build_object(
  'units_held', coalesce(json_agg(json_build_object(
    'unit_id', unit_id, 'epoch', lease_epoch, 'entries_left', entries_left,
    'reclaim_s', round(s, 2)) ORDER BY unit_id), '[]'),
  'not_reclaimed', count(*) FILTER (WHERE s IS NULL),
  'reclaim_s', round(max(s), 2),
  'reclaim_median_s', round((percentile_cont(0.5) WITHIN GROUP (ORDER BY s))::numeric, 2))
FROM times;
