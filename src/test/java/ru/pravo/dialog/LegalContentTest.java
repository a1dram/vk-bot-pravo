package ru.pravo.dialog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import ru.pravo.knowledge.Knowledge;
import ru.pravo.knowledge.Knowledge.Bundle;
import ru.pravo.knowledge.Knowledge.QuizSet;
import ru.pravo.quiz.Quizzes;
import ru.pravo.reporting.Visits;
import ru.pravo.vk.Reply;
import ru.pravo.vk.VkMessage;
import tools.jackson.databind.json.JsonMapper;

class LegalContentTest {
    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");
    private final JsonMapper json = JsonMapper.builder().build();
    private final Knowledge knowledge = mock(Knowledge.class);
    private final Dialog dialog = new Dialog(knowledge, null, mock(Visits.class), json);
    private Dialog.State state = Dialog.State.begin();
    private Reply reply;

    @Test
    void startButtonWelcomesOnFirstAndRepeatPresses() {
        String vkStart = "{\"command\":\"start\"}";
        assertThat(send("Начать", vkStart).text()).startsWith("Привет! Я правовой помощник «Право Помогает».")
                .contains("первой подработкой", "трудовыми правами", Dialog.WARNING).doesNotContain("Эта кнопка недоступна");
        assertLastRow("Помощь", "Ещё");

        press("ask");
        assertThat(send("", vkStart).text()).startsWith("Привет!");
        assertLastRow("Помощь", "Ещё");

        press("ask");
        assertThat(send("  НАЧАТЬ  ", "{}").text()).startsWith("Привет!");
        assertLastRow("Помощь", "Ещё");
    }

    @Test
    void startCommandMustMatchTheWholeMessage() {
        when(knowledge.search("начать бизнес", null)).thenReturn(new Knowledge.Search(null, List.of(), null, false));

        send("Начать", null);
        assertThat(send("Начать бизнес", null).text()).startsWith("Не разобрал вопрос.");
        assertThat(state.page()).isEqualTo(Dialog.Page.ASK);
    }

    @Test
    void blocksNamesAndAddressesBeforeSearchingMaterials() {
        for (String message : List.of("Иван Примеров работал без договора", "Я работаю на ул. Тестовая 15")) {
            assertThat(send(message, null).text()).contains("Переформулируй вопрос без имени");
        }
        verifyNoInteractions(knowledge);
    }

    @Test
    void preservesTheOldQuizFormatAndQuestions() {
        String oldQuiz = """
                {"version":"legacy","questions":[{"id":"test","text":"Вопрос","options":[
                {"id":"a","text":"Ответ A"},{"id":"b","text":"Ответ Б"}],"answer":"a"}]}
                """;
        var parsed = json.readValue(oldQuiz, QuizSet.class);
        assertThat(parsed.questionsFor("after")).isEqualTo(parsed.questionsFor("before"));
        assertThat(json.readTree(json.writeValueAsString(parsed))).isEqualTo(json.readTree(oldQuiz));
    }

    @Test
    void showsTheCorrectAnswerForEachMistakeWithoutCuttingOffTheResult() throws Exception {
        QuizSet quiz;
        try (var stream = getClass().getResourceAsStream("/content/starter.json")) {
            quiz = json.readValue(stream, Bundle.class).quiz();
        }
        var quizzes = mock(Quizzes.class);
        var scoringDialog = new Dialog(knowledge, quizzes, mock(Visits.class), json);
        for (String kind : List.of("before", "after")) {
            var questions = quiz.questionsFor(kind);
            var attempt = new Quizzes.Attempt(1, kind, "test", questions.size(), 0, questions.size());
            var mistakes = new ArrayList<Quizzes.Mistake>();
            for (int i = 0; i < questions.size(); i++) {
                mistakes.add(new Quizzes.Mistake(i + 1, questions.get(i)));
            }
            when(quizzes.mistakes(attempt)).thenReturn(mistakes);
            var score = new Dialog.Plan(Dialog.State.begin().quiz(attempt).move(Dialog.Page.QUIZZES), Dialog.View.SCORE,
                    null, null, List.of(), List.of(), false, null);
            var result = scoringDialog.render(score, null, false);
            String text = result.text();
            assertThat(text).contains("0 из 8", "Разбор ошибок").hasSizeLessThanOrEqualTo(4000);
            assertThat(result.bold().stream().skip(1).map(span -> text.substring(span.start(), span.end())))
                    .containsExactlyElementsOf(questions.stream().map(question -> question.correctOptionText()).toList());
            for (var mistake : mistakes) {
                var question = mistake.question();
                assertThat(text).contains(mistake.number() + ". " + question.text(),
                        "Правильный ответ — «" + question.correctOptionText() + "»", question.explanation());
            }
        }
    }

