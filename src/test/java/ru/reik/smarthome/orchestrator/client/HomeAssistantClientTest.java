package ru.reik.smarthome.orchestrator.client;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class HomeAssistantClientTest {
    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://ha.test");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final RestClient restClient = builder.build();
    private final HomeAssistantClient client = new HomeAssistantClient(restClient, restClient, JsonMapper.builder().build());

    @Test
    void readsRoomsAndDeviceNamesFromTheTemplateResponse() {
        server.expect(requestTo("http://ha.test/api/template")).andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.template", containsString("area_id(id)")))
                .andRespond(withSuccess("""
                        {"rooms":{"bedroom":"Спальня"},"entities":{
                          "light.one":{"roomId":"bedroom","deviceName":"Лента"},
                          "light.two":{"roomId":null,"deviceName":null}}}
                        """, new MediaType("text", "plain", StandardCharsets.UTF_8)));

        var result = client.getRoomMetadata();

        assertThat(result.rooms()).containsEntry("bedroom", "Спальня");
        assertThat(result.entities().get("light.one").roomId()).isEqualTo("bedroom");
        assertThat(result.entities().get("light.one").deviceName()).isEqualTo("Лента");
        assertThat(result.entities().get("light.two").roomId()).isNull();
        server.verify();
    }

    @Test
    void interpretsStateNotFoundAsMissingEntity() {
        server.expect(requestTo("http://ha.test/api/states/light.one")).andExpect(method(HttpMethod.GET))
                .andRespond(withResourceNotFound());

        assertThat(client.getState("light.one")).isEmpty();
        server.verify();
    }
}
