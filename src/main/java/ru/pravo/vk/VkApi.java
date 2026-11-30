package ru.pravo.vk;

import java.net.URI;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;
import ru.pravo.config.Http;
import ru.pravo.config.Settings;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Component
public class VkApi {
    public record Server(URI address, String key, String ts) {
        @Override public String toString() { return "Server[redacted]"; }
    }

    public record Batch(int failure, String ts, List<JsonNode> updates) {}

    public static final class Failure extends RuntimeException {
        public final boolean retryable;
        public final String code;

        Failure(String code, boolean retryable) {
            super(code);
            this.code = code;
            this.retryable = retryable;
        }
    }

    private final Settings.Vk settings;
    private final JsonMapper json;
    private final RestClient methods;
    private final RestClient poll;
    private final String base;

    @org.springframework.beans.factory.annotation.Autowired
    public VkApi(Settings settings, JsonMapper json) {
        this(settings.vk(), json, Http.client(settings.connectTimeout(), settings.vk().sendTimeout()),
                Http.client(settings.connectTimeout(), settings.vk().pollTimeout()), "https://api.vk.com/method/");
    }

    VkApi(Settings.Vk settings, JsonMapper json, RestClient methods, RestClient poll, String base) {
        this.settings = settings;
        this.json = json;
        this.methods = methods;
        this.poll = poll;
        this.base = base;
    }

    public Server server() {
        var args = new LinkedMultiValueMap<String, String>();
        args.add("group_id", Long.toString(settings.groupId()));
        JsonNode response = method("groups.getLongPollServer", args);
        try {
            URI address = URI.create(response.path("server").asString(""));
            String host = address.getHost();
            if (!"https".equals(address.getScheme()) || host == null
                    || !(host.endsWith(".vk.com") || host.endsWith(".vk.ru") || host.endsWith(".vkuser.net")
                    || host.endsWith(".userapi.com") || host.endsWith(".vkontakte.ru"))
                    || address.getUserInfo() != null || address.getQuery() != null || address.getFragment() != null) {
                throw new Failure("vk_server_format", false);
            }
            String key = response.path("key").asString("");
            if (key.isBlank()) {
                throw new Failure("vk_server_format", false);
            }
            return new Server(address, key, ts(response));
        } catch (IllegalArgumentException ex) {
            throw new Failure("vk_server_format", false);
        }
    }

    public Batch poll(Server server, String position) {
        URI uri = UriComponentsBuilder.fromUri(server.address)
                .queryParam("act", "a_check").queryParam("key", "{key}").queryParam("ts", "{ts}")
                .queryParam("wait", settings.waitSeconds()).encode().buildAndExpand(server.key, position).toUri();
        JsonNode body = request(() -> poll.get().uri(uri).retrieve().body(String.class));
        if (body.has("failed")) {
            int failure = body.path("failed").asInt(-1);
            return switch (failure) {
                case 1 -> new Batch(failure, ts(body), List.of());
                case 2, 3 -> new Batch(failure, null, List.of());
                default -> throw new Failure("vk_poll_format", false);
            };
        }
        JsonNode updates = body.path("updates");
        if (!updates.isArray()) {
            throw new Failure("vk_poll_format", false);
        }
        return new Batch(0, ts(body), updates.valueStream().toList());
    }

    public void send(long peer, int randomId, Reply reply) {
        var args = new LinkedMultiValueMap<String, String>();
        args.add("peer_id", Long.toString(peer));
        args.add("random_id", Integer.toString(randomId));
        args.add("message", reply.text());
        args.add("keyboard", reply.keyboard(json));
        if (!reply.bold().isEmpty()) {
            args.add("format_data", reply.formatData(json));
        }
        JsonNode response;
        try {
            response = method("messages.send", args);
        } catch (Failure e) {
            if (!e.code.equals("vk_format_data")) {
                throw e;
            }
            args.remove("format_data");
            response = method("messages.send", args);
        }
        if (!response.isIntegralNumber() || response.asLong(0) <= 0) {
            throw new Failure("vk_send_format", false);
        }
    }

    private JsonNode method(String name, LinkedMultiValueMap<String, String> args) {
        args.set("access_token", settings.token());
        args.set("v", settings.apiVersion());
        JsonNode body = request(() -> methods.post().uri(base + name).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(args).retrieve().body(String.class));
        if (body.has("error")) {
            JsonNode error = body.path("error");
            int code = error.path("error_code").asInt(-1);
            if (code == 100 && args.containsKey("format_data") && error.path("error_msg").asString("").contains("format_data")) {
                throw new Failure("vk_format_data", false);
            }
            throw new Failure("vk_api_" + code, code == 1 || code == 6 || code == 9 || code == 10 || code == 29);
        }
        if (!body.hasNonNull("response")) {
            throw new Failure("vk_response_format", false);
        }
        return body.path("response");
    }

    private JsonNode request(java.util.function.Supplier<String> fetch) {
        String raw;
        try {
            raw = fetch.get();
        } catch (RestClientResponseException e) {
            int code = e.getStatusCode().value();
            throw new Failure("vk_http_" + code, code == 408 || code == 429 || code >= 500);
        } catch (RestClientException e) {
            throw new Failure("vk_transport", true);
        }
        try {
            JsonNode result = json.readTree(raw);
            if (!result.isObject()) {
                throw new Failure("vk_json_format", false);
            }
            return result;
        } catch (tools.jackson.core.JacksonException | IllegalArgumentException e) {
            throw new Failure("vk_json_format", false);
        }
    }

    private static String ts(JsonNode body) {
        String ts = body.path("ts").asString("");
        if (!ts.matches("[0-9]{1,30}")) {
            throw new Failure("vk_poll_ts", false);
        }
        return ts;
    }
}
