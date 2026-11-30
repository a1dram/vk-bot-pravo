package ru.pravo.vk;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import ru.pravo.config.Settings;
import tools.jackson.databind.json.JsonMapper;

class VkContractTest {
    private final JsonMapper json = JsonMapper.builder().build();
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer mock = MockRestServiceServer.bindTo(builder).build();
    private final VkApi api = new VkApi(new Settings.Vk(true, 23, "synthetic-token", "5.199", 20,
            Duration.ofSeconds(27), Duration.ofSeconds(5)), json, builder.build(), builder.build(), "https://api.vk.com/method/");

    @Test
    void parsesOnlyPersonalIncomingMessagesWithStableId() {
        var event = json.readTree("""
                {"group_id":23,"type":"message_new","object":{"message":{
                    "from_id":700,"peer_id":700,"out":0,"conversation_message_id":14,
                    "text":"начать","payload":"{\\"a\\":\\"menu\\",\\"r\\":1}","attachments":[{}]}}}
                """);
        assertThat(VkMessage.parse(event, 23)).contains(new VkMessage(700, 14, "начать", "{\"a\":\"menu\",\"r\":1}", true));
        assertThat(VkMessage.parse(event, 3)).isEmpty();
        assertThat(VkMessage.parse(json.readTree(event.toString().replace("\"out\":0", "\"out\":1")), 23)).isEmpty();
        assertThat(VkMessage.parse(json.readTree(event.toString().replace("\"peer_id\":700", "\"peer_id\":2000000001")), 23)).isEmpty();
        assertThat(VkMessage.parse(json.readTree(event.toString().replace("message_new", "message_event")), 23)).isEmpty();
        assertThatThrownBy(() -> VkMessage.parse(json.readTree(event.toString().replace("\"conversation_message_id\":14", "\"id\":14")), 23))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("missing VK conversation message ID");
    }

    @Test
    void sendsTextKeyboardAndFixedRandomIdWithTokenInPostBody() {
        mock.expect(requestTo("https://api.vk.com/method/messages.send")).andExpect(method(HttpMethod.POST))
                .andExpect(content().string(org.hamcrest.Matchers.allOf(
                        org.hamcrest.Matchers.containsString("peer_id=700"), org.hamcrest.Matchers.containsString("random_id=51"),
                        org.hamcrest.Matchers.containsString("keyboard="), org.hamcrest.Matchers.containsString("access_token=synthetic-token"))))
                .andRespond(withSuccess("{\"response\":1}", MediaType.APPLICATION_JSON));
        var reply = new Reply("Привет", 7, List.of(new Reply.Button("В меню", "menu")));
        api.send(700, 51, reply);
        var action = json.readTree(reply.keyboard(json)).path("buttons").path(0).path(0).path("action");
        assertThat(action.path("type").asString()).isEqualTo("text");
        assertThat(json.readTree(action.path("payload").asString()).path("r").asInt()).isEqualTo(7);
        mock.verify();
    }

    @Test
    void sendsNativeBoldRangesAndKeepsTheSameIdOnFormattingRejection() {
        String title = "Как проверить";
        var reply = new Reply("🙂 " + title + "\n\nВакансия", 7, List.of(),
                List.of(new Reply.Bold(3, 3 + title.length())));
        mock.expect(requestTo("https://api.vk.com/method/messages.send")).andExpect(request -> {
            String body = ((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString();
            var format = java.util.Arrays.stream(body.split("&")).filter(pair -> pair.startsWith("format_data="))
                    .findFirst().orElseThrow().substring("format_data=".length());
            var item = json.readTree(java.net.URLDecoder.decode(format, java.nio.charset.StandardCharsets.UTF_8))
                    .path("items").path(0);
            assertThat(item.path("type").asString()).isEqualTo("bold");
            assertThat(item.path("offset").asInt()).isEqualTo(2);
            assertThat(item.path("length").asInt()).isEqualTo(title.length());
            assertThat(body).contains("random_id=51");
        }).andRespond(withSuccess("""
                {"error":{"error_code":100,"error_msg":"format_data contains incorrect JSON"}}
                """, MediaType.APPLICATION_JSON));
        mock.expect(requestTo("https://api.vk.com/method/messages.send")).andExpect(request -> {
            String body = ((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString();
            assertThat(body).contains("random_id=51").doesNotContain("format_data");
        }).andRespond(withSuccess("{\"response\":1}", MediaType.APPLICATION_JSON));
        api.send(700, 51, reply);
        mock.verify();
    }

    @Test
    void followsAllThreeLongPollFailureContracts() {
        String check = "https://lp.vk.com/path?act=a_check&key=synthetic-key&ts=10&wait=20";
        mock.expect(requestTo("https://api.vk.com/method/groups.getLongPollServer"))
                .andRespond(withSuccess("{\"response\":{\"server\":\"https://lp.vk.com/path\",\"key\":\"synthetic-key\",\"ts\":\"10\"}}", MediaType.APPLICATION_JSON));
        mock.expect(requestTo(check)).andRespond(withSuccess("{\"failed\":1,\"ts\":\"11\"}", MediaType.APPLICATION_JSON));
        mock.expect(requestTo(check)).andRespond(withSuccess("{\"failed\":2}", MediaType.APPLICATION_JSON));
        mock.expect(requestTo(check)).andRespond(withSuccess("{\"failed\":3}", MediaType.APPLICATION_JSON));
        var server = api.server();
        assertThat(LongPoll.next("10", "20", api.poll(server, "10"))).isEqualTo(new LongPoll.Cursor("11", true));
        assertThat(LongPoll.next("10", "20", api.poll(server, "10"))).isEqualTo(new LongPoll.Cursor("10", false));
        assertThat(LongPoll.next("10", "20", api.poll(server, "10"))).isEqualTo(new LongPoll.Cursor("20", true));
        mock.verify();
    }

    @Test
    void distinguishesHttpRateLimitApiAuthAndMalformedJsonWithoutDiagnostics() {
        var reply = new Reply("fixture only", 1, List.of());
        var server = new VkApi.Server(URI.create("https://lp.vk.com/path"), "private-key", "10");
        mock.expect(requestTo("https://api.vk.com/method/messages.send")).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        mock.expect(requestTo("https://api.vk.com/method/messages.send"))
                .andRespond(withSuccess("{\"error\":{\"error_code\":5,\"error_msg\":\"private-token\"}}", MediaType.APPLICATION_JSON));
        mock.expect(requestTo("https://lp.vk.com/path?act=a_check&key=private-key&ts=10&wait=20"))
                .andRespond(withSuccess("[broken", MediaType.APPLICATION_JSON));
        mock.expect(requestTo("https://api.vk.com/method/messages.send")).andRespond(withServerError());
        assertThatThrownBy(() -> api.send(700, 51, reply)).isInstanceOfSatisfying(VkApi.Failure.class,
                e -> assertThat(e.retryable).isTrue()).hasMessage("vk_http_429");
        assertThatThrownBy(() -> api.send(700, 51, reply)).isInstanceOfSatisfying(VkApi.Failure.class,
                e -> assertThat(e.retryable).isFalse()).hasMessage("vk_api_5");
        assertThatThrownBy(() -> api.poll(server, "10")).hasMessage("vk_json_format");
        assertThatThrownBy(() -> api.send(700, 51, reply)).hasMessage("vk_http_500");
        mock.verify();
    }
}
