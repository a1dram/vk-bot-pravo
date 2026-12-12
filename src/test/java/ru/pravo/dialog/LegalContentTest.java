package ru.pravo.dialog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import ru.pravo.knowledge.Knowledge;
import ru.pravo.knowledge.Knowledge.Bundle;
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
    void loadsVerifiedContentAndOpensLegalCardsAndContactsFromTheMainMenu() throws Exception {
        try (var stream = getClass().getResourceAsStream("/content/starter.json")) {
            byte[] data = stream.readAllBytes();
            Bundle bundle = json.readValue(data, Bundle.class);
            var importer = new Knowledge(null, mock(TransactionTemplate.class), json, Clock.fixed(NOW, ZoneOffset.UTC), null);
            assertThat(importer.importDocument(data)).isEqualTo(bundle.version());
            when(knowledge.active()).thenReturn(bundle);
            when(knowledge.version(bundle.version())).thenReturn(bundle);
        }

        assertThat(send("начать", null).text()).contains("Я правовой помощник «Право доступно каждому»", Dialog.WARNING);
        assertThat(reply.buttons()).extracting(Reply.Button::label).containsExactly("Правовая ответственность",
                "Куда обратиться", "Задать вопрос", "Тестирование", "Помощь", "Ещё");
        assertLastRow("Помощь", "Ещё");
        press("more");
        assertLastRow("В меню");
        press("menu");
        assertThat(press("responsibility").text()).contains("статьи законов");
        assertThat(reply.buttons()).extracting(Reply.Button::label).containsExactly("Первая подработка и график",
                "Договор и зарплата (как не кинут)", "Ловушка: Дропперство (продажа карт)", "Ловушка: Курьеры-закладчики",
                "Льготы для выпускников детдомов", "Назад", "В меню");
        assertThat(press("first").text()).contains("ст. 63 ТК РФ", "ст. 92 ТК РФ", "ст. 268 ТК РФ",
                "31 календарный день", "ст. 122 и 267 ТК РФ", "ТК РФ, статья 267", "ТК РФ, статья 268");
        press("back");
        assertThat(press("pay").text()).contains("ст. 136 ТК РФ", "140 ТК РФ", "ст. 192 ТК РФ", "ст. 244 ТК РФ",
                "ст. 70 ТК РФ", "ст. 269 ТК РФ", "ст. 80 ТК РФ", "egrul.nalog.ru");
        press("back");
        assertThat(press("drop").text()).contains("ст. 187 УК РФ", "ст. 1102 ГК РФ");
        press("back");
        assertThat(press("courier").text()).contains("228.1 УК РФ", "Ловушки и криминал",
                "ст. 33 и 159 УК РФ", "ст. 272 УК РФ", "13.29.2 КоАП РФ", "Ответственность за передачу данных");
        press("back");
        assertThat(press("orphans").text()).contains("ст. 8 закона № 159-ФЗ", "Защита от выселения",
                "ч. 5 ст. 103 ЖК РФ", "ст. 8.1", "№ 474-80", "ст. 47");
        assertThat(press("menu").text()).contains("Я правовой помощник «Право доступно каждому»");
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
