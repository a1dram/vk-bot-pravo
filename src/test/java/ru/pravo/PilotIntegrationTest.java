package ru.pravo;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.io.StringWriter;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import ru.pravo.ai.Answers;
import ru.pravo.ai.Generator;
import ru.pravo.dialog.Dialog;
import ru.pravo.knowledge.Knowledge;
import ru.pravo.quiz.Quizzes;
import ru.pravo.reporting.Report;
import ru.pravo.reporting.Visits;
import ru.pravo.vk.Events;
import ru.pravo.vk.Reply;
import ru.pravo.vk.VkMessage;
import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ExtendWith(OutputCaptureExtension.class)
class PilotIntegrationTest {
    @Container
    static final PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18.4");
    private static final Instant START = Instant.parse("2026-12-12T12:00:00Z");
    private static final long GROUP = 59;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }

    @TestConfiguration
    static class TestTime {
        @Bean
        @Primary
        MutableClock testClock() { return new MutableClock(); }
    }

    static class MutableClock extends Clock {
        final AtomicReference<Instant> now = new AtomicReference<>(START);
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now.get(), zone); }
        @Override public Instant instant() { return now.get(); }
    }

    @Autowired Events events;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;
    @Autowired Knowledge knowledge;
    @Autowired Report report;
    @Autowired Answers answers;
    @Autowired MutableClock clock;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired ru.pravo.config.Settings settings;
    @Autowired Dialog dialog;
    @Autowired Visits visits;

    @BeforeEach
    void resetFixture() {
        clock.now.set(START);
        db.sql("TRUNCATE metric, quiz_attempt, inbound_event, visit, actor, vk_checkpoint RESTART IDENTITY").update();
    }

    @Test
    void followsNavigationAgeSourcesVacancyContactsAndFallback(CapturedOutput logs) throws Exception {
        var chat = new Chat(887700011L);
        assertThat(chat.say("  НАЧАТЬ ").text()).contains(Dialog.WARNING, "Я правовой помощник «Право доступно каждому»");
        assertThat(chat.press("first").text()).contains("трудового договора", "https://");
        assertThat(chat.press("simple").text()).contains("Попроси трудовой договор", "Источник:");
        chat.say("в меню");
        chat.press("rights");
        assertThat(chat.press("age_rules").text()).contains("Сколько тебе полных лет");
        assertThat(chat.say("15").text()).contains("общее образование", "Источник:");
        chat.say("в меню");
        chat.press("rights");
        assertThat(chat.press("hours").text()).contains("Сколько тебе полных лет");
        assertThat(chat.say("15").text()).contains("5 ч за смену", "2,5 ч за смену");
        chat.say("в меню");
        Reply employer = chat.press("employer");
        String title = "Как проверить работодателя и вакансию";
        assertThat(employer.text()).startsWith(title + "\n\n").contains("ФНС");
        assertThat(employer.bold()).containsExactly(new Reply.Bold(0, title.length()));
        chat.press("vacancy");
        assertThat(chat.say("https://example.test/abc").text()).contains("Вставь текст");
        assertThat(chat.send("", null, true).text()).contains("Скриншот");
        String vacancy = "Внеси залог за форму, нужно принимать переводы, потом передай код из смс.";
        Reply assessmentReply = chat.say(vacancy);
        String assessment = assessmentReply.text();
        assertThat(assessment).contains("внести залог", "принимать, пересылать", "Просят предоставить карту",
                "Банк России", "Куда обратиться").doesNotContain("мошеннический работодатель");
        assertThat(assessmentReply.bold()).extracting(heading -> assessment.substring(heading.start(), heading.end()))
                .contains(title);
        chat.say("проверить вакансию");
        assertThat(chat.say("Промоутер на выходные. Оформляем договор. Не нужно принимать переводы.").text())
                .contains("не нашёл явных признаков", "Проверь компанию").doesNotContain("Просят принимать");
        assertThat(chat.say("специалист").text()).contains("Анна Помогает", "112", "Онлайнинспекция");
        assertThat(chat.say("Мне не заплатили за смену").text()).contains("инспекц", "Источник:");
        assertThat(chat.say("😎").text()).contains("Пришли текст");
        assertThat(chat.say("квантепуз").text()).contains("Не разобрал");
        assertThat(chat.say("зумбройды").text()).contains("не удалось подобрать");
        assertThat(chat.say("какой рецепт борща").text()).contains("Я отвечаю на вопросы");
        String sensitive = "Имя Иванов, телефон: +7 999 334 22 17 VK_ID=887700011 ZXCV_UNIQUE_CHECK_092";
        assertThat(chat.say(sensitive).text()).contains("Переформулируй");
        String stored = db.sql("SELECT string_agg(route::text,' ') FROM inbound_event").query(String.class).single();
        assertThat(stored + logs.getAll()).doesNotContain("887700011", "ZXCV_UNIQUE_CHECK_092", "Иванов", "334 22 17", vacancy);
    }

    @Test
    void deduplicatesAcrossRestartAndUsesTheSameRandomIdAfterAmbiguousSend() throws Exception {
        var message = new VkMessage(200, 1, "начать", null, false);
        List<Integer> ids = new ArrayList<>();
        assertThatThrownBy(() -> events.handle(GROUP, message, (peer, id, reply) -> {
            ids.add(id);
            throw new IllegalStateException("simulated crash after send");
        })).hasMessage("simulated crash after send");
        assertThat(count("visit")).isEqualTo(1);
        assertThat(db.sql("SELECT status FROM inbound_event").query(String.class).single()).isEqualTo("PREPARED");
        assertThatThrownBy(() -> events.handle(GROUP, new VkMessage(200, 2, "завершить", null, false),
                (peer, id, reply) -> fail("Later transition passed a prepared message"))).hasMessage("Earlier VK message is still prepared");

        Events restarted = new Events(db, tx, json, clock, settings, dialog, answers, visits);
        restarted.handle(GROUP, message, (peer, id, reply) -> ids.add(id));
        restarted.handle(GROUP, message, (peer, id, reply) -> fail("Duplicate was sent"));
        assertThat(ids).hasSize(2).allMatch(ids.getFirst()::equals);
        assertThat(count("visit")).isEqualTo(1);
        assertThat(count("inbound_event")).isEqualTo(1);

        var second = new VkMessage(200, 2, "завершить", null, false);
        assertThatThrownBy(() -> restarted.handle(GROUP, second, (peer, id, reply) -> {
            throw new IllegalStateException("prepare another message");
        })).hasMessage("prepare another message");
        restarted.checkpoint(GROUP, "12", true);
        assertThat(restarted.checkpoint(GROUP)).isEqualTo("12");
        assertThat(db.sql("SELECT status FROM inbound_event WHERE message_id=2").query(String.class).single()).isEqualTo("EXPIRED");
        assertThat(db.sql("SELECT gaps FROM vk_checkpoint").query(Long.class).single()).isEqualTo(1);
    }

    @Test
    void classifiesUnmatchedQuestionsOnceAndKeepsOffTopicAndPrivateInputsOutOfGuidance(CapturedOutput logs) throws Exception {
        assertThat(knowledge.search("отмыв денег", null).materials()).isEmpty();
        Answers classifier = mock(Answers.class);
        when(classifier.canClassify()).thenReturn(true);
        when(classifier.classify(eq("отмыв денег"), anyMap()))
                .thenReturn(Optional.of(new Generator.TopicResult(Generator.TopicStatus.TOPIC, "drop")));
        when(classifier.classify(eq("почему небо синее"), anyMap()))
                .thenReturn(Optional.of(new Generator.TopicResult(Generator.TopicStatus.OUTSIDE, null)));
        Events handler = new Events(db, tx, json, clock, settings, dialog, classifier, visits);
        var message = new VkMessage(200, 1, "отмыв денег KontrollMarker42 999", null, false);
        List<Integer> ids = new ArrayList<>();
        assertThatThrownBy(() -> handler.handle(GROUP, message, (peer, id, reply) -> {
            assertThat(reply.text()).contains("Дропперство", "Источник:", "Банк России");
            ids.add(id);
            throw new IllegalStateException("simulated crash after send");
        })).hasMessage("simulated crash after send");
        Events restarted = new Events(db, tx, json, clock, settings, dialog, classifier, visits);
        restarted.handle(GROUP, message, (peer, id, reply) -> {
            ids.add(id);
            assertThat(reply.text()).contains("Дропперство", "Источник:");
        });
        assertThat(ids).containsExactly(ids.getFirst(), ids.getFirst());
        assertThat(db.sql("SELECT count(*) FROM metric WHERE kind='ai' AND category='drop'").query(Long.class).single()).isEqualTo(1);

        var chat = new Chat(201);
        chat.handler = restarted;
        assertThat(chat.say("Почему небо синее?").text()).contains("Я отвечаю на вопросы");
        assertThat(chat.say("какой рецепт борща").text()).contains("Я отвечаю на вопросы");
        assertThat(chat.say("Иван Иванов: отмыв денег").text()).contains("Переформулируй");
        assertThat(chat.say("Отмыв денег, мой номер +7 999 334 22 17").text()).contains("Переформулируй");
        verify(classifier).classify(eq("отмыв денег"), argThat(topics -> topics.containsKey("drop") && !topics.containsKey("unknown")));
        verify(classifier).classify(eq("почему небо синее"), anyMap());
        verify(classifier, times(2)).classify(anyString(), anyMap());
        verify(classifier, never()).answer(anyList(), anyList(), anyBoolean());
        String stored = db.sql("SELECT string_agg(route::text,' ') FROM inbound_event").query(String.class).single();
        assertThat(stored + logs.getAll()).doesNotContain("отмыв денег", "KontrollMarker42", "Иванов", "334 22 17");
    }

    @Test
    void distinguishesIntentFromWeakKeywordsAndKeepsAdviceForAnActiveRisk() throws Exception {
        var weak = knowledge.search("карта неба", null);
        assertThat(weak.materials()).extracting(Knowledge.Material::topic).contains("drop");
        assertThat(weak.exactTopic()).isFalse();
        assertThat(knowledge.search("мне не заплатили за смену", null).exactTopic()).isTrue();

        Answers classifier = mock(Answers.class);
        when(classifier.canClassify()).thenReturn(true);
        var outside = Optional.of(new Generator.TopicResult(Generator.TopicStatus.OUTSIDE, null));
        when(classifier.classify(eq("карта неба"), anyMap())).thenReturn(outside);
        when(classifier.classify(eq("как удалить закладки из браузера"), anyMap())).thenReturn(outside);
        when(classifier.classify(eq("какое наказание за дропперство"), anyMap()))
                .thenReturn(Optional.of(new Generator.TopicResult(Generator.TopicStatus.TOPIC, "responsibility")));
        when(classifier.classify(eq("короче как деньги получать"), anyMap()))
                .thenReturn(Optional.of(new Generator.TopicResult(Generator.TopicStatus.TOPIC, "first")));
        var chat = new Chat(203);
        chat.handler = new Events(db, tx, json, clock, settings, dialog, classifier, visits);
        assertThat(chat.say("Карта неба").text()).contains("Я отвечаю на вопросы");
        assertThat(chat.say("Как удалить закладки из браузера?").text()).contains("Я отвечаю на вопросы");
        assertThat(chat.say("Какое наказание за дропперство?").text()).contains("Правовая ответственность", "Источник:");
        assertThat(chat.say("короче как деньги получать").text()).contains("Первая подработка", "Источник:");
        assertThat(chat.say("Меня просят принимать переводы на мою карту").text()).contains("Дропперство", "Куда обратиться");
        assertThat(chat.say("Мне не заплатили за смену").text()).contains("Оплата", "Источник:");
        verify(classifier, times(4)).classify(anyString(), anyMap());
        verify(classifier).answer(anyList(), anyList(), eq(false));
    }

    @Test
    void slowGenerationInOneDialogDoesNotBlockAnotherDialog() throws Exception {
        var waiting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        Answers slowAnswers = org.mockito.Mockito.mock(Answers.class);
        org.mockito.Mockito.when(slowAnswers.answer(org.mockito.ArgumentMatchers.anyList(),
                org.mockito.ArgumentMatchers.anyList(), org.mockito.ArgumentMatchers.eq(false))).thenAnswer(invocation -> {
            waiting.countDown();
            assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            return new Generator.Result(Generator.Status.NO_ANSWER, "", List.of());
        });
        Events slowHandler = new Events(db, tx, json, clock, settings, dialog, slowAnswers, visits);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                var chat = new Chat(200);
                chat.handler = slowHandler;
                return chat.say("Нужен ли трудовой договор?");
            });
            try {
                assertThat(waiting.await(5, TimeUnit.SECONDS)).isTrue();
                var second = pool.submit(() -> new Chat(201).say("специалист"));
                assertThat(second.get(4, TimeUnit.SECONDS).text()).contains("куда обратиться", "Анна");
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS).text()).contains("подходящая памятка", "Источник:");
        }
        assertThat(count("visit")).isEqualTo(2);
    }

    @Test
    void burstsOfOldNavigationButtonsProduceOneReplyAndKeepTheNewKeyboard() throws Exception {
        var chat = new Chat(205);
        chat.say("начать");
        String oldRisks = chat.payload("risks");
        chat.say("в меню");
        Reply risks = chat.send("", oldRisks, false);
        assertThat(risks.text()).contains("опасной схеме");
        for (int repeat = 0; repeat < 4; repeat++) {
            assertThat(chat.send("", oldRisks, false)).isNull();
        }
        assertThat(chat.last).isSameAs(risks);
        assertThat(db.sql("SELECT count(*) FROM inbound_event WHERE status='SKIPPED'").query(Long.class).single()).isEqualTo(4);
        assertThat(chat.send("", "{}", false).revision()).isEqualTo(risks.revision());
        assertThat(chat.press("drop").text()).contains("Дропперство", "Источник:");
    }

    @Test
    void startsTheActiveQuizSetEvenWithAnUnfinishedOldAttempt() {
        var current = knowledge.active();
        var oldQuestions = current.quiz().questions().subList(0, 4).stream().map(q ->
                new Knowledge.Question(q.id(), q.text(), q.options(), q.answer(), null, null)).toList();
        var oldSet = new Knowledge.QuizSet("legacy-quiz-fixture", oldQuestions, null);
        var old = new Knowledge.Bundle("demo-legacy-quiz-fixture", true, current.sources(), current.contacts(),
                current.materials(), oldSet);
        db.sql("INSERT INTO content_version(version,fingerprint,demo,document) VALUES (:version,'fixture',true,CAST(:document AS jsonb))")
                .param("version", old.version()).param("document", json.writeValueAsString(old)).update();
        String scope = "quiz-upgrade-fixture";
        db.sql("INSERT INTO actor(scope) VALUES (:scope)").param("scope", scope).update();
        var quizzes = new Quizzes(db, knowledge);
        for (String kind : List.of("before", "after")) {
            long oldId = db.sql("""
                    INSERT INTO quiz_attempt(scope,kind,content_version,set_version,total,next_question)
                    VALUES (:scope,:kind,:version,:set,4,3) RETURNING id
                    """).param("scope", scope).param("kind", kind).param("version", old.version()).param("set", oldSet.version())
                    .query(Long.class).single();
            var attempt = quizzes.open(scope, kind);
            assertThat(attempt.id()).isNotEqualTo(oldId);
            assertThat(attempt.version()).isEqualTo(current.version());
            assertThat(attempt.next()).isZero();
            assertThat(attempt.total()).isEqualTo(8);
            assertThat(quizzes.open(scope, kind)).isEqualTo(attempt);
            assertThat(quizzes.answer(scope, oldId, 3, oldQuestions.get(3).answer(), START)).isEmpty();
        }
    }

    @Test
    void resumesQuizzesIgnoresOldButtonsExplainsMistakesAndExportsScoresByLevel() throws Exception {
        var chat = new Chat(24680);
        chat.say("начать");
        chat.say("тестирование");
        assertThat(chat.press("before").text()).contains("Вопрос 1 из 8", "перед первой официальной сменой");
        String previousButton = chat.payload("answer_contract");
        chat.press("answer_contract");
        Reply nextQuestion = chat.last;
        assertThat(chat.send("", previousButton, false)).isNull();
        assertThat(chat.last).isSameAs(nextQuestion);
        chat.handler = new Events(db, tx, json, clock, settings, dialog, answers, visits);
        chat.say("тестирование");
        assertThat(chat.press("before").text()).contains("Вопрос 2");
        chat.press("answer_share");
        chat.press("answer_inspect");
        chat.press("answer_same");
        chat.press("answer_registry");
        chat.press("answer_employer");
        chat.press("answer_refuse");
        assertThat(chat.press("answer_housing").text()).contains("6 из 8", "Разбор ошибок",
                "2. За вознаграждение", "Правильный ответ — «Отказаться и не передавать»", "Через твою карту",
                "4. Почему для расчёта", "допустимое время сокращается")
                .doesNotContain("1. Что лучше попросить");
        assertThat(chat.press("after").text()).contains("Вопрос 1 из 8", "неделю испытания");
        chat.press("answer_three");
        chat.press("answer_holiday");
        chat.press("answer_day");
        chat.press("answer_neither");
        chat.press("answer_bank");
        chat.press("answer_complicity");
        chat.press("answer_secure");
        assertThat(chat.press("answer_at_23").text()).contains("7 из 8", "Разбор ошибок",
                "2. Тебе 15", "«2,5 ч за смену и 12 ч в неделю»", "Ограничения на каникулы выше.")
                .doesNotContain("1. Тебе 16");
        chat.say("оператор");
        clock.now.set(START.plusSeconds(60));
        chat.say("завершить");
        chat.press("feedback");
        assertThat(chat.press("rate_positive").text()).contains("отзыв принят");
        chat.press("feedback");
        assertThat(chat.press("rate_negative").text()).contains("уже принят");
        clock.now.set(START.plusSeconds(3700));
        chat.say("в меню");
        clock.now.set(START.plusSeconds(6000));
        new Chat(1234).say("в меню");
        var day = LocalDate.ofInstant(START, java.time.ZoneOffset.UTC);
        var rows = report.rows(day, day.plusDays(1));
        assertThat(rows).contains(List.of("Посещения", "Уникальные пользователи", "2"),
                List.of("Посещения", "Всего", "3"), List.of("Посещения", "Повторные визиты", "1"),
                List.of("Посещения", "Завершённые", "1"), List.of("Посещения", "Незавершённые", "1"),
                List.of("Посещения", "Активные", "1"), List.of("Посещения", "Получили памятку или контакты за 5 минут", "1"),
                List.of("Отзывы", "Положительные, %", "100"), List.of("Тесты", "Сопоставимых пар", "0"),
                List.of("Тесты", "Относительный рост, %", "Нет данных"),
                List.of("Тесты разных уровней", "Завершили оба теста", "1"),
                List.of("Тесты разных уровней", "Средний результат входного, %", "75"),
                List.of("Тесты разных уровней", "Средний результат итогового, %", "87.5"));
        StringWriter csv = new StringWriter();
        Report.write(rows, csv);
        assertThat(csv.toString()).startsWith("\ufeff\"Раздел\",\"Показатель\",\"Значение\"\r\n")
                .doesNotContain("24680", "scope", "answer_contract");
        assertThat(report.rows(LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-02")))
                .contains(List.of("Отзывы", "Положительные, %", "Нет данных"));
    }

    @Test
    void repeatsImportAndKeepsCurrentBundleWhenAValidationFails() throws Exception {
        byte[] source;
        try (var input = getClass().getResourceAsStream("/content/starter.json")) {
            source = input.readAllBytes();
        }
        String version = knowledge.importDocument(source);
        assertThat(knowledge.importDocument(source)).isEqualTo(version);
        var invalid = (tools.jackson.databind.node.ObjectNode) json.readTree(source);
        invalid.put("version", "broken-version");
        invalid.withArray("materials").remove(0);
        assertThatThrownBy(() -> knowledge.importDocument(json.writeValueAsBytes(invalid)))
                .hasMessageContaining("missing required topics");
        assertThat(db.sql("SELECT version FROM content_version WHERE active AND NOT demo").query(String.class).single()).isEqualTo(version);
        assertThat(knowledge.active().demo()).isTrue();
        assertThat(knowledge.search("работа'; DROP TABLE material; ---", null).bundle().demo()).isTrue();
        assertThat(count("material")).isGreaterThan(0);
    }

    @Test
    void retrievesExpectedSourcesForReferenceQuestionsAndUsesOnlyGroundedAnswers() throws Exception {
        try (var stream = getClass().getResourceAsStream("/legal-reference.json")) {
            var cases = json.readTree(stream);
            assertThat(cases.size()).isGreaterThanOrEqualTo(20);
            for (var item : cases) {
                String question = item.path("question").asString();
                Integer age = item.hasNonNull("age") ? item.path("age").asInt() : null;
                var search = knowledge.search(question, age);
                if (item.hasNonNull("clarify")) {
                    assertThat(search.ageTopic()).as(question).isEqualTo(item.path("clarify").asString());
                } else if (item.hasNonNull("material")) {
                    assertThat(search.materials()).as(question).isNotEmpty();
                    assertThat(search.materials().getFirst().id()).as(question).isEqualTo(item.path("material").asString());
                    boolean simple = item.path("simple").asBoolean(false);
                    Generator.Result result = answers.answer(search.materials(), Answers.safeTerms(question), simple);
                    assertThat(Answers.valid(result, search.materials(), simple)).as(question).isTrue();
                    assertThat(result.fragmentIds()).as(question).containsExactly(item.path("material").asString());
                    assertThat(result.text()).as(question).contains(item.path("contains").asString());
                } else {
                    assertThat(search.materials()).as(question).isEmpty();
                }
            }
        }
    }

    private long count(String table) {
        return db.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }

    private class Chat {
        private final long peer;
        private long counter;
        private Reply last;
        private Events handler = events;

        Chat(long peer) { this.peer = peer; }

        Reply say(String text) throws InterruptedException { return send(text, null, false); }

        String payload(String action) {
            assertThat(last.buttons()).extracting(Reply.Button::action).contains(action);
            return json.writeValueAsString(Map.of("a", action, "r", last.revision()));
        }

        Reply press(String action) throws InterruptedException { return send("", payload(action), false); }

        Reply send(String text, String payload, boolean file) throws InterruptedException {
            Reply previous = last;
            handler.handle(GROUP, new VkMessage(peer, ++counter, text, payload, file), (user, id, reply) -> last = reply);
            return last == previous ? null : last;
        }
    }
}
