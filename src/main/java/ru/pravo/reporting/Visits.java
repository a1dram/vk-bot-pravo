package ru.pravo.reporting;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class Visits {
    public static final Duration IDLE = Duration.ofMinutes(30);
    private final JdbcClient db;

    public Visits(JdbcClient db) {
        this.db = db;
    }

    public long touch(String scope, Instant now) {
        return db.sql("""
                UPDATE visit SET last_at=:now WHERE id=(SELECT id FROM visit WHERE scope=:scope
                    AND ended_at IS NULL AND last_at>:cutoff ORDER BY id DESC LIMIT 1) RETURNING id
                """).param("scope", scope).param("now", now.atOffset(ZoneOffset.UTC))
                .param("cutoff", now.minus(IDLE).atOffset(ZoneOffset.UTC)).query(Long.class).optional()
                .orElseGet(() -> db.sql("INSERT INTO visit(scope,started_at,last_at) VALUES (:scope,:now,:now) RETURNING id")
                        .param("scope", scope).param("now", now.atOffset(ZoneOffset.UTC)).query(Long.class).single());
    }

    public void finish(long visit, Instant now) {
        db.sql("UPDATE visit SET ended_at=:now WHERE id=:id AND ended_at IS NULL")
                .param("now", now.atOffset(ZoneOffset.UTC)).param("id", visit).update();
    }

    public Optional<Long> forFeedback(String scope) {
        return db.sql("""
                SELECT id FROM visit WHERE scope=:scope AND ended_at IS NOT NULL ORDER BY id DESC LIMIT 1
                """).param("scope", scope).query(Long.class).optional();
    }

    public boolean feedback(String scope, long id, String value, Instant now) {
        return db.sql("""
                UPDATE visit SET feedback=:value,feedback_at=:now
                WHERE id=:id AND scope=:scope AND ended_at IS NOT NULL AND feedback IS NULL
                """).param("id", id).param("scope", scope).param("value", value)
                .param("now", now.atOffset(ZoneOffset.UTC)).update() == 1;
    }

    public void record(long visit, Instant now, String kind, String category) {
        db.sql("INSERT INTO metric(visit_id,occurred_at,kind,category) VALUES (:id,:now,:kind,:category)")
                .param("id", visit).param("now", now.atOffset(ZoneOffset.UTC))
                .param("kind", kind).param("category", category).update();
    }
}
