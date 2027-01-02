-- Compares the alerts of a job with those of its reference, apart from some tiles. Variables: job,
-- reference (job ids), tiles (JSON list: first_rejected_entry, rejected, tile).
CREATE TEMP TABLE broken AS
SELECT tile * 256 AS first, first_rejected_entry AS rejected_from, first_rejected_entry + rejected AS rejected_to
FROM jsonb_to_recordset(:'tiles') AS t (tile bigint, first_rejected_entry bigint, rejected bigint);

WITH both_jobs AS (
  SELECT a.alert_id AS in_reference, b.alert_id AS in_job, coalesce(a.entry_idx, b.entry_idx) AS entry,
    a.name IS DISTINCT FROM b.name OR a.score IS DISTINCT FROM b.score AS differs
  FROM (SELECT * FROM alerts WHERE job_id = :reference) a
  FULL JOIN (SELECT * FROM alerts WHERE job_id = :job) b
    USING (detector, leaf_hash, brand_id, registrable)
), placed AS (
  SELECT *,
    EXISTS (SELECT 1 FROM broken WHERE entry >= first AND entry < first + 256) AS inside,
    EXISTS (SELECT 1 FROM broken WHERE entry >= rejected_from AND entry < rejected_to) AS rejected,
    in_reference IS NULL OR in_job IS NULL OR differs AS other
  FROM both_jobs
)
SELECT json_build_object(
  'alerts_compared_outside', count(*) FILTER (WHERE NOT inside),
  'alerts_different_outside', count(*) FILTER (WHERE NOT inside AND other),
  'alerts_compared_inside', count(*) FILTER (WHERE inside),
  'alerts_lost_with_rejected_entries', count(*) FILTER (WHERE rejected AND in_job IS NULL),
  'alerts_different_inside_otherwise', count(*) FILTER (WHERE inside AND other AND NOT (rejected AND in_job IS NULL)))
FROM placed;
