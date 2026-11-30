ALTER TABLE inbound_event ADD COLUMN generation_claimed boolean NOT NULL DEFAULT false;

CREATE TABLE visit (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    scope text NOT NULL REFERENCES actor(scope),
    started_at timestamptz NOT NULL,
    last_at timestamptz NOT NULL,
    ended_at timestamptz,
    feedback text CHECK (feedback IN ('positive', 'partial', 'negative')),
    feedback_at timestamptz,
    CHECK (last_at >= started_at AND (ended_at IS NULL OR ended_at >= last_at)),
    CHECK ((feedback IS NULL) = (feedback_at IS NULL)),
    CHECK (feedback_at IS NULL OR (ended_at IS NOT NULL AND feedback_at >= ended_at))
);

CREATE INDEX visit_actor ON visit(scope, id DESC);
CREATE INDEX visit_period ON visit(started_at);
CREATE INDEX feedback_period ON visit(feedback_at) WHERE feedback_at IS NOT NULL;

CREATE TABLE metric (
    visit_id bigint NOT NULL REFERENCES visit(id),
    occurred_at timestamptz NOT NULL,
    kind text NOT NULL CHECK (kind IN ('topic', 'question', 'unhandled', 'contacts', 'ai', 'guidance')),
    category text NOT NULL
);

CREATE INDEX metric_period ON metric(occurred_at);

CREATE TABLE quiz_attempt (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    scope text NOT NULL REFERENCES actor(scope),
    kind text NOT NULL CHECK (kind IN ('before', 'after')),
    content_version text NOT NULL REFERENCES content_version(version),
    set_version text NOT NULL,
    next_question integer NOT NULL DEFAULT 0,
    score integer NOT NULL DEFAULT 0,
    total integer NOT NULL CHECK (total BETWEEN 2 AND 10),
    finished_at timestamptz,
    CHECK (next_question BETWEEN 0 AND total),
    CHECK (score BETWEEN 0 AND next_question),
    CHECK ((finished_at IS NOT NULL) = (next_question = total))
);

CREATE UNIQUE INDEX one_open_attempt ON quiz_attempt(scope, kind) WHERE finished_at IS NULL;
CREATE INDEX quiz_actor ON quiz_attempt(scope, kind, finished_at, id) WHERE finished_at IS NOT NULL;
