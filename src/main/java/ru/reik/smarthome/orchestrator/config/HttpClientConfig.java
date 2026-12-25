package ru.reik.smarthome.orchestrator.config;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import ru.reik.smarthome.orchestrator.config.homeassistant.HomeAssistantProperties;
import ru.reik.smarthome.orchestrator.config.llm.LlmProperties;

import java.net.InetSocketAddress;
import java.net.Proxy;
import java.time.Duration;

@Configuration
public class HttpClientConfig {

    @Bean
    @Qualifier("telegramRestClient")
    public RestClient telegramRestClient(TelegramBotProperties telegramBotProperties, ExternalProxyProperties proxyProperties) {
        return RestClient.builder()
                .requestFactory(createExternalRequestFactory(proxyProperties))
                .baseUrl(telegramBotProperties.apiUrl() + "/bot" + telegramBotProperties.token())
                .build();
    }

    @Bean
    @Qualifier("telegramFileRestClient")
    public RestClient telegramFileRestClient(TelegramBotProperties telegramBotProperties, ExternalProxyProperties proxyProperties) {
        return RestClient.builder()
                .requestFactory(createExternalRequestFactory(proxyProperties))
                .baseUrl(telegramBotProperties.apiUrl() + "/file/bot" + telegramBotProperties.token())
                .build();
    }

    @Bean
    @Qualifier("homeAssistantClient")
    public RestClient homeAssistantRestClient(HomeAssistantProperties homeAssistantProperties) {
        return RestClient.builder()
                .requestFactory(requestFactory(3, 10))
                .baseUrl(homeAssistantProperties.baseUrl())
                .defaultHeaders(headers -> {
                    headers.setBearerAuth(homeAssistantProperties.longLivedToken());
                    headers.setContentType(MediaType.APPLICATION_JSON);
                })
                .build();
    }

    @Bean
    @Qualifier("homeAssistantTemplateRestClient")
    public RestClient homeAssistantTemplateRestClient(@Qualifier("homeAssistantClient") RestClient homeAssistantClient) {
        return homeAssistantClient.mutate().requestFactory(requestFactory(3, 5)).build();
    }

    @Bean
    @Qualifier("llmClient")
    public RestClient llmClient(LlmProperties  llmProperties, ExternalProxyProperties proxyProperties) {
        return RestClient.builder()
                .requestFactory(createExternalRequestFactory(proxyProperties))
                .baseUrl(llmProperties.baseUrl())
                .defaultHeaders(headers -> {
                    headers.setBearerAuth(llmProperties.apiKey());
                    headers.setContentType(MediaType.APPLICATION_JSON);
                })
                .build();
    }

    @Bean
    @Qualifier("speechToTextRestClient")
    public RestClient speechToTextRestClient(SpeechToTextProperties speechToTextProperties) {
        return RestClient.builder()
                .requestFactory(requestFactory(10, 60))
                .baseUrl(speechToTextProperties.baseUrl())
                .defaultHeaders(headers -> {
                    headers.set("X-API-Key", speechToTextProperties.apiKey());
                    headers.setContentType(MediaType.MULTIPART_FORM_DATA);
                })
                .build();
    }

    private SimpleClientHttpRequestFactory requestFactory(int connectSeconds, int readSeconds) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofSeconds(connectSeconds));
        factory.setReadTimeout(Duration.ofSeconds(readSeconds));
        return factory;
    }

    private SimpleClientHttpRequestFactory createExternalRequestFactory(ExternalProxyProperties proxyProperties) {
        SimpleClientHttpRequestFactory factory = requestFactory(10, 60);

        if (proxyProperties.enabled()) {
            InetSocketAddress address = new InetSocketAddress(proxyProperties.host(), proxyProperties.port());
            Proxy proxy = new Proxy(Proxy.Type.SOCKS, address);

            factory.setProxy(proxy);
        }

        return factory;
    }
}
