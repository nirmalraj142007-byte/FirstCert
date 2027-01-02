-- A job can run more detectors than FirstCert (R10, R24). All jobs so far ran FirstCert alone.

ALTER TABLE jobs ADD COLUMN detectors text NOT NULL DEFAULT 'firstcert' CHECK (detectors <> '');

COMMENT ON COLUMN jobs.detectors IS
    'names separated by commas; :<n> after a name is the lowest score it stores';
COMMENT ON COLUMN alerts.detector IS
    '0 firstcert, 1 phishing_catcher, 2 phishing_catcher with the phished brands, 3 dnstwist. 0 has a row for each certificate, the others only the best one of a domain and day in each work unit';

-- Also finds the row that a work unit already has for a domain.
DROP INDEX alerts_registrable_idx;
CREATE INDEX alerts_registrable_idx ON alerts (registrable, job_id, detector, log_id, entry_idx);
