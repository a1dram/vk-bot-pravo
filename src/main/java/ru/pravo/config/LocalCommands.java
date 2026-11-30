package ru.pravo.config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import ru.pravo.knowledge.Knowledge;
import ru.pravo.reporting.Report;

@Component
@Order(1)
public class LocalCommands implements ApplicationRunner {
    private final Knowledge knowledge;
    private final Report report;

    public LocalCommands(Knowledge knowledge, Report report) {
        this.knowledge = knowledge;
        this.report = report;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        if (args.containsOption("import-content")) {
            if (args.containsOption("export-report")) {
                throw new IllegalArgumentException("Run only one local command at a time");
            }
            Path file = Path.of(required(args, "import-content"));
            if (Files.size(file) > 1_000_000) {
                throw new IllegalArgumentException("Content file exceeds 1 MB");
            }
            try (var stream = Files.newInputStream(file)) {
                System.out.println("Imported content version " + knowledge.importDocument(stream.readNBytes(1_000_001)));
            }
        } else if (args.containsOption("export-report")) {
            var from = LocalDate.parse(required(args, "from"));
            var to = LocalDate.parse(required(args, "to"));
            var rows = report.rows(from, to);
            try (var writer = Files.newBufferedWriter(Path.of(required(args, "export-report")),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                Report.write(rows, writer);
            }
            System.out.println("Report exported");
        }
    }

    public static boolean requested(String[] args) {
        return java.util.Arrays.stream(args).anyMatch(a -> a.equals("--import-content") || a.startsWith("--import-content=")
                || a.equals("--export-report") || a.startsWith("--export-report="));
    }

    private static String required(ApplicationArguments args, String option) {
        var values = args.getOptionValues(option);
        if (values == null || values.size() != 1 || values.getFirst().isBlank()) {
            throw new IllegalArgumentException("Expected --" + option + "=VALUE");
        }
        return values.getFirst();
    }
}
