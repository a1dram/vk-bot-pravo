package ru.pravo.vk;

import jakarta.annotation.PreDestroy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import ru.pravo.config.Settings;

@Component
@Order(10)
public class LongPoll implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(LongPoll.class);
    private static final int LANES = 4;
    private final VkApi api;
    private final Events events;
    private final Settings.Vk settings;
    private final DataSource dataSource;
    private Thread listener;
    private ExecutorService workers;

    public LongPoll(VkApi api, Events events, Settings settings, DataSource dataSource) {
        this.api = api;
        this.events = events;
        this.settings = settings.vk();
        this.dataSource = dataSource;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!settings.enabled() || args.containsOption("import-content") || args.containsOption("export-report")) {
            return;
        }
        workers = new ThreadPoolExecutor(LANES, LANES, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(LANES),
                Thread.ofPlatform().name("vk-worker-", 0).factory());
        listener = Thread.ofPlatform().name("vk-long-poll").start(this::listen);
    }

    private void listen() {
        int failures = 0;
        while (!Thread.currentThread().isInterrupted()) {
            try (Connection lock = dataSource.getConnection()) {
                if (takeLock(lock)) {
                    try {
                        process(lock);
                    } finally {
                        releaseLock(lock);
                    }
                } else {
                    log.warn("event=vk_poll status=already_active");
                    Thread.sleep(5000);
                }
                failures = 0;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (SQLException | RuntimeException e) {
                log.warn("event=vk_listener status={}", code(e));
                try {
                    backoff(++failures);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void process(Connection lock) throws SQLException, InterruptedException {
        var server = api.server();
        long group = settings.groupId();
        String position = events.checkpoint(group);
        if (position == null) {
            position = server.ts();
            events.checkpoint(group, position, false);
        }
        int failures = 0;
        boolean ready = false;
        while (!Thread.currentThread().isInterrupted() && lock.isValid(2)) {
            try {
                var batch = api.poll(server, position);
                if (batch.failure() == 2 || batch.failure() == 3) {
                    server = api.server();
                }
                var cursor = next(position, server.ts(), batch);
                if (batch.failure() == 0) {
                    handleBatch(batch, group);
                }
                if (batch.failure() != 2) {
                    events.checkpoint(group, cursor.position, cursor.gap);
                }
                if (cursor.gap) {
                    log.warn("event=vk_poll status=position_lost reason={}", batch.failure());
                }
                if (!ready && batch.failure() == 0) {
                    log.info("event=vk_poll status=ready");
                    ready = true;
                }
                position = cursor.position;
                failures = 0;
            } catch (VkApi.Failure e) {
                ready = false;
                log.warn("event=vk_poll status={}", e.code);
                if (!e.retryable) {
                    throw e;
                }
                backoff(++failures);
            } catch (RuntimeException | ExecutionException e) {
                ready = false;
                Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
                log.warn("event=vk_batch status={} at={}", code(cause), source(cause));
                backoff(++failures);
            }
        }
    }

    record Cursor(String position, boolean gap) {}

    static Cursor next(String current, String fresh, VkApi.Batch batch) {
        return switch (batch.failure()) {
            case 0 -> new Cursor(batch.ts(), false);
            case 1 -> new Cursor(batch.ts(), true);
            case 2 -> new Cursor(current, false);
            case 3 -> new Cursor(fresh, true);
            default -> throw new IllegalArgumentException("Invalid Long Poll code");
        };
    }

    private void handleBatch(VkApi.Batch batch, long group) throws InterruptedException, ExecutionException {
        List<List<VkMessage>> lanes = new ArrayList<>();
        for (int i = 0; i < LANES; i++) {
            lanes.add(new ArrayList<>());
        }
        for (var event : batch.updates()) {
            try {
                VkMessage.parse(event, group).ifPresent(message ->
                        lanes.get(Math.floorMod(Long.hashCode(message.peer()), LANES)).add(message));
            } catch (RuntimeException ex) {
                log.warn("event=vk_parse status=invalid");
            }
        }
        List<Future<Void>> results = workers.invokeAll(lanes.stream().filter(lane -> !lane.isEmpty())
                .<java.util.concurrent.Callable<Void>>map(lane -> () -> {
                    for (var message : lane) {
                        events.handle(group, message, api::send);
                    }
                    return null;
                }).toList());
        for (var result : results) {
            result.get();
        }
    }

    private boolean takeLock(Connection conn) throws SQLException {
        try (var statement = conn.prepareStatement("SELECT pg_try_advisory_lock(1464556971, ?)")) {
            statement.setInt(1, Math.toIntExact(settings.groupId()));
            try (var rows = statement.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }

    private void releaseLock(Connection conn) throws SQLException {
        try (var statement = conn.prepareStatement("SELECT pg_advisory_unlock(1464556971, ?)")) {
            statement.setInt(1, Math.toIntExact(settings.groupId()));
            statement.execute();
        } catch (SQLException e) {
            conn.abort(Runnable::run);
            throw e;
        }
    }

    private static String code(Throwable error) {
        return error instanceof VkApi.Failure failure ? failure.code : error.getClass().getSimpleName();
    }

    private static String source(Throwable error) {
        return Arrays.stream(error.getStackTrace())
                .filter(frame -> frame.getClassName().startsWith("ru.pravo."))
                .findFirst()
                .map(frame -> frame.getClassName() + "." + frame.getMethodName() + ":" + frame.getLineNumber())
                .orElse("external");
    }

    private static void backoff(int failures) throws InterruptedException {
        long delay = Math.min(20_000, 500L << Math.min(failures - 1, 6));
        Thread.sleep(delay + ThreadLocalRandom.current().nextLong(delay / 2 + 1));
    }

    @PreDestroy
    void stop() throws InterruptedException {
        if (listener != null) {
            listener.interrupt();
            workers.shutdownNow();
            listener.join(5000);
            workers.awaitTermination(5, TimeUnit.SECONDS);
        }
    }
}
