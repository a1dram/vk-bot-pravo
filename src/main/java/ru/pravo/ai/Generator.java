package ru.pravo.ai;

import java.util.List;
import java.util.Map;
import ru.pravo.knowledge.Knowledge.Material;

@FunctionalInterface
public interface Generator {
    enum Status { ANSWER, CLARIFY, NO_ANSWER }
    record Result(Status status, String text, List<String> fragmentIds) {}
    record Request(List<Material> fragments, List<String> terms, boolean simpler) {}

    enum TopicStatus { TOPIC, CLARIFY, OUTSIDE }
    record TopicResult(TopicStatus status, String topic) {
        boolean validFor(Map<String, String> topics) {
            return status != null && (status == TopicStatus.TOPIC
                    ? topic != null && topics.containsKey(topic)
                    : topic == null || topic.isBlank());
        }
    }

    Result generate(Request request);

    static Map<String, String> fragment(Material material) {
        return Map.of("id", material.id(), "topic", material.title(), "text", material.body(), "simple", material.simple());
    }
}
