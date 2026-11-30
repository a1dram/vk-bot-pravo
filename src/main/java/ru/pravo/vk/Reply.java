package ru.pravo.vk;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

public record Reply(String text, long revision, List<Button> buttons, List<Bold> bold) {
    public record Button(String label, String action) {}
    public record Bold(int start, int end) {}

    public Reply(String text, long revision, List<Button> buttons) {
        this(text, revision, buttons, List.of());
    }

    public String formatData(JsonMapper json) {
        var items = bold.stream().map(span -> Map.of("type", "bold",
                "offset", text.codePointCount(0, span.start), "length", text.codePointCount(span.start, span.end))).toList();
        return json.writeValueAsString(Map.of("version", "1", "items", items));
    }

    public String keyboard(JsonMapper json) {
        List<List<Map<String, Object>>> rows = new ArrayList<>();
        for (int i = 0; i < buttons.size(); i += 2) {
            rows.add(buttons.subList(i, Math.min(i + 2, buttons.size())).stream().map(button ->
                    Map.<String, Object>of("color", "secondary", "action", Map.of(
                            "type", "text", "label", button.label,
                            "payload", json.writeValueAsString(Map.of("r", revision, "a", button.action))))).toList());
        }
        return json.writeValueAsString(Map.of("one_time", false, "buttons", rows));
    }

    @Override
    public String toString() {
        return "Reply[redacted]";
    }
}
