package io.kestra.plugin.xcpng;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

class XoClientTest {
    private static XoClient client() {
        return XoClientFactory.create(new XoConnection("http://127.0.0.1:1/rest/v0", "t", null, null, false, Duration.ofSeconds(2), Duration.ofSeconds(5)));
    }

    @Test
    void every_request_shares_one_http_client() {
        try (var client = client()) {
            assertThat(client.apiClient().getHttpClient(), sameInstance(client.apiClient().getHttpClient()));
        }
    }

    @Test
    void a_closed_client_refuses_new_requests_instead_of_building_a_new_http_client() {
        var client = client();
        client.close();
        client.close();

        var e = assertThrows(IllegalStateException.class, () -> client.apiClient().getHttpClient());

        assertThat(e.getMessage(), containsString("closed"));
    }
}
