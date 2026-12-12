package ru.pravo.reporting;

import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Report {
    private static final ZoneId MOSCOW = ZoneId.of("Europe/Moscow");
    private static final Map<String, String> LABELS = Map.ofEntries(Map.entry("first", "Первая подработка"),
            Map.entry("employer", "Проверка работодателя"), Map.entry("drop", "Дропперство"),
            Map.entry("courier", "Вербовка курьеров"), Map.entry("rights", "Возраст и права"),
            Map.entry("hours", "Рабочее время"), Map.entry("pay", "Оплата и нарушения"),
            Map.entry("responsibility", "Правовая ответственность"), Map.entry("contacts", "Куда обратиться"),
            Map.entry("orphans", "Поддержка выпускников"), Map.entry("unknown", "Тема не определена"));
    private static final String NO_DATA = "Нет данных";

    private final JdbcClient db;
    private final Clock clock;

    public Report(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<List<String>> rows(LocalDate from, LocalDate to) {
        if (!from.isBefore(to)) {
            throw new IllegalArgumentException("Expected from < to");
        }
        var start = from.atStartOfDay(MOSCOW).toOffsetDateTime();
        var end = to.atStartOfDay(MOSCOW).toOffsetDateTime();
        var asOf = clock.instant();
        var cutoff = asOf.minus(Visits.IDLE).atOffset(ZoneOffset.UTC);

        List<List<String>> out = new ArrayList<>();
        out.add(List.of("Раздел", "Показатель", "Значение"));
        row(out, "Период", "С (включительно, Москва)", from);
        row(out, "Период", "До (исключительно, Москва)", to);
        row(out, "Период", "Время выгрузки (UTC)", asOf);
        var visitStats = db.sql("""
                SELECT count(DISTINCT v.scope) users, count(*) visits,
                  count(*) FILTER (WHERE EXISTS (SELECT 1 FROM visit earlier
                      WHERE earlier.scope=v.scope AND earlier.id<v.id)) repeats,
                  count(*) FILTER (WHERE ended_at IS NOT NULL) completed,
                  count(*) FILTER (WHERE ended_at IS NULL AND last_at<=:cutoff) abandoned,
                  count(*) FILTER (WHERE ended_at IS NULL AND last_at>:cutoff) active,
                  avg(EXTRACT(EPOCH FROM (COALESCE(ended_at,last_at)-started_at)))
                      FILTER (WHERE ended_at IS NOT NULL OR last_at<=:cutoff) duration,
                  count(*) FILTER (WHERE EXISTS (SELECT 1 FROM metric m WHERE m.visit_id=v.id AND m.kind='guidance'
                      AND m.occurred_at<=v.started_at+interval '5 minutes')) in_five
                FROM visit v WHERE v.started_at>=:start AND v.started_at<:end
                """).param("cutoff", cutoff).param("start", start).param("end", end).query().singleRow();
        row(out, "Посещения", "Уникальные пользователи", visitStats.get("users"));
        row(out, "Посещения", "Всего", visitStats.get("visits"));
        row(out, "Посещения", "Повторные визиты", visitStats.get("repeats"));
        row(out, "Посещения", "Завершённые", visitStats.get("completed"));
        row(out, "Посещения", "Незавершённые", visitStats.get("abandoned"));
        row(out, "Посещения", "Активные", visitStats.get("active"));
        row(out, "Посещения", "Средняя длительность закрытых и истёкших, секунд", rounded((BigDecimal) visitStats.get("duration")));
        row(out, "Посещения", "Получили памятку или контакты за 5 минут", visitStats.get("in_five"));

        var groups = db.sql("""
                SELECT kind,category,count(*) total FROM metric
                WHERE occurred_at>=:start AND occurred_at<:end AND kind<>'guidance'
                GROUP BY kind,category ORDER BY kind,total DESC,category
                """).param("start", start).param("end", end).query().listOfRows();
        long ai = 0;
        long contacts = 0;
        for (var m : groups) {
            long total = (long) m.get("total");
            switch ((String) m.get("kind")) {
                case "ai" -> ai += total;
                case "contacts" -> contacts += total;
                case "topic" -> row(out, "Темы", label(m), total);
                case "question" -> row(out, "Частые вопросы", label(m), total);
                case "unhandled" -> row(out, "Необработанные вопросы", label(m), total);
                default -> throw new IllegalStateException("Unknown report metric");
            }
        }
        row(out, "Действия", "Обращения к ИИ", ai);
        row(out, "Действия", "Переходы к контактам", contacts);
        var ratings = db.sql("""
                SELECT count(*) received, count(*) FILTER (WHERE feedback='positive') positive,
                    count(*) FILTER (WHERE feedback='partial') partial, count(*) FILTER (WHERE feedback='negative') negative
                FROM visit WHERE feedback_at>=:start AND feedback_at<:end
                """).param("start", start).param("end", end).query().singleRow();
        long received = (long) ratings.get("received");
        row(out, "Отзывы", "Всего", received);
        row(out, "Отзывы", "Полезно", ratings.get("positive"));
        row(out, "Отзывы", "Частично", ratings.get("partial"));
        row(out, "Отзывы", "Не помогло", ratings.get("negative"));
        row(out, "Отзывы", "Положительные, %", received == 0 ? NO_DATA : rounded(percent((long) ratings.get("positive"), received)));

        var results = db.sql("""
                WITH first AS (
                    SELECT DISTINCT ON (scope,kind,set_version) scope,kind,set_version,content_version,total,score,finished_at
                    FROM quiz_attempt WHERE finished_at IS NOT NULL ORDER BY scope,kind,set_version,finished_at,id
                ), pairs AS (
                    SELECT b.scope,a.set_version,a.finished_at,100.0*b.score/b.total baseline,100.0*a.score/a.total final,
                        COALESCE(jsonb_typeof(c.document->'quiz'->'finalQuestions')='array',false) different_forms
                    FROM first b JOIN first a ON b.scope=a.scope AND b.set_version=a.set_version
                    JOIN content_version c ON c.version=b.content_version
                    WHERE b.kind='before' AND a.kind='after' AND b.finished_at<=a.finished_at
                ), first_pairs AS (
                    SELECT DISTINCT ON (scope,different_forms) * FROM pairs ORDER BY scope,different_forms,finished_at,set_version
                )
                SELECT count(*) FILTER (WHERE NOT different_forms) pairs,
                    avg(baseline) FILTER (WHERE NOT different_forms) baseline,
                    avg(final) FILTER (WHERE NOT different_forms) final,
                    count(*) FILTER (WHERE different_forms) level_pairs,
                    avg(baseline) FILTER (WHERE different_forms) level_baseline,
                    avg(final) FILTER (WHERE different_forms) level_final
                FROM first_pairs WHERE finished_at>=:start AND finished_at<:end
                """).param("start", start).param("end", end).query().singleRow();
        BigDecimal baseline = (BigDecimal) results.get("baseline");
        BigDecimal finalScore = (BigDecimal) results.get("final");
        BigDecimal delta = baseline == null ? null : finalScore.subtract(baseline);
        row(out, "Тесты", "Сопоставимых пар", results.get("pairs"));
        row(out, "Тесты", "Средний результат до, %", rounded(baseline));
        row(out, "Тесты", "Средний результат после, %", rounded(finalScore));
        row(out, "Тесты", "Изменение, процентных пунктов", rounded(delta));
        row(out, "Тесты", "Относительный рост, %", delta == null || baseline.signum() == 0
                ? NO_DATA : rounded(delta.movePointRight(2).divide(baseline, 2, RoundingMode.HALF_UP)));
        row(out, "Тесты разных уровней", "Завершили оба теста", results.get("level_pairs"));
        row(out, "Тесты разных уровней", "Средний результат входного, %", rounded((BigDecimal) results.get("level_baseline")));
        row(out, "Тесты разных уровней", "Средний результат итогового, %", rounded((BigDecimal) results.get("level_final")));
        return out;
    }

    private static String label(Map<String, Object> row) {
        return LABELS.getOrDefault(row.get("category"), LABELS.get("unknown"));
    }

    private static BigDecimal percent(long part, long total) {
        return BigDecimal.valueOf(part).movePointRight(2).divide(BigDecimal.valueOf(total), 2, RoundingMode.HALF_UP);
    }

    private static String rounded(BigDecimal number) {
        return number == null ? NO_DATA : number.setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    private static void row(List<List<String>> rows, String section, String label, Object value) {
        rows.add(List.of(section, label, String.valueOf(value)));
    }

    public static void write(List<List<String>> rows, Writer writer) throws IOException {
        writer.write('\ufeff');
        for (var row : rows) {
            writer.write(String.join(",", row.stream().map(Report::cell).toList()));
            writer.write("\r\n");
        }
    }

    static String cell(String text) {
        String check = text.stripLeading();
        if (!check.isEmpty() && ("=+-@".indexOf(check.charAt(0)) >= 0 && !check.matches("-?[0-9]+(?:\\.[0-9]+)?")
                || text.startsWith("\t") || text.startsWith("\r") || text.startsWith("\n"))) {
            text = "'" + text;
        }
        return "\"" + text.replace("\"", "\"\"") + "\"";
    }
}
