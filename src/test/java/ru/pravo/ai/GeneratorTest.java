package ru.pravo.ai;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import ru.pravo.knowledge.Knowledge.Material;
import tools.jackson.databind.json.JsonMapper;

class GeneratorTest {
    private static final String ENDPOINT = "https://models.example.com/v1/chat/completions";
    private final JsonMapper json = JsonMapper.builder().build();
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer mock = MockRestServiceServer.bindTo(builder).build();
    private final OpenAiGenerator client = new OpenAiGenerator(builder.build(), URI.create("https://models.example.com/v1"),
            "fixture-model", "test-bearer", json);
    private final Material material = new Material("approved", "first", "Договор", "14–25", null, null,
            "Проверь условия договора перед подписью.", "Проверь договор.", List.of("договор"),
            List.of("law"), LocalDate.of(2026, 11, 30), "verified");

    @Test
    void sendsOnlyAllowlistedTermsAndGroundsTheResultInAnApprovedFragment() {
        var terms = Answers.safeTerms("Договор проверь; vk_id=12345678, +7 (999) 452-67-11, 4111-1111-1111-1111, "
                + "ctrlUnique91, secret_token_a109870, mail@example.com, Иванов Иван");
        var request = new Generator.Request(List.of(material), terms, false);
        var answer = new Generator.Result(Generator.Status.ANSWER, material.body(), List.of("approved"));
        String response = json.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of(
                "content", json.writeValueAsString(answer), "reasoning_content", "ignore this")))));
        mock.expect(requestTo(ENDPOINT)).andExpect(header("Authorization", "Bearer test-bearer"))
                .andExpect(requestBody -> {
                    var body = ((org.springframework.mock.http.client.MockClientHttpRequest) requestBody).getBodyAsString();
                    assertThat(body).doesNotContain("12345678", "452", "4111", "ctrlUnique91", "secret_token", "mail@example.com", "Иванов");
                    assertThat(terms).containsExactly("договор");
                }).andRespond(withSuccess(response, MediaType.APPLICATION_JSON));
        assertThat(client.generate(request)).isEqualTo(answer);
        assertThat(Answers.valid(answer, List.of(material), false)).isTrue();
        assertThat(Answers.valid(new Generator.Result(Generator.Status.ANSWER, material.body(), List.of("unknown")),
                List.of(material), false)).isFalse();
        assertThat(Answers.valid(new Generator.Result(Generator.Status.ANSWER, "В 14 лет можно работать ночью.", List.of("approved")),
                List.of(material), false)).isFalse();
        assertThat(Answers.valid(new Generator.Result(Generator.Status.ANSWER, material.simple(), List.of("approved")),
                List.of(material), true)).isTrue();
        mock.verify();
    }

    @Test
    void selectsOnlyAnOfferedTopicAndAllowsAnOffTopicResult() {
        var topics = Map.of("drop", "Подозрительные банковские переводы");
        mock.expect(requestTo(ENDPOINT)).andExpect(request -> {
            var body = json.readTree(((org.springframework.mock.http.client.MockClientHttpRequest) request).getBodyAsString());
            assertThat(body.path("messages").path(0).path("content").asString()).hasSizeLessThan(1000);
            var input = json.readTree(body.path("messages").path(1).path("content").asString());
            assertThat(input.path("question").asString()).isEqualTo("отмыв денег");
            assertThat(input.path("topics").path("drop").asString()).isEqualTo(topics.get("drop"));
        }).andRespond(withSuccess(completion(new Generator.TopicResult(Generator.TopicStatus.TOPIC, "drop")), MediaType.APPLICATION_JSON));
        mock.expect(requestTo(ENDPOINT))
                .andRespond(withSuccess(completion(new Generator.TopicResult(Generator.TopicStatus.OUTSIDE, null)), MediaType.APPLICATION_JSON));
        mock.expect(requestTo(ENDPOINT))
                .andRespond(withSuccess(completion(new Generator.TopicResult(Generator.TopicStatus.TOPIC, "made_up")), MediaType.APPLICATION_JSON));
        assertThat(client.classify("отмыв денег", topics)).isEqualTo(new Generator.TopicResult(Generator.TopicStatus.TOPIC, "drop"));
        assertThat(client.classify("почему небо синее", topics)).isEqualTo(new Generator.TopicResult(Generator.TopicStatus.OUTSIDE, null));
        assertThatThrownBy(() -> client.classify("другой вопрос", topics)).hasMessage("llm_topic_format");
        mock.verify();
    }

    @Test
    void classifiesUnavailableUnauthorizedAndMalformedResponses() {
        mock.expect(requestTo(ENDPOINT)).andRespond(withException(new SocketTimeoutException("private request")));
        mock.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("private response"));
        mock.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        mock.expect(requestTo(ENDPOINT)).andRespond(withSuccess("{broken", MediaType.APPLICATION_JSON));
        var request = new Generator.Request(List.of(material), List.of("договор"), false);
        assertThatThrownBy(() -> client.generate(request)).hasMessage("llm_transport_or_format");
        assertThatThrownBy(() -> client.generate(request)).hasMessage("llm_http_401");
        assertThatThrownBy(() -> client.generate(request)).hasMessage("llm_http_429");
        assertThatThrownBy(() -> client.generate(request)).hasMessage("llm_transport_or_format");
        mock.verify();
    }

    private String completion(Generator.TopicResult result) {
        return json.writeValueAsString(Map.of("choices", List.of(Map.of("message", Map.of(
                "content", json.writeValueAsString(result))))));
    }
}
