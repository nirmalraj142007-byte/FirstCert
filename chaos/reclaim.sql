-- Watches the units that a killed or frozen worker held, by PostgreSQL's clock alone, until each has
-- a new epoch or was finished with the old one. Variables: job, owner, killed_at (before the kill
-- command, so times are a little too long).
SELECT pg_sleep(0.2) \g /dev/null

CREATE TEMP TABLE held AS
SELECT unit_id, lease_epoch, end_idx - done_upto AS entries_left, NULL::timestamptz AS reclaimed_at,
  NULL::bigint AS alerts_at_takeover, false AS finished
FROM work_units
WHERE job_id = :job AND owner = :'owner' AND state = 'leased';

DO $$
DECLARE
  deadline timestamptz := clock_timestamp() + interval '120 seconds';
BEGIN
  LOOP
    -- The epoch and the alerts are of the same moment: later ones with the old epoch came too late.
    UPDATE held h SET reclaimed_at = clock_timestamp(),
      alerts_at_takeover = (
        SELECT count(*) FROM alerts a
        WHERE a.job_id = u.job_id AND a.log_id = u.log_id AND a.entry_idx >= u.start_idx
          AND a.entry_idx < u.end_idx AND a.epoch <= h.lease_epoch)
    FROM work_units u
    WHERE u.unit_id = h.unit_id AND u.lease_epoch > h.lease_epoch AND h.reclaimed_at IS NULL;
    UPDATE held h SET finished = true
    FROM work_units u
    WHERE u.unit_id = h.unit_id AND u.lease_epoch = h.lease_epoch AND u.state = 'done';
    EXIT WHEN NOT EXISTS (SELECT 1 FROM held WHERE reclaimed_at IS NULL AND NOT finished)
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
    'alerts_at_takeover', alerts_at_takeover, 'reclaim_s', round(s, 2)) ORDER BY unit_id), '[]'),
  'not_reclaimed', count(*) FILTER (WHERE s IS NULL),
  'reclaim_s', round(max(s), 2),
  'reclaim_median_s', round((percentile_cont(0.5) WITHIN GROUP (ORDER BY s))::numeric, 2))
FROM times;
