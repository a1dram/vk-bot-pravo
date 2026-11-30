CREATE TABLE actor (
    scope text PRIMARY KEY,
    state jsonb NOT NULL DEFAULT '{}'
);

CREATE TABLE inbound_event (
    scope text NOT NULL REFERENCES actor(scope),
    message_id bigint NOT NULL CHECK (message_id > 0),
    delivery_id integer GENERATED ALWAYS AS IDENTITY (MINVALUE 1 MAXVALUE 2147483647),
    route jsonb NOT NULL,
    status text NOT NULL DEFAULT 'PREPARED' CHECK (status IN ('PREPARED', 'SENT', 'FAILED', 'EXPIRED')),
    created_at timestamptz NOT NULL,
    PRIMARY KEY (scope, message_id),
    UNIQUE (delivery_id)
);

CREATE UNIQUE INDEX one_pending_event ON inbound_event(scope) WHERE status = 'PREPARED';
CREATE INDEX inbound_event_retention ON inbound_event(created_at);

CREATE TABLE vk_checkpoint (
    group_id bigint PRIMARY KEY,
    ts text NOT NULL,
    gaps bigint NOT NULL DEFAULT 0
);

CREATE TABLE content_version (
    version text PRIMARY KEY,
    fingerprint text NOT NULL,
    active boolean NOT NULL DEFAULT false,
    demo boolean NOT NULL,
    document jsonb NOT NULL
);

CREATE UNIQUE INDEX one_active_content ON content_version(demo) WHERE active;

CREATE TABLE material (
    version text NOT NULL REFERENCES content_version(version),
    id text NOT NULL,
    topic text NOT NULL,
    title text NOT NULL,
    aliases text NOT NULL,
    body text NOT NULL,
    min_age integer,
    max_age integer,
    status text NOT NULL CHECK (status IN ('verified', 'draft', 'demo')),
    search_vector tsvector GENERATED ALWAYS AS (
        setweight(to_tsvector('pg_catalog.russian', title), 'A') ||
        setweight(to_tsvector('pg_catalog.russian', aliases), 'B') ||
        setweight(to_tsvector('pg_catalog.russian', body), 'D')
    ) STORED,
    PRIMARY KEY (version, id),
    CHECK ((min_age IS NULL AND max_age IS NULL) OR
           (min_age IS NOT NULL AND max_age IS NOT NULL AND min_age <= max_age))
);

CREATE INDEX material_search ON material USING gin(search_vector);
