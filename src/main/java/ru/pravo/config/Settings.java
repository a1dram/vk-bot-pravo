package ru.pravo.config;

import java.net.URI;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("pravo")
public record Settings(String mode, String actorKey, Duration connectTimeout, Duration contextTtl,
                       Duration eventRetention, Vk vk, Llm llm) {
    public record Vk(boolean enabled, long groupId, String token, String apiVersion, int waitSeconds,
                     Duration pollTimeout, Duration sendTimeout) {
        @Override public String toString() { return "Vk[redacted]"; }
    }

    public record Llm(String mode, URI baseUrl, String model, String apiKey, Duration timeout) {
        @Override public String toString() { return "Llm[redacted]"; }
    }

    public Settings {
        require("demo".equals(mode) || "live".equals(mode), "APP_MODE");
        require(actorKey != null && actorKey.length() >= 32, "ACTOR_HMAC_KEY");
        require(positive(connectTimeout) && positive(contextTtl), "CONNECT_TIMEOUT / CONTEXT_TTL");
        require(eventRetention != null && eventRetention.compareTo(Duration.ofDays(1)) >= 0, "EVENT_RETENTION");
        require(vk.waitSeconds >= 1 && vk.waitSeconds <= 25
                && vk.pollTimeout.compareTo(Duration.ofSeconds(vk.waitSeconds)) > 0
                && positive(vk.sendTimeout), "VK_POLL_WAIT / VK_POLL_TIMEOUT / VK_SEND_TIMEOUT");
        require(vk.apiVersion.matches("[0-9]+\\.[0-9]+"), "VK_API_VERSION");
        if (vk.enabled) {
            require(vk.groupId > 0 && vk.groupId <= Integer.MAX_VALUE && present(vk.token), "VK_GROUP_ID / VK_BOT_TOKEN");
            require(present(actorKey) && !actorKey.equals("local-demonstration-key-never-use-with-vk"), "ACTOR_HMAC_KEY");
        }
        require("demo".equals(llm.mode) || "live".equals(llm.mode), "LLM_MODE");
        require(positive(llm.timeout), "LLM_TIMEOUT");
        if ("live".equals(llm.mode)) {
            require(llm.baseUrl != null && "https".equals(llm.baseUrl.getScheme()) && llm.baseUrl.getHost() != null
                    && llm.baseUrl.getUserInfo() == null && llm.baseUrl.getQuery() == null
                    && llm.baseUrl.getFragment() == null && present(llm.model) && present(llm.apiKey),
                    "LLM_BASE_URL / LLM_MODEL / LLM_API_KEY");
        }
        if ("live".equals(mode)) {
            require(vk.enabled && "live".equals(llm.mode), "VK_ENABLED / LLM_MODE");
        }
    }

    public boolean live() {
        return "live".equals(mode);
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank() && !value.startsWith("replace-");
    }

    private static boolean positive(Duration value) {
        return value != null && !value.isNegative() && !value.isZero();
    }

    private static void require(boolean valid, String setting) {
        if (!valid) {
            throw new IllegalArgumentException("Invalid configuration: " + setting);
        }
    }

    @Override
    public String toString() {
        return "Settings[redacted]";
    }
}
