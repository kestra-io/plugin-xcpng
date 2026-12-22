package io.kestra.plugin.xcpng;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;

import java.time.Duration;

public record XoConnection(
    String restBaseUri,
    String token,
    String username,
    String password,
    boolean insecure,
    Duration connectTimeout,
    Duration readTimeout
) {
    static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(30);
    static final Duration READ_TIMEOUT = Duration.ofSeconds(60);

    /**
     * A property keeps its first rendered value: this renders it again each time, which the realtime trigger needs to pick up
     * a fixed secret. Null-safe, unlike {@code runContext.render(property).skipCache()}.
     */
    public static <T> Property<T> uncached(Property<T> property) {
        return property == null ? null : property.skipCache();
    }

    public static XoConnection of(RunContext runContext, XoConnectionInterface properties) throws IllegalVariableEvaluationException {
        var rUrl = runContext.render(uncached(properties.getUrl())).as(String.class).orElse(null);
        var rToken = runContext.render(uncached(properties.getToken())).as(String.class).orElse(null);
        var rUsername = runContext.render(uncached(properties.getUsername())).as(String.class).orElse(null);
        var rPassword = runContext.render(uncached(properties.getPassword())).as(String.class).orElse(null);
        var rInsecure = runContext.render(uncached(properties.getInsecure())).as(Boolean.class).orElse(false);

        XoAuth.validate(rToken, rUsername, rPassword);

        return new XoConnection(XoUrls.restBaseUri(rUrl), rToken, rUsername, rPassword, rInsecure, CONNECT_TIMEOUT, READ_TIMEOUT);
    }

    @Override
    public String toString() {
        return "XoConnection[restBaseUri=" + restBaseUri + ", insecure=" + insecure + "]";
    }
}
