package ru.pravo.dialog;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

final class Input {
    private static final Pattern PERSONAL = Pattern.compile(
            "(?iU)https?://|www\\.|vk\\.com|vk\\.ru|@|\\[id\\d+|(?:vk[_ ]?id|uid|id)\\s*[:=]?\\s*\\d{3,}|"
            + "(?:\\d[ ().-]*){7,}|паспорт|снилс|(?:мой |моя )?(?:телефон|адрес|почта)\\s*[:=]|"
            + "меня зовут|мое имя|фамилия|отчество|\\bфио\\b|токен|bearer|api[_ -]?key|[a-z0-9_-]{20,}");
    private static final Pattern NAME = Pattern.compile("(?U)\\b[А-ЯЁ][а-яё]{1,39}\\s+[А-ЯЁ][а-яё]{1,39}\\b");
    private static final Pattern ADDRESS = Pattern.compile(
            "(?iu)(?:ул\\.|улиц[аеуы]|проспект|пр-т|дом|д\\.|квартир[аеуы]|кв\\.)\\s+[^,;\\n]{0,40}\\d");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_-]+");
    private static final Pattern RUSSIAN_WORD = Pattern.compile("[а-я]{1,30}(?:-[а-я]{1,30})?");
    private static final Pattern AGE = Pattern.compile("(?<![0-9])(?:(?:мне|возраст)\\s*[:=]?\\s*)?(1[4-9]|2[0-5])(?:\\s*(?:лет|года?|годика))?(?![0-9])");
    private static final Pattern EMBEDDED_AGE = Pattern.compile("(?<![0-9])(?:мне\\s+(1[4-9]|2[0-5])|(1[4-9]|2[0-5])\\s+(?:лет|года?))(?![а-я0-9])");
    private static final Pattern OUTSIDE = Pattern.compile(
            "(?U)^(?:(?:(?:какой|подскажи|дай) )?рецепт|(?:какая )?погода|гороскоп|скачать игру|курс валют)\\b");
    private static final Pattern INVOLVEMENT = Pattern.compile(
            "(?U)\\b(?:угрожают|шантажируют|я уже|мне предложили|меня просят|меня заставляют|мне предлагают)\\b");
    private static final Pattern NEGATED_BEFORE = Pattern.compile(
            "(?:^|\\s)(?:не|не нужно|не надо|не просим|не работаем|запрещено|нельзя)(?:\\s+[а-я]+){0,2}\\s+$");
    private static final Pattern NEGATED_AFTER = Pattern.compile("^\\s+(?:не нужно|не надо|не требуется|запрещено)(?![а-я])");

    record Signal(String id, String topic, String explanation, Pattern pattern) {}
    static final List<Signal> SIGNALS = List.of(
            signal("bank_access", "drop", "Просят предоставить карту, код или доступ к банковскому приложению.",
                    "(?:переда|отда|оформи|прода|купи|сдай|нужна|требуется).{0,38}(?:карт[уыае]|счет|код из смс|доступ к банк)|(?:доступ|логин|пароль).{0,18}(?:онлайн.?банк|банк.{0,6} прилож)|код.{0,8}из смс"),
            signal("transfers", "drop", "Просят принимать, пересылать или обналичивать чужие деньги.",
                    "(?:принять|принимать|получать|переслать|обналич|переводить).{0,35}(?:перевод|деньги|средства)|перевод.{0,28}(?:на тво|на свою|другой счет)"),
            signal("packages", "courier", "В тексте упоминаются закладки, тайники или скрытая доставка неизвестных свёртков.",
                    "закладк|закладчик|тайник|(?:свертк|пакет).{0,35}(?:содержимое|спрятать|координат)|координат.{0,20}(?:фото|свертк)"),
            signal("fee", "employer", "Просят заплатить за трудоустройство, обучение, доступ к заданиям или внести залог.",
                    "(?:оплати|внеси|внести|оплата|предоплат|залог).{0,38}(?:доступ|обучен|трудоустрой|форм[уы]|задани)|внес.{0,12}залог|предоплат|страховой взнос"),
            signal("contract", "employer", "Предлагают работать без договора или оформить его после пробной смены.",
                    "без договора|договор.{0,22}(?:потом|позже|после смены)|(?:бесплатн|неоплачива).{0,20}(?:стажиров|смен)"),
            signal("secrecy", "employer", "Просят скрывать работу или обещают деньги без понятного описания обязанностей.",
                    "никому не говори|не рассказывай родител|анонимн.{0,15}работ|без объяснен.{0,15}обязан"));

    private static Signal signal(String id, String topic, String description, String regex) {
        return new Signal(id, topic, description, Pattern.compile(regex));
    }

    static boolean personal(String text) {
        return PERSONAL.matcher(text).find();
    }

    static boolean privateForClassification(String text) {
        return personal(text) || NAME.matcher(text).find() || ADDRESS.matcher(text).find();
    }

    static String classificationText(String text) {
        if (text.length() > 500 || privateForClassification(text)) {
            return "";
        }
        return WORD.matcher(ru.pravo.knowledge.Knowledge.normalize(text)).results()
                .map(java.util.regex.MatchResult::group).filter(word -> RUSSIAN_WORD.matcher(word).matches())
                .limit(36).collect(java.util.stream.Collectors.joining(" "));
    }

    static boolean outside(String text) {
        return OUTSIDE.matcher(text).find();
    }

    static Integer age(String text, boolean standalone) {
        var m = (standalone ? AGE : EMBEDDED_AGE).matcher(text);
        if (standalone && m.matches()) {
            return Integer.valueOf(m.group(1));
        }
        if (!standalone && m.find()) {
            return Integer.valueOf(m.group(1) != null ? m.group(1) : m.group(2));
        }
        return null;
    }

    static List<Signal> signals(String text) {
        return SIGNALS.stream().filter(signal -> {
            var matches = signal.pattern.matcher(text);
            while (matches.find()) {
                String before = text.substring(Math.max(0, matches.start() - 28), matches.start());
                String after = text.substring(matches.end(), Math.min(text.length(), matches.end() + 20));
                if (!NEGATED_BEFORE.matcher(before).find() && !NEGATED_AFTER.matcher(after).find()) {
                    return true;
                }
            }
            return false;
        }).toList();
    }

    static List<String> dangerousTopics(String text, List<Signal> signals) {
        if (!INVOLVEMENT.matcher(text).find()) {
            return List.of();
        }
        List<String> topics = new ArrayList<>();
        if (signals.stream().anyMatch(s -> s.topic.equals("drop"))
                || text.matches(".*(?:дроппер|уже.{0,25}(?:отдал карту|перевел деньги)|угрожают.{0,25}карт).*")) {
            topics.add("drop");
        }
        if (signals.stream().anyMatch(s -> s.topic.equals("courier"))
                || text.matches(".*(?:закладчик|закладки|угрожают.{0,25}курьер).*")) {
            topics.add("courier");
        }
        return topics;
    }
}
