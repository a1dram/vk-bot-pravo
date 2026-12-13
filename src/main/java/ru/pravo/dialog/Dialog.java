package ru.pravo.dialog;

import static ru.pravo.dialog.Dialog.Page.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.stereotype.Service;
import ru.pravo.ai.Answers;
import ru.pravo.ai.Generator;
import ru.pravo.knowledge.Knowledge;
import ru.pravo.knowledge.Knowledge.Bundle;
import ru.pravo.knowledge.Knowledge.Material;
import ru.pravo.knowledge.Knowledge.Ref;
import ru.pravo.quiz.Quizzes;
import ru.pravo.reporting.Visits;
import ru.pravo.vk.Reply;
import ru.pravo.vk.Reply.Button;
import ru.pravo.vk.VkMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class Dialog {
    public static final String WARNING = "Чат-бот “Право доступно каждому” предоставляет информационно-правовую помощь и не заменяет индивидуальную консультацию юриста. Ответы носят ознакомительный характер. При возникновении сложной правовой ситуации рекомендуется обратиться к профильному специалисту.";
    private static final String GREETING = "Привет! Я правовой помощник «Право доступно каждому». Помогу разобраться с первой официальной подработкой, не попасться на уловки мошенников (дропперство, закладки) и подскажу, куда обратиться в Питере, если тебя обманули или нарушили твои права.";
    private static final String MENU_PROMPT = "Выбирай нужный раздел на кнопках внизу 👇";
    private static final Map<String, String> COMMANDS = Map.ofEntries(
            Map.entry("начать", "start"), Map.entry("/start", "start"), Map.entry("старт", "start"),
            Map.entry("помощь", "help"), Map.entry("/help", "help"), Map.entry("оператор", "contacts"),
            Map.entry("специалист", "contacts"), Map.entry("куда обратиться", "contacts"),
            Map.entry("назад", "back"), Map.entry("в меню", "menu"), Map.entry("меню", "menu"),
            Map.entry("первая подработка", "first"), Map.entry("проверить вакансию", "vacancy"),
            Map.entry("дропперство", "drop"), Map.entry("объясни проще", "simple"),
            Map.entry("можно проще", "simple"), Map.entry("завершить", "finish"), Map.entry("отзыв", "feedback"),
            Map.entry("тестирование", "quizzes"), Map.entry("задать вопрос", "ask"), Map.entry("мои права", "rights"),
            Map.entry("опасные схемы", "risks"), Map.entry("проверка работодателя", "employer"),
            Map.entry("правовая ответственность", "responsibility"));
    private static final Map<String, String> TOPICS = Map.ofEntries(
            Map.entry("first", "Как начать зарабатывать, найти первую работу или подработку, оформить трудовой договор"),
            Map.entry("employer", "Как проверить компанию, приглашение на работу и условия до выхода на работу"),
            Map.entry("drop", "Дропперство, подозрительные переводы, чужие деньги, банковский счёт и карта"),
            Map.entry("courier", "Вербовка на опасную курьерскую работу, неизвестные свёртки и тайники"),
            Map.entry("rights", "С какого возраста разрешена работа, нужно ли согласие и на каких условиях можно устроиться"),
            Map.entry("hours", "Сколько и когда можно работать, продолжительность смен, совмещение с учёбой"),
            Map.entry("pay", "Трудовой договор, испытательный срок, медосмотр, зарплата, штрафы и увольнение"),
            Map.entry("responsibility", "Наказание и правовые последствия участия в опасной схеме: дропперство, курьеры телефонных мошенников, аренда аккаунтов"),
            Map.entry("contacts", "Куда подать жалобу или обратиться к организации, юристу или службе помощи в Санкт-Петербурге"),
            Map.entry("orphans", "Помощь детям-сиротам и выпускникам детских домов: жильё, пособие и бесплатная юридическая помощь"));

    public enum Page {
        HOME, MORE, RIGHTS, RISKS, RESPONSIBILITY, EMPLOYER, AGE, VACANCY, ASK, QUIZZES, QUIZ, AFTER, FEEDBACK,
        CONTENT, RESPONSIBILITY_CONTENT, CONTACTS, HELP
    }

    private static final Map<String, Page> NAVIGATION = Map.ofEntries(
            Map.entry("menu", HOME), Map.entry("more", MORE), Map.entry("rights", RIGHTS), Map.entry("risks", RISKS),
            Map.entry("responsibility", RESPONSIBILITY), Map.entry("employer", EMPLOYER), Map.entry("ask", ASK),
            Map.entry("contacts", CONTACTS), Map.entry("help", HELP), Map.entry("quizzes", QUIZZES), Map.entry("first", CONTENT));

    public enum View {
        WELCOME, MENU, MORE_TOPICS, RIGHTS_MENU, RISKS_MENU, RESPONSIBILITY_MENU, EMPLOYER_CARD, AGE_PROMPT, AGE_AGAIN, VACANCY_PROMPT, VACANCY_TEXT,
        VACANCY_RESULT, ASK_PROMPT, MATERIAL, SIMPLE, AI, CLASSIFY_TOPIC, DANGER, CONTACT_INFO, HELP_TEXT, QUIZ_MENU, QUESTION, SCORE,
        FINISHED, RATE, RATED, ALREADY_RATED, NO_VISIT, STALE, SKIP, EMPTY, LONG, PRIVATE, UNKNOWN, UNKNOWN_AGAIN, OUTSIDE, NO_MATERIAL
    }

    public record State(long revision, Page page, Integer age, String focus, List<Ref> last,
                        int misses, Quizzes.Attempt attempt, Long feedbackVisit) {
        public static State begin() {
            return new State(0, HOME, null, null, List.of(), 0, null, null);
        }

        State move(Page next) {
            return new State(revision, next, age, focus, last, misses, attempt, feedbackVisit);
        }

        State context(Page next, Integer nextAge, String topic, List<Ref> refs, int nextMisses) {
            return new State(revision, next, nextAge, topic, refs, nextMisses, attempt, feedbackVisit);
        }

        State quiz(Quizzes.Attempt value) {
            return new State(revision, QUIZ, age, focus, last, misses, value, feedbackVisit);
        }

        State feedback(Page next, Long visit) {
            return new State(revision, next, age, focus, last, misses, attempt, visit);
        }

        State advance() {
            return new State(revision + 1, page, age, focus, last, misses, attempt, feedbackVisit);
        }
    }

    public record Plan(State state, View view, String category, String version,
                       List<String> signals, List<String> terms, boolean question, Long visit) {
        public boolean generation() {
            return view == View.AI || view == View.SIMPLE;
        }

        public boolean classification() {
            return view == View.CLASSIFY_TOPIC;
        }
    }

    private final Knowledge knowledge;
    private final Quizzes quizzes;
    private final Visits visits;
    private final JsonMapper json;

    public Dialog(Knowledge knowledge, Quizzes quizzes, Visits visits, JsonMapper json) {
        this.knowledge = knowledge;
        this.quizzes = quizzes;
        this.visits = visits;
        this.json = json;
    }

    public Plan route(String scope, State state, VkMessage message, Instant now, boolean canClassify) {
        String text = message.text().length() > 3500 ? "" : Knowledge.normalize(message.text());
        String action = COMMANDS.get(text);
        if (message.payload() != null && !"start".equals(action)) {
            var payload = buttonPayload(message.payload());
            if (payload == null) {
                return unchanged(state, View.STALE);
            }
            if (message.text().isBlank() && "start".equals(payload.path("command").asString(""))) {
                action = "start";
            } else {
                String buttonAction = payload.path("a").asString("");
                long revision = payload.path("r").asLong(-1);
                if (revision < 0 || revision > state.revision || buttonAction.isBlank()) {
                    return unchanged(state, View.STALE);
                }
                boolean available = buttons(state).stream().anyMatch(button -> button.action().equals(buttonAction));
                if (revision < state.revision) {
                    Page target = NAVIGATION.get(buttonAction);
                    if (!available || target == null || target == state.page) {
                        return unchanged(state, View.SKIP);
                    }
                } else if (!available) {
                    return unchanged(state, View.STALE);
                }
                action = buttonAction;
            }
        }
        if ("feedback".equals(action)) {
            Long visit = visits.forFeedback(scope).orElse(null);
            return plan(state.feedback(visit == null ? HOME : FEEDBACK, visit), visit == null ? View.NO_VISIT : View.RATE);
        }
        if (action != null && action.startsWith("rate_")) {
            boolean accepted = visits.feedback(scope, state.feedbackVisit(), action.substring(5), now);
            return plan(state.move(AFTER), accepted ? View.RATED : View.ALREADY_RATED);
        }

        boolean meaningful = action != null || (message.payload() == null && (message.text().length() > 3500
                || text.codePoints().anyMatch(Character::isLetterOrDigit)));
        Long visit = action != null ? visits.touch(scope, now) : null;
        Plan result = decide(scope, state, message, text, action, visit, now, canClassify);
        if (result.classification()) {
            return result;
        }
        if (meaningful && visit == null) {
            visit = visits.touch(scope, now);
        }
        return record(result, visit, now, false);
    }

    private Plan record(Plan result, Long visit, Instant now, boolean classified) {
        if (visit != null) {
            if (result.category != null && !result.category.equals("unknown")) {
                visits.record(visit, now, "topic", result.category);
            }
            if (result.question) {
                String category = result.category == null ? "unknown" : result.category;
                visits.record(visit, now, "question", category);
                if (!result.generation() && (result.view == View.UNKNOWN || result.view == View.UNKNOWN_AGAIN
                        || result.view == View.OUTSIDE || result.view == View.PRIVATE)) {
                    visits.record(visit, now, "unhandled", category);
                }
            }
            if (result.view == View.CONTACT_INFO) {
                visits.record(visit, now, "contacts", "contacts");
            }
            if (result.generation() || classified) {
                visits.record(visit, now, "ai", result.category == null ? "unknown" : result.category);
            }
        }
        return new Plan(result.state, result.view, result.category, result.version, result.signals,
                result.terms, result.question, visit);
    }

    private Plan decide(String scope, State state, VkMessage message, String text, String action, Long visit, Instant now,
                        boolean canClassify) {
        if ("start".equals(action) || (state.revision == 0 && action == null && text.isBlank() && !message.hasAttachment()
                && message.text().length() <= 3500)) {
            return plan(state.context(HOME, null, null, List.of(), 0), state.revision == 0 ? View.WELCOME : View.MENU);
        }
        if (action != null) {
            return action(scope, state, action, visit, now);
        }
        if (message.text().length() > 3500) {
            return plan(state, View.LONG);
        }
        if (state.page == VACANCY) {
            return vacancy(state, text, message.hasAttachment());
        }
        if (message.hasAttachment() || text.codePoints().noneMatch(Character::isLetterOrDigit)) {
            return plan(state, View.EMPTY);
        }
        if (state.page == AGE && Input.age(text, true) != null) {
            return age(state, Input.age(text, true));
        }
        if (state.page == AGE && text.matches("[0-9]{1,3}(?: лет)?")) {
            return plan(state, View.AGE_AGAIN);
        }
        return question(state, text, message.text(), canClassify);
    }

    private Plan action(String scope, State state, String action, long visit, Instant now) {
        if (action.startsWith("answer_")) {
            var attempt = state.attempt;
            return quizzes.answer(scope, attempt.id(), attempt.next(), action.substring(7), now)
                    .map(advanced -> quiz(state, advanced)).orElseGet(() -> plan(state.move(QUIZZES), View.STALE));
        }
        return switch (action) {
            case "age_14", "age_15", "age_16", "age_17", "age_18" -> age(state, Integer.parseInt(action.substring(4)));
            case "age_rules" -> topic(state, "rights", false);
            case "menu" -> plan(state.context(HOME, null, null, List.of(), 0), View.MENU);
            case "more" -> plan(state.move(MORE), View.MORE_TOPICS);
            case "help" -> plan(state.move(HELP), View.HELP_TEXT);
            case "back" -> back(state);
            case "rights" -> plan(state.move(RIGHTS), View.RIGHTS_MENU);
            case "risks" -> plan(state.move(RISKS), View.RISKS_MENU);
            case "responsibility" -> plan(state.move(RESPONSIBILITY), View.RESPONSIBILITY_MENU);
            case "first", "employer", "drop", "courier", "orphans", "hours", "pay" -> topic(state, action, false);
            case "fraud_schemes" -> {
                Bundle bundle = knowledge.active();
                var schemes = bundle.eligible("responsibility").stream().filter(m -> m.id().equals("fraud_schemes")).toList();
                yield schemes.isEmpty() ? topic(state, bundle, "responsibility", false)
                        : material(state, bundle, schemes, "responsibility", View.MATERIAL, false, List.of(), List.of());
            }
            case "contacts" -> new Plan(state.move(CONTACTS).advance(), View.CONTACT_INFO, "contacts",
                    knowledge.active().version(), List.of(), List.of(), false, null);
            case "vacancy" -> plan(state.move(VACANCY), View.VACANCY_PROMPT);
            case "ask" -> plan(state.context(ASK, state.age, null, List.of(), 0), View.ASK_PROMPT);
            case "simple" -> simple(state);
            case "quizzes" -> plan(state.move(QUIZZES), View.QUIZ_MENU);
            case "before", "after" -> quiz(state, quizzes.open(scope, action));
            case "finish" -> {
                visits.finish(visit, now);
                yield plan(state.feedback(AFTER, visit), View.FINISHED);
            }
            default -> plan(state.move(HOME), View.STALE);
        };
    }

    private Plan back(State state) {
        return switch (state.page) {
            case MORE, EMPLOYER, RIGHTS, RISKS, RESPONSIBILITY, HOME, AFTER, HELP -> plan(state.move(HOME), View.MENU);
            case RESPONSIBILITY_CONTENT -> plan(state.move(RESPONSIBILITY), View.RESPONSIBILITY_MENU);
            case AGE -> plan(state.move(RIGHTS), View.RIGHTS_MENU);
            case VACANCY -> topic(state, "employer", false);
            case QUIZ -> plan(state.move(QUIZZES), View.QUIZ_MENU);
            case FEEDBACK -> plan(state.move(AFTER), View.FINISHED);
            default -> plan(state.move(MORE), View.MORE_TOPICS);
        };
    }

    private Plan age(State state, int age) {
        State aged = state.context(CONTENT, age, state.focus, state.last, 0);
        return topic(aged, state.focus, false);
    }

    private Plan topic(State state, String topic, boolean question) {
        return topic(state, knowledge.active(), topic, question);
    }

    private Plan topic(State state, Bundle bundle, String topic, boolean question) {
        List<Material> candidates = bundle.eligible(topic);
        if (candidates.isEmpty()) {
            return plan(state.move(HOME), View.NO_MATERIAL);
        }
        if (state.age == null && candidates.stream().allMatch(m -> m.minAge() != null)) {
            return plan(state.context(AGE, null, topic, List.of(), 0), View.AGE_PROMPT, topic, bundle.version(), List.of(), List.of(), question);
        }
        var matches = candidates.stream().filter(m -> m.minAge() == null
                || (state.age != null && m.minAge() <= state.age && state.age <= m.maxAge())).limit(2).toList();
        if (matches.isEmpty()) {
            return plan(state.move(RIGHTS), View.NO_MATERIAL);
        }
        return material(state, bundle, matches, topic, topic.equals("employer") ? View.EMPLOYER_CARD : View.MATERIAL, question, List.of(), List.of());
    }

    private Plan question(State state, String text, String original, boolean canClassify) {
        List<String> danger = Input.dangerousTopics(text, Input.signals(text));
        if (!danger.isEmpty()) {
            Bundle bundle = knowledge.active();
            var matches = danger.stream().flatMap(t -> bundle.eligible(t).stream()).limit(2).toList();
            if (!matches.isEmpty()) {
                return material(state, bundle, matches, danger.getFirst(), View.DANGER, true, List.of(), List.of());
            }
        }
        if (Input.personal(text)) {
            return plan(state.move(ASK), View.PRIVATE, "unknown", null, List.of(), List.of(), true);
        }
        if (Input.outside(text)) {
            return plan(state.move(HOME), View.OUTSIDE, "unknown", null, List.of(), List.of(), true);
        }
        Integer mentionedAge = Input.age(text, false);
        Integer age = mentionedAge == null ? state.age : mentionedAge;
        var result = knowledge.search(text, age);
        State context = state.context(ASK, age, null, List.of(), state.misses);
        if (canClassify && !result.exactTopic()) {
            if (Input.privateForClassification(original)) {
                return plan(context, View.PRIVATE, "unknown", null, List.of(), List.of(), true);
            }
            if (!Input.classificationText(original).isBlank()) {
                return new Plan(context, View.CLASSIFY_TOPIC, null, result.bundle().version(), List.of(), List.of(), true, null);
            }
        }
        if (result.ageTopic() != null) {
            return plan(state.context(AGE, null, result.ageTopic(), List.of(), 0), View.AGE_PROMPT,
                    result.ageTopic(), result.bundle().version(), List.of(), List.of(), true);
        }
        if (result.materials().isEmpty()) {
            return unknown(context);
        }
        String topic = result.materials().getFirst().topic();
        State aged = state.context(ASK, age, topic, state.last, 0);
        var materials = result.materials().stream().filter(m -> m.topic().equals(topic)).toList();
        return material(aged, result.bundle(), materials, topic, View.AI, true, List.of(), Answers.safeTerms(text));
    }

    public static String classificationText(VkMessage message) {
        return Input.classificationText(message.text());
    }

    public Map<String, String> classificationTopics(Plan pending) {
        Map<String, String> topics = new TreeMap<>();
        for (Material material : knowledge.version(pending.version).eligible(null)) {
            if (TOPICS.containsKey(material.topic())) {
                topics.put(material.topic(), TOPICS.get(material.topic()));
            }
        }
        return topics;
    }

    public Plan resolveClassification(String scope, Plan pending, Generator.TopicResult decision, Instant now) {
        State state = pending.state;
        Plan resolved;
        if (decision == null || decision.status() == Generator.TopicStatus.CLARIFY) {
            resolved = unknown(state);
        } else if (decision.status() == Generator.TopicStatus.OUTSIDE) {
            resolved = plan(state.context(HOME, state.age, null, List.of(), 0), View.OUTSIDE,
                    "unknown", null, List.of(), List.of(), true);
        } else {
            resolved = topic(state, knowledge.version(pending.version), decision.topic(), true);
        }
        return record(resolved, visits.touch(scope, now), now, true);
    }

    private static Plan unknown(State state) {
        boolean first = state.misses == 0;
        return plan(state.context(first ? ASK : HOME, state.age, null, List.of(), first ? 1 : 0),
                first ? View.UNKNOWN : View.UNKNOWN_AGAIN, "unknown", null, List.of(), List.of(), true);
    }

    private Plan simple(State state) {
        if (state.last.isEmpty()) {
            return plan(state.move(ASK), View.ASK_PROMPT);
        }
        Ref ref = state.last.getFirst();
        Page next = state.page == RESPONSIBILITY_CONTENT ? RESPONSIBILITY_CONTENT : CONTENT;
        return plan(state.move(next), View.SIMPLE, knowledge.version(ref.version()).material(ref.id()).topic(),
                ref.version(), List.of(), List.of(), false);
    }

    private Plan vacancy(State state, String text, boolean attachment) {
        if (attachment || text.isBlank() || text.matches("(?i)(?:https?://|www\\.)\\S+") || text.length() < 12) {
            return plan(state, View.VACANCY_TEXT);
        }
        Bundle bundle = knowledge.active();
        var signals = Input.signals(text);
        var danger = signals.stream().map(Input.Signal::topic).filter(t -> t.equals("drop") || t.equals("courier"))
                .distinct().toList();
        List<Material> materials = new ArrayList<>();
        danger.forEach(topic -> bundle.eligible(topic).stream().findFirst().ifPresent(materials::add));
        bundle.eligible("employer").stream().findFirst().ifPresent(materials::add);
        return material(state, bundle, materials, "employer", View.VACANCY_RESULT, false,
                signals.stream().map(Input.Signal::id).toList(), List.of());
    }

    private Plan material(State state, Bundle bundle, List<Material> materials, String topic, View view,
                          boolean question, List<String> signals, List<String> terms) {
        var refs = materials.stream().map(m -> new Ref(bundle.version(), m.id())).toList();
        var next = switch (view) {
            case EMPLOYER_CARD -> EMPLOYER;
            case AI -> ASK;
            case MATERIAL -> state.page == RESPONSIBILITY ? RESPONSIBILITY_CONTENT : CONTENT;
            default -> CONTENT;
        };
        return plan(state.context(next, state.age, topic, refs, 0), view, topic, bundle.version(), signals, terms, question);
    }

    private Plan quiz(State state, Quizzes.Attempt attempt) {
        return plan(state.quiz(attempt).move(attempt.complete() ? QUIZZES : QUIZ),
                attempt.complete() ? View.SCORE : View.QUESTION);
    }

    private JsonNode buttonPayload(String payload) {
        if (payload.length() > 255) {
            return null;
        }
        try {
            return json.readTree(payload);
        } catch (RuntimeException e) {
            return null;
        }
    }

    public List<Material> fragments(Plan plan) {
        if (plan.state.last.isEmpty()) {
            return List.of();
        }
        Bundle bundle = knowledge.version(plan.state.last.getFirst().version());
        return plan.state.last.stream().map(r -> bundle.material(r.id())).toList();
    }

    public Reply render(Plan plan, Generator.Result result, boolean first) {
        var state = plan.state;
        List<Reply.Bold> headings = new ArrayList<>();
        String body = switch (plan.view) {
            case WELCOME, MENU -> GREETING + "\n\n" + (first || plan.view == View.WELCOME ? WARNING + "\n\n" : "") + MENU_PROMPT;
            case MORE_TOPICS -> "Что ещё хочешь узнать?";
            case RIGHTS_MENU -> "Выбери, что узнать о своих правах.";
            case RISKS_MENU -> "Выбери, о какой опасной схеме хочешь узнать.";
            case RESPONSIBILITY_MENU -> "Здесь собраны памятки о первой работе, подозрительных предложениях и поддержке выпускников детских домов. В памятках указаны статьи законов и ссылки на источники. Выбери тему.";
            case EMPLOYER_CARD, MATERIAL -> cards(plan, fragments(plan), false, headings, 0);
            case SIMPLE, AI -> answer(plan, result, headings);
            case CLASSIFY_TOPIC -> throw new IllegalStateException("Topic classification is not resolved");
            case AGE_PROMPT -> "Сколько тебе полных лет? От возраста зависят правила. Можно нажать кнопку или написать число от 14 до 25.";
            case AGE_AGAIN -> "Укажи возраст от 14 до 25 лет или выбери кнопку. Дата рождения не нужна.";
            case VACANCY_PROMPT, VACANCY_TEXT -> "Вставь текст вакансии без имён, телефонов, ссылок и других личных данных. Скриншот или ссылку лучше заменить текстом.";
            case VACANCY_RESULT -> vacancyResult(plan, headings);
            case ASK_PROMPT -> "Напиши вопрос о работе или трудовых правах. Не добавляй ФИО, контакты и реквизиты.";
            case DANGER -> cards(plan, fragments(plan), false, headings, 0) + "\n\nЕсли тебе угрожают, уйди в безопасное место и обратись за помощью. Открой «Куда обратиться».";
            case CONTACT_INFO -> contacts(knowledge.version(plan.version), headings);
            case HELP_TEXT -> """
                    «Правовая ответственность» — памятки о подработке, опасных схемах и льготах со ссылками на законы.
                    «Куда обратиться» — телефоны, адреса и ссылки служб помощи в Петербурге.
                    «Задать вопрос» — опиши ситуацию своими словами. Личные данные оставь у себя.
                    «Тестирование» — входной и итоговый тесты для проверки знаний.

                    «В меню» открывает главный экран. Через «Ещё» можно завершить посещение и оставить отзыв.""";
            case QUIZ_MENU -> "Входной тест проверяет основные правила, итоговый — как ты применяешь их в разных ситуациях. Тест из текущего набора можно продолжить с того же вопроса.";
            case QUESTION -> "Вопрос " + (state.attempt.next() + 1) + " из " + state.attempt.total() + ".\n" + quizzes.question(state.attempt).text();
            case SCORE -> quizResult(state.attempt, headings);
            case FINISHED -> "Посещение завершено. Можешь оставить отзыв или вернуться к материалам.";
            case RATE -> "Насколько полезным было последнее завершённое посещение?";
            case RATED -> "Спасибо, отзыв принят.";
            case ALREADY_RATED -> "Отзыв за это посещение уже принят.";
            case NO_VISIT -> "Отзыв можно оставить после завершения посещения. Кнопка «Завершить» есть в меню «Ещё».";
            case STALE -> "Эта кнопка недоступна на текущем шаге. Используй кнопки ниже.";
            case SKIP -> throw new IllegalStateException("Skipped events do not have a reply");
            case EMPTY -> "Пришли текст вопроса или выбери кнопку.";
            case LONG -> "Текст слишком длинный. Сократи его до 3500 знаков, убери личные данные и отправь ещё раз.";
            case PRIVATE -> "Переформулируй вопрос без имени, ссылок, контактов и реквизитов. Достаточно описать, что произошло.";
            case UNKNOWN -> "Не разобрал вопрос. Уточни, о чём он: договоре, оплате, графике или подозрительном предложении?";
            case UNKNOWN_AGAIN -> "Мне не удалось подобрать памятку. Выбери тему в меню или открой «Куда обратиться».";
            case OUTSIDE -> "Я отвечаю на вопросы о подработке, трудовых правах и рисках сомнительного заработка. Выбери тему.";
            case NO_MATERIAL -> "Подходящей памятки пока нет. Открой «Куда обратиться», чтобы найти помощь.";
        };
        String greeting = first && plan.view != View.WELCOME && plan.view != View.MENU
                ? GREETING + "\n\n" + WARNING + "\n\n"
                : "";
        body = greeting + body;
        int cutoff = body.length();
        if (body.length() > 4000) {
            cutoff = body.offsetByCodePoints(0, Math.min(3900, body.codePointCount(0, body.length())));
            body = body.substring(0, cutoff) + "\n… Открой отдельную памятку в меню.";
        }
        int visibleEnd = cutoff;
        var bold = headings.stream().map(heading -> new Reply.Bold(heading.start() + greeting.length(), heading.end() + greeting.length()))
                .filter(heading -> heading.end() <= visibleEnd).toList();
        var keyboard = buttons(state);
        if (plan.view == View.SIMPLE) {
            keyboard = keyboard.stream().filter(button -> !button.action().equals("simple")).toList();
        }
        return new Reply(body, state.revision, keyboard, bold);
    }

    public static boolean unresolved(Plan plan, Generator.Result result) {
        return plan.question && plan.generation() && (result == null || result.status() != Generator.Status.ANSWER);
    }

    private String quizResult(Quizzes.Attempt attempt, List<Reply.Bold> headings) {
        var text = new StringBuilder("Тест завершён. Правильных ответов — ")
                .append(attempt.score()).append(" из ").append(attempt.total()).append('.');
        var mistakes = quizzes.mistakes(attempt);
        if (!mistakes.isEmpty()) {
            text.append("\n\n");
            appendHeading(text, "Разбор ошибок", headings, 0);
            for (var mistake : mistakes) {
                var question = mistake.question();
                text.append(mistake.number()).append(". ").append(question.text()).append("\nПравильный ответ — «");
                int start = text.length();
                text.append(question.correctOptionText());
                headings.add(new Reply.Bold(start, text.length()));
                text.append("»\n").append(question.explanation()).append("\n\n");
            }
        }
        return text.toString().stripTrailing();
    }

    public static boolean deliversGuidance(Plan plan) {
        return switch (plan.view) {
            case MATERIAL, EMPLOYER_CARD, VACANCY_RESULT, AI, SIMPLE, DANGER, CONTACT_INFO -> true;
            default -> false;
        };
    }

    private String answer(Plan plan, Generator.Result result, List<Reply.Bold> headings) {
        var fragments = fragments(plan);
        if (fragments.isEmpty()) {
            return "Пришли вопрос ещё раз, чтобы я мог подобрать памятку.";
        }
        if (result != null && result.status() == Generator.Status.ANSWER) {
            var chosen = fragments.stream().filter(m -> m.id().equals(result.fragmentIds().getFirst())).findFirst().orElseThrow();
            return cards(plan, List.of(chosen), result.text().equals(chosen.simple()), headings, 0);
        }
        String intro = result != null && result.status() == Generator.Status.CLARIFY
                ? "Уточни, что именно тебя интересует. Пока посмотри эту памятку.\n\n"
                : "Вот подходящая памятка. Если вопрос остался, уточни его или открой контакты.\n\n";
        return intro + cards(plan, List.of(fragments.getFirst()), plan.view == View.SIMPLE, headings, intro.length());
    }

    private String vacancyResult(Plan plan, List<Reply.Bold> headings) {
        List<String> lines = Input.SIGNALS.stream().filter(s -> plan.signals.contains(s.id()))
                .map(s -> "• " + s.explanation()).toList();
        String intro = lines.isEmpty() ? "По присланному тексту я не нашёл явных признаков из памятки. "
                + "Это не подтверждает, что предложение безопасно."
                : "В тексте есть признаки, которые стоит проверить.\n" + String.join("\n", lines);
        return intro + "\n\n" + cards(plan, fragments(plan), true, headings, intro.length() + 2)
                + "\n\nЕсли сомневаешься или уже вовлечён, открой «Куда обратиться».";
    }

    private String cards(Plan plan, List<Material> materials, boolean simpler, List<Reply.Bold> headings, int offset) {
        if (materials.isEmpty()) {
            return "Памятка недоступна. Открой «Куда обратиться».";
        }
        var text = new StringBuilder();
        for (Material material : materials) {
            appendHeading(text, material.title(), headings, offset);
            text.append(simpler ? material.simple() : material.body()).append("\n\n");
        }
        return text.append(sources(knowledge.version(plan.version), materials)).toString();
    }

    private static String sources(Bundle bundle, List<Material> materials) {
        return String.join("\n", materials.stream().flatMap(m -> m.sources().stream()).distinct().limit(4)
                .map(bundle::source).map(s -> "Источник: " + s.title() + " — " + s.url()).toList());
    }

    private static String contacts(Bundle bundle, List<Reply.Bold> headings) {
        var text = new StringBuilder("Выбери, куда обратиться.");
        for (var contact : bundle.contacts()) {
            text.append("\n\n");
            appendHeading(text, contact.name() + " · " + contact.area(), headings, 0);
            text.append(contact.purpose()).append('\n').append(contact.contact()).append('\n')
                    .append(bundle.source(contact.source()).url());
        }
        return text.toString();
    }

    private static void appendHeading(StringBuilder text, String title, List<Reply.Bold> headings, int offset) {
        int start = text.length() + offset;
        headings.add(new Reply.Bold(start, start + title.length()));
        text.append(title).append("\n\n");
    }

    private List<Button> buttons(State state) {
        return switch (state.page) {
            case HOME -> List.of(b("Правовая ответственность", "responsibility"), b("Куда обратиться", "contacts"),
                    b("Задать вопрос", "ask"), b("Тестирование", "quizzes"),
                    b("Первая подработка", "first"), b("Мои права", "rights"), b("Опасные схемы", "risks"),
                    b("Проверка работодателя", "employer"), b("Помощь", "help"), b("Ещё", "more"));
            case MORE -> List.of(b("Задать вопрос", "ask"), b("Куда обратиться", "contacts"), b("Правовая ответственность", "responsibility"),
                    b("Помощь", "help"), b("Тестирование", "quizzes"), b("Отзыв", "feedback"), b("Завершить", "finish"), menu());
            case RIGHTS -> List.of(b("С какого возраста", "age_rules"), b("Рабочее время", "hours"), b("Оплата и нарушения", "pay"),
                    b("Поддержка выпускников", "orphans"), backButton(), menu());
            case RISKS -> List.of(b("Дропперство", "drop"), b("Вербовка курьеров", "courier"), b("Куда обратиться", "contacts"), backButton(), menu());
            case RESPONSIBILITY -> List.of(b("Первая подработка", "first"), b("Договор и зарплата", "pay"),
                    b("Дропперство", "drop"), b("Курьеры-закладчики", "courier"), b("Ловушки и криминал", "fraud_schemes"),
                    b("Льготы для выпускников", "orphans"), backButton(), menu());
            case EMPLOYER -> List.of(b("Проверить вакансию", "vacancy"), b("Куда обратиться", "contacts"), backButton(), menu());
            case AGE -> List.of(b("14 лет", "age_14"), b("15 лет", "age_15"), b("16 лет", "age_16"), b("17 лет", "age_17"),
                    b("18 лет", "age_18"), backButton(), menu());
            case CONTENT, ASK, RESPONSIBILITY_CONTENT -> state.last.isEmpty()
                    ? List.of(b("Куда обратиться", "contacts"), backButton(), menu())
                    : List.of(b("Объясни проще", "simple"), b("Куда обратиться", "contacts"), backButton(), menu());
            case QUIZZES -> List.of(b("Входной тест", "before"), b("Итоговый тест", "after"), b("Завершить", "finish"), backButton(), menu());
            case QUIZ -> {
                List<Button> options = new ArrayList<>(quizzes.question(state.attempt).options().stream()
                        .map(o -> b(o.text(), "answer_" + o.id())).toList());
                options.add(backButton());
                options.add(menu());
                yield List.copyOf(options);
            }
            case AFTER -> List.of(b("Отзыв", "feedback"), b("Первая подработка", "first"), menu());
            case FEEDBACK -> List.of(b("Полезно", "rate_positive"), b("Частично", "rate_partial"),
                    b("Не помогло", "rate_negative"), backButton(), menu());
            case CONTACTS -> List.of(backButton(), menu());
            case HELP, VACANCY -> List.of(b("Куда обратиться", "contacts"), backButton(), menu());
        };
    }

    private static Button b(String label, String action) { return new Button(label, action); }
    private static Button menu() { return b("В меню", "menu"); }
    private static Button backButton() { return b("Назад", "back"); }

    private static Plan plan(State state, View view) {
        return plan(state, view, null, null, List.of(), List.of(), false);
    }

    private static Plan unchanged(State state, View view) {
        return new Plan(state, view, null, null, List.of(), List.of(), false, null);
    }

    private static Plan plan(State state, View view, String category, String version,
                             List<String> signals, List<String> terms, boolean question) {
        return new Plan(state.advance(), view, category, version, signals, terms, question, null);
    }
}
