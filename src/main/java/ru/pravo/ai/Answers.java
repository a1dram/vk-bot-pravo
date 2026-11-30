package ru.pravo.ai;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import ru.pravo.config.Http;
import ru.pravo.config.Settings;
import ru.pravo.knowledge.Knowledge;
import ru.pravo.knowledge.Knowledge.Material;
import tools.jackson.databind.json.JsonMapper;

@Service
public class Answers {
    private static final Logger log = LoggerFactory.getLogger(Answers.class);
    private static final Set<String> TERMS = Set.of("работа", "подработка", "договор", "трудовой", "оформление",
            "зарплата", "оплата", "часы", "смена", "каникулы", "учеба", "школа", "согласие", "опекун",
            "вакансия", "работодатель", "курьер", "дропперство", "дроппер", "карта", "банк", "перевод",
            "ответственность", "жалоба", "инспекция", "контакты", "сирота", "совершеннолетний",
            "смену", "заплатили", "платят", "задержка", "сколько", "письменное");
    private final Generator generator;

    public Answers(Settings settings, JsonMapper json) {
        var llm = settings.llm();
        generator = llm.mode().equals("live")
                ? new OpenAiGenerator(Http.client(settings.connectTimeout(), llm.timeout()), llm.baseUrl(), llm.model(), llm.apiKey(), json)
                : request -> {
                    Material first = request.fragments().getFirst();
                    return new Generator.Result(Generator.Status.ANSWER,
                            request.simpler() ? first.simple() : first.body(), List.of(first.id()));
                };
    }

    public Generator.Result answer(List<Material> materials, List<String> terms, boolean simpler) {
        if (materials.isEmpty()) {
            return new Generator.Result(Generator.Status.NO_ANSWER, "", List.of());
        }
        long start = System.nanoTime();
        try {
            var result = generator.generate(new Generator.Request(materials, terms, simpler));
            if (!valid(result, materials, simpler)) {
                log.warn("event=llm_result status=invalid");
                return new Generator.Result(Generator.Status.NO_ANSWER, "", List.of());
            }
            log.info("event=llm_result status={} duration_ms={}", result.status(), (System.nanoTime() - start) / 1_000_000);
            return result;
        } catch (OpenAiGenerator.Failure ex) {
            log.warn("event=llm_result status={} duration_ms={}", ex.getMessage(), (System.nanoTime() - start) / 1_000_000);
            return new Generator.Result(Generator.Status.NO_ANSWER, "", List.of());
        }
    }

    public boolean canClassify() {
        return generator instanceof OpenAiGenerator;
    }

    public Optional<Generator.TopicResult> classify(String question, Map<String, String> topics) {
        if (!(generator instanceof OpenAiGenerator cloud) || question.isBlank() || topics.isEmpty()) {
            return Optional.empty();
        }
        long start = System.nanoTime();
        try {
            var result = cloud.classify(question, topics);
            log.info("event=llm_topic status={} topic={} duration_ms={}", result.status(), result.topic(),
                    (System.nanoTime() - start) / 1_000_000);
            return Optional.of(result);
        } catch (OpenAiGenerator.Failure ex) {
            log.warn("event=llm_topic status={} duration_ms={}", ex.getMessage(), (System.nanoTime() - start) / 1_000_000);
            return Optional.empty();
        }
    }

    public static boolean valid(Generator.Result result, List<Material> materials, boolean simpler) {
        if (result == null || result.status() == null || result.text() == null || result.fragmentIds() == null) {
            return false;
        }
        if (result.status() != Generator.Status.ANSWER) {
            return result.text().isBlank() && result.fragmentIds().isEmpty();
        }
        return result.fragmentIds().size() == 1 && result.text().length() <= 1000 && !result.text().isBlank()
                && materials.stream().anyMatch(m -> m.id().equals(result.fragmentIds().getFirst())
                && (m.simple().equals(result.text()) || (!simpler && m.body().equals(result.text()))));
    }

    public static List<String> safeTerms(String text) {
        return Arrays.stream(Knowledge.normalize(text).split("[^а-я]+"))
                .filter(TERMS::contains).distinct().limit(12).collect(Collectors.toList());
    }
}
