package ru.pravo.config;

import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import ru.pravo.knowledge.Knowledge;

@Component
@Order(1)
public class LocalCommands implements ApplicationRunner {
    private final Knowledge knowledge;

    public LocalCommands(Knowledge knowledge) {
        this.knowledge = knowledge;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (args.containsOption("import-content")) {
            Path file = Path.of(required(args, "import-content"));
            if (Files.size(file) > 1_000_000) {
                throw new IllegalArgumentException("Content file exceeds 1 MB");
            }
            try (var stream = Files.newInputStream(file)) {
                System.out.println("Imported content version " + knowledge.importDocument(stream.readNBytes(1_000_001)));
            }
        }
    }

    public static boolean requested(String[] args) {
        return java.util.Arrays.stream(args).anyMatch(a -> a.equals("--import-content") || a.startsWith("--import-content="));
    }

    private static String required(ApplicationArguments args, String option) {
        var values = args.getOptionValues(option);
        if (values == null || values.size() != 1 || values.getFirst().isBlank()) {
            throw new IllegalArgumentException("Expected --" + option + "=VALUE");
        }
        return values.getFirst();
    }
}
