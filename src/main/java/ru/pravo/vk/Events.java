package ru.pravo.vk;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ru.pravo.ai.Answers;
import ru.pravo.ai.Generator;
import ru.pravo.config.Settings;
import ru.pravo.dialog.Dialog;
import ru.pravo.reporting.Visits;
import tools.jackson.databind.json.JsonMapper;

@Service
public class Events {
    @FunctionalInterface
    public interface Sender {
        void send(long peer, int randomId, Reply reply);
    }

    private static final Logger log = LoggerFactory.getLogger(Events.class);
    private record Prepared(int randomId, Dialog.Plan plan, String status, boolean generationClaimed, Instant receivedAt) {}
    private record Cached(Instant expires, Generator.Result result) {}

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final Clock clock;
    private final Settings settings;
    private final Dialog dialog;
    private final Answers answers;
    private final Visits visits;
    private final SecretKeySpec key;
    private final ConcurrentHashMap<Integer, Cached> pendingAnswers = new ConcurrentHashMap<>();

    public Events(JdbcClient db, TransactionTemplate tx, JsonMapper json, Clock clock, Settings settings,
                  Dialog dialog, Answers answers, Visits visits) {
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
        this.settings = settings;
        this.dialog = dialog;
        this.answers = answers;
        this.visits = visits;
        this.key = new SecretKeySpec(settings.actorKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    public void handle(long group, VkMessage message, Sender sender) throws InterruptedException {
        long start = System.nanoTime();
        String scope = pseudonym(group, message.peer());
        var reservation = tx.execute(ignored -> prepare(scope, message));
        if (reservation == null || !reservation.status.equals("PREPARED")) {
            return;
        }
        var prepared = reservation.plan.classification() ? classify(scope, message, reservation) : reservation;
        if (prepared == null || !prepared.status.equals("PREPARED")) {
            return;
        }
        var result = generate(prepared);
        Reply reply = dialog.render(prepared.plan, result, prepared.plan.state().revision() == 1);
        String terminal = deliver(message.peer(), prepared.randomId, reply, sender);
        tx.executeWithoutResult(ignored -> {
            int updated = db.sql("UPDATE inbound_event SET status=:status WHERE delivery_id=:id AND status='PREPARED'")
                    .param("id", prepared.randomId).param("status", terminal).update();
            if (updated == 1 && prepared.plan.visit() != null && Dialog.unresolved(prepared.plan, result)) {
                visits.record(prepared.plan.visit(), clock.instant(), "unhandled", prepared.plan.category());
            }
            if (updated == 1 && terminal.equals("SENT") && prepared.plan.visit() != null && Dialog.deliversGuidance(prepared.plan)) {
                visits.record(prepared.plan.visit(), clock.instant(), "guidance", prepared.plan.category());
            }
        });
        pendingAnswers.remove(prepared.randomId);
        log.info("event=vk_message route={} status={} duration_ms={}", prepared.plan.view(), terminal,
                (System.nanoTime() - start) / 1_000_000);
    }

    private Prepared prepare(String scope, VkMessage message) {
        db.sql("INSERT INTO actor(scope) VALUES (:scope) ON CONFLICT DO NOTHING").param("scope", scope).update();
        String previous = lockState(scope);
        var existing = findPrepared(scope, message.id());
        if (existing.isPresent()) {
            return existing.get();
        }
        if (db.sql("SELECT EXISTS(SELECT 1 FROM inbound_event WHERE scope=:scope AND status='PREPARED')")
                .param("scope", scope).query(Boolean.class).single()) {
            throw new IllegalStateException("Earlier VK message is still prepared");
        }
        Dialog.State state = previous.equals("{}") ? Dialog.State.begin() : json.readValue(previous, Dialog.State.class);
        Instant now = clock.instant();
        Dialog.Plan plan = dialog.route(scope, state, message, now, answers.canClassify());
        boolean skip = plan.view() == Dialog.View.SKIP;
        String status = skip ? "SKIPPED" : "PREPARED";
        int id = db.sql("""
                INSERT INTO inbound_event(scope,message_id,route,created_at,status)
                VALUES (:scope,:mid,CAST(:route AS jsonb),:now,:status) RETURNING delivery_id
                """).param("scope", scope).param("mid", message.id()).param("route", json.writeValueAsString(plan))
                .param("now", now.atOffset(ZoneOffset.UTC)).param("status", status).query(Integer.class).single();
        if (!skip && !plan.classification()) {
            saveState(scope, plan.state());
        }
        return new Prepared(id, plan, status, false, now);
    }

    private Prepared classify(String scope, VkMessage message, Prepared reservation) {
        var decision = claimGeneration(reservation)
                ? answers.classify(Dialog.classificationText(message), dialog.classificationTopics(reservation.plan)).orElse(null)
                : null;
        return tx.execute(ignored -> {
            lockState(scope);
            var current = findPrepared(scope, message.id()).orElseThrow();
            if (!current.status.equals("PREPARED") || !current.plan.classification()) {
                return current;
            }
            Dialog.Plan resolved = dialog.resolveClassification(scope, current.plan, decision, current.receivedAt);
            db.sql("UPDATE inbound_event SET route=CAST(:route AS jsonb) WHERE delivery_id=:id")
                    .param("route", json.writeValueAsString(resolved)).param("id", current.randomId).update();
            saveState(scope, resolved.state());
            return new Prepared(current.randomId, resolved, current.status, current.generationClaimed, current.receivedAt);
        });
    }

    private String lockState(String scope) {
        return db.sql("SELECT state::text FROM actor WHERE scope=:scope FOR UPDATE")
                .param("scope", scope).query(String.class).single();
    }

    private void saveState(String scope, Dialog.State state) {
        db.sql("UPDATE actor SET state=CAST(:state AS jsonb) WHERE scope=:scope")
                .param("scope", scope).param("state", json.writeValueAsString(state)).update();
    }

    private Optional<Prepared> findPrepared(String scope, long messageId) {
        return db.sql("""
                SELECT delivery_id,route::text,status,generation_claimed,created_at
                FROM inbound_event WHERE scope=:scope AND message_id=:mid
                """).param("scope", scope).param("mid", messageId).query((rs, row) ->
                new Prepared(rs.getInt(1), json.readValue(rs.getString(2), Dialog.Plan.class), rs.getString(3),
                        rs.getBoolean(4), rs.getObject(5, OffsetDateTime.class).toInstant())).optional();
    }

    private boolean claimGeneration(Prepared event) {
        return !event.generationClaimed && db.sql("""
                UPDATE inbound_event SET generation_claimed=true
                WHERE delivery_id=:id AND NOT generation_claimed AND status='PREPARED'
                """).param("id", event.randomId).update() == 1;
    }

    private Generator.Result generate(Prepared event) {
        if (!event.plan.generation()) {
            return null;
        }
        Cached cached = pendingAnswers.get(event.randomId);
        if (cached != null && clock.instant().isBefore(cached.expires)) {
            return cached.result;
        }
        if (!claimGeneration(event)) {
            return null;
        }
        var result = answers.answer(dialog.fragments(event.plan), event.plan.terms(), event.plan.view() == Dialog.View.SIMPLE);
        if (pendingAnswers.size() < 64) {
            pendingAnswers.put(event.randomId, new Cached(clock.instant().plus(settings.contextTtl()), result));
        }
        return result;
    }

    private static String deliver(long peer, int randomId, Reply reply, Sender sender) throws InterruptedException {
        for (int attempt = 1; ; attempt++) {
            try {
                sender.send(peer, randomId, reply);
                return "SENT";
            } catch (VkApi.Failure e) {
                log.warn("event=vk_send status={} attempt={}", e.code, attempt);
                if (!e.retryable) {
                    return "FAILED";
                }
                if (attempt == 3) {
                    throw e;
                }
                Thread.sleep(ThreadLocalRandom.current().nextLong(250L, 500L) * attempt);
            }
        }
    }

    public String checkpoint(long group) {
        return db.sql("SELECT ts FROM vk_checkpoint WHERE group_id=:group")
                .param("group", group).query(String.class).optional().orElse(null);
    }

    public void checkpoint(long group, String ts, boolean gap) {
        tx.executeWithoutResult(ignored -> {
            if (gap) {
                db.sql("UPDATE inbound_event SET status='EXPIRED' WHERE status='PREPARED' AND scope LIKE :scope")
                        .param("scope", group + ":%").update();
            }
            db.sql("""
                    INSERT INTO vk_checkpoint(group_id,ts,gaps) VALUES (:group,:ts,:gap)
                    ON CONFLICT (group_id) DO UPDATE SET ts=excluded.ts,gaps=vk_checkpoint.gaps+excluded.gaps
                    """).param("group", group).param("ts", ts).param("gap", gap ? 1 : 0).update();
        });
    }

    @Scheduled(fixedDelay = 600_000)
    void expire() {
        Instant now = clock.instant();
        pendingAnswers.values().removeIf(value -> !now.isBefore(value.expires));
        try {
            db.sql("DELETE FROM inbound_event WHERE created_at<:cutoff AND status<>'PREPARED'")
                    .param("cutoff", now.minus(settings.eventRetention()).atOffset(ZoneOffset.UTC)).update();
        } catch (RuntimeException e) {
            log.warn("event=event_cleanup status=database_error");
        }
    }

    private String pseudonym(long group, long peer) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            byte[] hash = mac.doFinal((group + ":" + settings.mode() + ":" + peer).getBytes(StandardCharsets.UTF_8));
            return group + ":" + HexFormat.of().formatHex(hash);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("HMAC unavailable", ex);
        }
    }
}
