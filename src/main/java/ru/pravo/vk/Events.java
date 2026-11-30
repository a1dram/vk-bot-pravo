package ru.pravo.vk;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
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
    private record Prepared(int randomId, Dialog.Plan plan, String status, boolean generationClaimed) {}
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
        var prepared = tx.execute(ignored -> prepare(scope, message));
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
        String previous = db.sql("SELECT state::text FROM actor WHERE scope=:scope FOR UPDATE")
                .param("scope", scope).query(String.class).single();
        var existing = db.sql("""
                SELECT delivery_id,route::text,status,generation_claimed FROM inbound_event WHERE scope=:scope AND message_id=:mid
                """).param("scope", scope).param("mid", message.id()).query((rs, row) ->
                new Prepared(rs.getInt(1), json.readValue(rs.getString(2), Dialog.Plan.class), rs.getString(3), rs.getBoolean(4))).optional();
        if (existing.isPresent()) {
            return existing.get();
        }
        if (db.sql("SELECT EXISTS(SELECT 1 FROM inbound_event WHERE scope=:scope AND status='PREPARED')")
                .param("scope", scope).query(Boolean.class).single()) {
            throw new IllegalStateException("Earlier VK message is still prepared");
        }
        Dialog.State state = previous.equals("{}") ? Dialog.State.begin() : json.readValue(previous, Dialog.State.class);
        Instant now = clock.instant();
        Dialog.Plan plan = dialog.route(scope, state, message, now);
        int id = db.sql("""
                INSERT INTO inbound_event(scope,message_id,route,created_at)
                VALUES (:scope,:mid,CAST(:route AS jsonb),:now) RETURNING delivery_id
                """).param("scope", scope).param("mid", message.id()).param("route", json.writeValueAsString(plan))
                .param("now", now.atOffset(ZoneOffset.UTC)).query(Integer.class).single();
        db.sql("UPDATE actor SET state=CAST(:state AS jsonb) WHERE scope=:scope")
                .param("scope", scope).param("state", json.writeValueAsString(plan.state())).update();
        return new Prepared(id, plan, "PREPARED", false);
    }

    private Generator.Result generate(Prepared event) {
        if (!event.plan.generation()) {
            return null;
        }
        Cached cached = pendingAnswers.get(event.randomId);
        if (cached != null && clock.instant().isBefore(cached.expires)) {
            return cached.result;
        }
        if (event.generationClaimed || db.sql("""
                UPDATE inbound_event SET generation_claimed=true
                WHERE delivery_id=:id AND NOT generation_claimed AND status='PREPARED'
                """).param("id", event.randomId).update() == 0) {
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
