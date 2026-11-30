package ru.pravo.quiz;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import ru.pravo.knowledge.Knowledge;

@Service
public class Quizzes {
    public record Attempt(long id, String kind, String version, int next, int score, int total) {
        public boolean complete() {
            return next == total;
        }
    }

    private final JdbcClient db;
    private final Knowledge knowledge;

    public Quizzes(JdbcClient db, Knowledge knowledge) {
        this.db = db;
        this.knowledge = knowledge;
    }

    public Attempt open(String actor, String kind) {
        var existing = db.sql("""
                SELECT id,kind,content_version,next_question,score,total FROM quiz_attempt
                WHERE scope=:scope AND kind=:kind AND finished_at IS NULL
                """).param("scope", actor).param("kind", kind).query(Quizzes::attempt).optional();
        return existing.orElseGet(() -> {
            var bundle = knowledge.active();
            return db.sql("""
                    INSERT INTO quiz_attempt(scope,kind,content_version,set_version,total)
                    VALUES (:scope,:kind,:version,:set,:total)
                    RETURNING id,kind,content_version,next_question,score,total
                    """).param("scope", actor).param("kind", kind).param("version", bundle.version())
                    .param("set", bundle.quiz().version()).param("total", bundle.quiz().questions().size())
                    .query(Quizzes::attempt).single();
        });
    }

    public Optional<Attempt> answer(String actor, long id, int index, String option, Instant now) {
        var current = db.sql("""
                SELECT id,kind,content_version,next_question,score,total FROM quiz_attempt
                WHERE scope=:scope AND id=:id AND next_question=:index AND finished_at IS NULL FOR UPDATE
                """).param("scope", actor).param("id", id).param("index", index).query(Quizzes::attempt).optional();
        return current.flatMap(attempt -> {
            var question = question(attempt);
            if (question.options().stream().noneMatch(o -> o.id().equals(option))) {
                return Optional.empty();
            }
            return db.sql("""
                    UPDATE quiz_attempt SET next_question=next_question+1, score=score+:point,
                      finished_at=CASE WHEN next_question+1=total THEN :now ELSE NULL END WHERE id=:id
                    RETURNING id,kind,content_version,next_question,score,total
                    """).param("id", id).param("point", question.answer().equals(option) ? 1 : 0)
                    .param("now", now.atOffset(ZoneOffset.UTC)).query(Quizzes::attempt).optional();
        });
    }

    public Knowledge.Question question(Attempt attempt) {
        return knowledge.version(attempt.version).quiz().questions().get(attempt.next);
    }

    private static Attempt attempt(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Attempt(rs.getLong("id"), rs.getString("kind"), rs.getString("content_version"),
                rs.getInt("next_question"), rs.getInt("score"), rs.getInt("total"));
    }
}
