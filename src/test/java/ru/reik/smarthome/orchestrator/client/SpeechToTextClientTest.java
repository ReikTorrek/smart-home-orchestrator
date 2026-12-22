package ru.reik.smarthome.orchestrator.client;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class SpeechToTextClientTest {
    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "{\"text\":null}", "{\"text\":\"  \"}", "{\"text\":42}"})
    void treatsResponsesWithoutRecognizedTextAsEmpty(String body) {
        RestClient.Builder builder = RestClient.builder().baseUrl("http://stt.test");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://stt.test/transcribe")).andRespond(withSuccess(body, MediaType.APPLICATION_JSON));

        assertEquals("", new SpeechToTextClient(builder.build()).transcribe(new byte[]{1}, "audio/ogg"));
        server.verify();
    }
}