    @Test
    void loadsVerifiedContentAndOpensLegalCardsAndContactsFromTheMainMenu() throws Exception {
        try (var stream = getClass().getResourceAsStream("/content/starter.json")) {
            byte[] data = stream.readAllBytes();
            Bundle bundle = json.readValue(data, Bundle.class);
            var importer = new Knowledge(null, mock(TransactionTemplate.class), json, Clock.fixed(NOW, ZoneOffset.UTC), null);
            assertThat(importer.importDocument(data)).isEqualTo(bundle.version());
            when(knowledge.active()).thenReturn(bundle);
            when(knowledge.version(bundle.version())).thenReturn(bundle);
        }

        assertThat(send("начать", null).text()).contains("Я правовой помощник «Право Помогает»", Dialog.WARNING);
        assertLastRow("Помощь", "Ещё");
        assertThat(press("first").buttons()).extracting(Reply.Button::action).containsExactly("simple", "contacts", "back", "menu");
        assertThat(press("simple").buttons()).extracting(Reply.Button::action).containsExactly("contacts", "back", "menu");
        press("menu");
        assertThat(press("ask").buttons()).extracting(Reply.Button::action).containsExactly("contacts", "back", "menu");
        press("menu");
        press("more");
        assertLastRow("В меню");
        press("menu");
        assertThat(press("responsibility").text()).contains("статьи законов");
        assertThat(press("pay").text()).contains("ст. 136 ТК РФ", "ст. 242 ТК РФ", "ст. 70 ТК РФ", "ст. 269 ТК РФ", "egrul.nalog.ru");
        press("back");
        assertThat(press("drop").text()).contains("ст. 187 УК РФ", "ст. 1102 ГК РФ");
        press("back");
        assertThat(press("courier").text()).contains("228.1 УК РФ");
        press("back");
        assertThat(press("fraud_schemes").text()).contains("ст. 33 и 159 УК РФ", "ст. 272 УК РФ", "13.29.2 КоАП РФ");
        press("back");
        assertThat(press("orphans").text()).contains("ст. 8.1", "№ 474-80", "ст. 47");
        assertThat(press("menu").text()).contains("Я правовой помощник «Право Помогает»");
        assertThat(press("help").text()).contains("Правовая ответственность", "Куда обратиться", "Тестирование");
        assertLastRow("Назад", "В меню");
        assertThat(press("contacts").text()).contains("8 (800) 444-68-34", "info@anpom.ru", "ул. Репина, д. 10",
                "8 (812) 746-59-86", "8 (812) 318-26-34", "8 (812) 747-13-40", "8 (800) 2000-122", "112", "102");
        assertThat(reply.buttons()).extracting(Reply.Button::action).containsExactly("back", "menu");
    }

    private void assertLastRow(String... labels) {
        var rows = json.readTree(reply.keyboard(json)).path("buttons");
        var last = rows.path(rows.size() - 1);
        assertThat(last.size()).isEqualTo(labels.length);
        for (int i = 0; i < labels.length; i++) {
            assertThat(last.path(i).path("action").path("label").asString()).isEqualTo(labels[i]);
        }
    }

    private Reply press(String action) {
        assertThat(reply.buttons()).extracting(Reply.Button::action).contains(action);
        return send("", json.writeValueAsString(Map.of("a", action, "r", reply.revision())));
    }

    private Reply send(String text, String payload) {
        boolean first = state.revision() == 0;
        var plan = dialog.route("test", state, new VkMessage(1, state.revision() + 1, text, payload, false), NOW, false);
        state = plan.state();
        reply = dialog.render(plan, null, first);
        assertThat(reply.text()).doesNotContain("… Открой отдельную памятку");
        return reply;
    }
}
