package io.kestra.plugin.xcpng;

import tech.vates.xenorchestra.client.ApiClient;

public final class XoClientFactory {
    private XoClientFactory() {
    }

    public static XoClient create(XoConnection connection) {
        var httpClient = ApiClient.createDefaultHttpClientBuilder();
        if (connection.insecure()) {
            httpClient.sslContext(XoTls.trustAllContext());
        }

        var apiClient = new XoApiClient(httpClient, ApiClient.createDefaultObjectMapper(), connection.restBaseUri());
        apiClient.setConnectTimeout(connection.connectTimeout());
        apiClient.setReadTimeout(connection.readTimeout());

        if (connection.token() != null && !connection.token().isBlank()) {
            apiClient.setAuthenticationToken(connection.token());
        } else {
            apiClient.setBasicAuth(connection.username(), connection.password());
        }

        return new XoClient(apiClient);
    }
}
