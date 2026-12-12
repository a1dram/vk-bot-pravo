package ru.pravo.knowledge;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import ru.pravo.config.Settings;
import tools.jackson.databind.json.JsonMapper;

@Service
@Order(0)
public class Knowledge implements ApplicationRunner {
    public static final Set<String> REQUIRED = Set.of("first", "employer", "drop", "courier", "rights",
            "hours", "pay", "responsibility", "contacts", "orphans");
    private static final String VERSION = "[a-z0-9][a-z0-9._-]{0,63}";
    private static final String ID = "[a-z0-9][a-z0-9_-]{0,63}";

    public record Source(String id, String title, String url, String reference) {}
    public record Contact(String id, String name, String area, String purpose, String contact,
                          String source, LocalDate verifiedOn) {}
    public record Material(String id, String topic, String title, String audience, Integer minAge, Integer maxAge,
                           String body, String simple, List<String> aliases, List<String> sources,
                           LocalDate verifiedOn, String status) {}
    public record Option(String id, String text) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Question(String id, String text, List<Option> options, String answer, String materialId, String explanation) {
        public String correctOptionText() {
            return options.stream().filter(option -> option.id.equals(answer)).findFirst().orElseThrow().text;
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record QuizSet(String version, List<Question> questions, List<Question> finalQuestions) {
        public List<Question> questionsFor(String kind) {
            return "after".equals(kind) && finalQuestions != null ? finalQuestions : questions;
        }
    }
    public record Bundle(String version, boolean demo, List<Source> sources, List<Contact> contacts,
                         List<Material> materials, QuizSet quiz) {
        public Material material(String id) {
            return materials.stream().filter(m -> m.id.equals(id)).findFirst().orElseThrow();
        }

        public Source source(String id) {
            return sources.stream().filter(s -> s.id.equals(id)).findFirst().orElseThrow();
        }

        public List<Material> eligible(String topic) {
            return materials.stream().filter(m -> (topic == null || m.topic.equals(topic))
                    && m.status.equals(demo ? "demo" : "verified")).toList();
        }
    }

    public record Search(Bundle bundle, List<Material> materials, String ageTopic, boolean exactTopic) {}
    public record Ref(String version, String id) {}
    private record SearchHit(Material material, long phrases) {}

    private final JdbcClient db;
    private final TransactionTemplate tx;
    private final JsonMapper json;
    private final Clock clock;
    private final Settings settings;

    public Knowledge(JdbcClient db, TransactionTemplate tx, JsonMapper json, Clock clock, Settings settings) {
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
        this.settings = settings;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (args.containsOption("import-content") || args.containsOption("export-report")) {
            return;
        }
        if (!settings.live() && activeVersion().isEmpty()) {
            try (var stream = getClass().getResourceAsStream("/content/starter.json")) {
                Bundle starter = json.readValue(stream, Bundle.class);
                var demoMaterials = starter.eligible(null).stream().map(m -> new Material(m.id, m.topic, m.title,
                        m.audience, m.minAge, m.maxAge, m.body, m.simple, m.aliases, m.sources, m.verifiedOn, "demo")).toList();
                importDocument(json.writeValueAsBytes(new Bundle("demo-" + starter.version, true, starter.sources,
                        starter.contacts, demoMaterials, starter.quiz)));
            }
        }
        Bundle bundle = active();
        if (settings.live()) {
            validateCoverage(bundle);
        }
    }

    public String importDocument(byte[] data) {
        require(data.length > 0 && data.length <= 1_000_000, "file size");
        Bundle bundle;
        try {
            bundle = json.readValue(data, Bundle.class);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid content JSON");
        }
        validate(bundle);
        String document = json.writeValueAsString(bundle);
        String fingerprint = fingerprint(document);
        tx.executeWithoutResult(status -> {
            db.sql("SELECT pg_advisory_xact_lock(1904372101)").query((rs, n) -> true).single();
            var old = db.sql("SELECT fingerprint FROM content_version WHERE version = :v")
                    .param("v", bundle.version).query(String.class).optional();
            if (old.isPresent()) {
                require(old.get().equals(fingerprint), "version already used for different content");
                return;
            }
            require(!db.sql("""
                    SELECT EXISTS(SELECT 1 FROM content_version
                        WHERE demo=:demo AND document->'quiz'->>'version'=:set
                        AND document->'quiz' <> CAST(:quiz AS jsonb))
                    """).param("demo", bundle.demo).param("set", bundle.quiz.version)
                    .param("quiz", json.writeValueAsString(bundle.quiz)).query(Boolean.class).single(), "quiz set version already used");
            db.sql("INSERT INTO content_version(version, fingerprint, demo, document) VALUES (:v,:f,:d,CAST(:j AS jsonb))")
                    .param("v", bundle.version).param("f", fingerprint).param("d", bundle.demo).param("j", document).update();
            for (Material m : bundle.materials) {
                db.sql("""
                        INSERT INTO material(version,id,topic,title,aliases,body,min_age,max_age,status)
                        VALUES (:v,:id,:topic,:title,:aliases,:body,:min,:max,:status)
                        """).param("v", bundle.version).param("id", m.id).param("topic", m.topic)
                        .param("title", normalize(m.title)).param("aliases", String.join("\n", m.aliases.stream().map(Knowledge::searchText).toList()))
                        .param("body", normalize(m.body)).param("min", m.minAge, java.sql.Types.INTEGER)
                        .param("max", m.maxAge, java.sql.Types.INTEGER).param("status", m.status).update();
            }
            db.sql("UPDATE content_version SET active=false WHERE demo=:d AND active").param("d", bundle.demo).update();
            db.sql("UPDATE content_version SET active=true WHERE version=:v").param("v", bundle.version).update();
        });
        return bundle.version;
    }

    private java.util.Optional<String> activeVersion() {
        return db.sql("SELECT version FROM content_version WHERE active AND demo=:d")
                .param("d", !settings.live()).query(String.class).optional();
    }

    public Bundle active() {
        return version(activeVersion().orElseThrow(() -> new IllegalStateException("Import an eligible knowledge bundle")));
    }

    public Bundle version(String version) {
        return db.sql("SELECT document::text FROM content_version WHERE version=:v").param("v", version)
                .query((rs, n) -> json.readValue(rs.getString(1), Bundle.class)).single();
    }

    public Search search(String query, Integer age) {
        Bundle bundle = active();
        String tokens = searchText(query);
        String[] words = tokens.split("\\s+");
        Set<String> stop = Set.of("как", "что", "мне", "они", "это", "можно", "хочу", "если", "могу", "будет", "где",
                "когда", "есть", "или", "кому", "кто", "какой", "какая", "какие", "надо", "нужно", "может", "лет");
        String expression = java.util.Arrays.stream(words).filter(s -> s.length() >= 3 && !stop.contains(s))
                .distinct().limit(18).collect(Collectors.joining(" | "));
        if (expression.isEmpty()) {
            return new Search(bundle, List.of(), null, false);
        }
        List<SearchHit> hits = db.sql("""
                WITH q AS (SELECT to_tsquery('pg_catalog.russian', :q) AS query)
                SELECT m.id, matches.phrases FROM material m CROSS JOIN q
                CROSS JOIN LATERAL (
                    SELECT count(*) AS phrases FROM unnest(string_to_array(m.aliases,chr(10))) AS a(alias)
                    WHERE strpos(a.alias,' ') > 0 AND strpos(' ' || :phrase || ' ',' ' || a.alias || ' ') > 0
                ) AS matches
                WHERE m.version=:version AND m.status=:status AND m.search_vector @@ q.query
                  AND (m.min_age IS NULL OR :age IS NULL OR :age BETWEEN m.min_age AND m.max_age)
                  AND (matches.phrases > 0 OR ts_rank(m.search_vector,q.query) >= 0.13)
                ORDER BY matches.phrases DESC, ts_rank(m.search_vector,q.query) DESC, m.id LIMIT 5
                """).param("version", bundle.version).param("status", bundle.demo ? "demo" : "verified")
                .param("q", expression).param("phrase", tokens).param("age", age, java.sql.Types.INTEGER)
                .query((rs, n) -> new SearchHit(bundle.material(rs.getString(1)), rs.getLong(2))).list();
        if (hits.isEmpty()) {
            return new Search(bundle, List.of(), null, false);
        }
        SearchHit best = hits.getFirst();
        boolean exactTopic = best.phrases > 0 && hits.stream().noneMatch(hit ->
                hit.phrases == best.phrases && !hit.material.topic.equals(best.material.topic));
        String ageTopic = age == null && best.material.minAge != null ? best.material.topic : null;
        var materials = hits.stream().map(SearchHit::material).filter(m -> age != null || m.minAge == null).limit(3).toList();
        return new Search(bundle, materials, ageTopic, exactTopic);
    }

    public static String normalize(String text) {
        return text.strip().toLowerCase(java.util.Locale.ROOT).replace('ё', 'е').replaceAll("(?U)\\s+", " ");
    }

    private static String searchText(String text) {
        return normalize(normalize(text).replaceAll("[^а-яa-z0-9 ]", " "));
    }

    private void validate(Bundle b) {
        require(b != null && pattern(b.version, VERSION), "bundle version");
        Map<String, Source> sources = unique(b.sources, Source::id, "sources");
        for (Source s : sources.values()) {
            require(nonempty(s.title, 150) && validUrl(s.url), "source fields");
        }
        for (Contact c : unique(b.contacts, Contact::id, "contacts").values()) {
            require(nonempty(c.name, 150) && nonempty(c.area, 150) && nonempty(c.purpose, 280)
                    && nonempty(c.contact, 280) && sources.containsKey(c.source) && verified(c.verifiedOn), "contact fields");
        }
        Map<String, List<Material>> groups = new java.util.HashMap<>();
        for (Material m : unique(b.materials, Material::id, "materials").values()) {
            require(REQUIRED.contains(m.topic) && nonempty(m.title, 150) && nonempty(m.audience, 220)
                    && nonempty(m.body, 1000) && nonempty(m.simple, 700) && verified(m.verifiedOn)
                    && m.aliases != null && !m.aliases.isEmpty() && m.aliases.size() <= 30
                    && m.aliases.stream().allMatch(a -> nonempty(a, 100))
                    && m.sources != null && !m.sources.isEmpty() && m.sources.size() <= 3
                    && m.sources.stream().allMatch(sources::containsKey)
                    && (b.demo ? "demo".equals(m.status) : "verified".equals(m.status) || "draft".equals(m.status)), "material fields");
            require((m.minAge == null && m.maxAge == null) || (m.minAge != null && m.maxAge != null
                    && m.minAge >= 14 && m.maxAge <= 25 && m.minAge <= m.maxAge), "age range");
            if (!"draft".equals(m.status) && m.minAge != null) {
                List<Material> group = groups.computeIfAbsent(m.topic, k -> new ArrayList<>());
                require(group.stream().noneMatch(other -> other.minAge <= m.maxAge && m.minAge <= other.maxAge), "overlapping age ranges");
                group.add(m);
            }
        }
        if (!b.demo) {
            validateCoverage(b);
        }
        require(b.quiz != null && pattern(b.quiz.version, VERSION), "quiz version");
        Set<String> reviewedMaterials = b.eligible(null).stream().map(Material::id).collect(Collectors.toSet());
        boolean separateForms = b.quiz.finalQuestions != null;
        var entryIds = validateQuestions(b.quiz.questions, reviewedMaterials, separateForms);
        if (separateForms) {
            var finalIds = validateQuestions(b.quiz.finalQuestions, reviewedMaterials, true);
            require(java.util.Collections.disjoint(entryIds, finalIds), "questions shared between quiz forms");
        }
    }

    private static Set<String> validateQuestions(List<Question> questions, Set<String> reviewedMaterials, boolean reviewRequired) {
        require(questions != null && questions.size() >= 2 && questions.size() <= 10, "quiz size");
        var byId = unique(questions, Question::id, "questions");
        for (Question q : byId.values()) {
            require(nonempty(q.text, 350) && q.options != null && q.options.size() >= 2 && q.options.size() <= 4, "question");
            var options = unique(q.options, Option::id, "options");
            require(options.containsKey(q.answer) && options.values().stream().allMatch(o -> nonempty(o.text, 40)), "question options");
            if (reviewRequired || q.explanation != null || q.materialId != null) {
                require(nonempty(q.text, 130) && nonempty(q.explanation, 180) && reviewedMaterials.contains(q.materialId), "question review");
            }
        }
        return byId.keySet();
    }

    private static void validateCoverage(Bundle b) {
        Set<String> covered = b.eligible(null).stream().map(Material::topic).collect(Collectors.toSet());
        require(covered.containsAll(REQUIRED) && !b.contacts.isEmpty(), "missing required topics or contacts");
        for (String topic : REQUIRED) {
            var materials = b.eligible(topic);
            require(materials.stream().anyMatch(m -> m.minAge == null) || java.util.stream.IntStream.rangeClosed(14, 25)
                    .allMatch(age -> materials.stream().anyMatch(m -> m.minAge <= age && age <= m.maxAge)), "incomplete age coverage");
        }
    }

    private boolean verified(LocalDate date) {
        return date != null && !date.isAfter(LocalDate.now(clock));
    }

    private static <T> Map<String, T> unique(List<T> list, Function<T, String> id, String field) {
        require(list != null && !list.isEmpty(), field);
        Set<String> seen = new HashSet<>();
        for (T item : list) {
            require(item != null && pattern(id.apply(item), ID) && seen.add(id.apply(item)), field);
        }
        return list.stream().collect(Collectors.toMap(id, Function.identity()));
    }

    private static boolean pattern(String value, String regex) {
        return value != null && value.matches(regex);
    }

    private static boolean nonempty(String value, int limit) {
        return value != null && !value.isBlank() && value.length() <= limit;
    }

    private static boolean validUrl(String value) {
        try {
            URI uri = URI.create(value);
            return "https".equals(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static void require(boolean valid, String field) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid content: " + field);
        }
    }

    private static String fingerprint(String document) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(document.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
