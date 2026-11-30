package ru.pravo.vk;

import java.util.Optional;
import tools.jackson.databind.JsonNode;

public record VkMessage(long peer, long id, String text, String payload, boolean hasAttachment) {
    public static Optional<VkMessage> parse(JsonNode event, long group) {
        if (!event.path("type").asString("").equals("message_new") || event.path("group_id").asLong(0) != group) {
            return Optional.empty();
        }
        JsonNode message = event.path("object").path("message");
        long from = message.path("from_id").asLong(0);
        long peer = message.path("peer_id").asLong(0);
        if (from <= 0 || from != peer || peer >= 2_000_000_000L || message.path("out").asInt(0) != 0) {
            return Optional.empty();
        }
        long id = message.path("conversation_message_id").asLong(0);
        if (id <= 0) {
            throw new IllegalArgumentException("missing VK conversation message ID");
        }
        return Optional.of(new VkMessage(peer, id, message.path("text").asString(""),
                message.hasNonNull("payload") ? message.path("payload").asString("") : null,
                message.path("attachments").size() > 0 || message.path("fwd_messages").size() > 0));
    }

    @Override
    public String toString() {
        return "VkMessage[redacted]";
    }
}
