package ru.pravo.config;

import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

public final class Http {
    private Http() {}

    public static RestClient client(Duration connect, Duration read) {
        var client = HttpClient.newBuilder().connectTimeout(connect).followRedirects(HttpClient.Redirect.NEVER).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(read);
        return RestClient.builder().requestFactory(factory).build();
    }
}
