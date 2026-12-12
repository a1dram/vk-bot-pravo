CREATE UNIQUE INDEX one_open_attempt_per_set ON quiz_attempt(scope, kind, set_version) WHERE finished_at IS NULL;
DROP INDEX one_open_attempt;
