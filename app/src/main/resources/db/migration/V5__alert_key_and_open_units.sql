-- One alert per certificate, brand and registrable domain (R7). With one per certificate and
-- brand, only the best of several suspicious domains in a certificate was stored.

ALTER TABLE alerts ALTER COLUMN registrable SET NOT NULL;

ALTER TABLE alerts DROP CONSTRAINT alerts_job_id_detector_leaf_hash_brand_id_key;

ALTER TABLE alerts ADD CONSTRAINT alerts_key
    UNIQUE (job_id, detector, leaf_hash, brand_id, registrable);

-- Replay units that a single node left unfinished before there were leases (R15). They have no
-- expiry, so no worker could ever claim them. Units of live jobs stay as they are: only the tail
-- that made them may continue them.

UPDATE work_units u
SET state = CASE WHEN u.done_upto = u.end_idx THEN 'done' ELSE 'pending' END, updated_at = now()
FROM jobs j
WHERE j.job_id = u.job_id AND j.kind <> 'live'
  AND u.state = 'leased' AND u.lease_expires_at IS NULL;
