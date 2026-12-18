package io.kestra.plugin.xcpng;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.runners.RunContext;

import java.time.Duration;

/**
 * Rendered, validated connection settings shared by every task.
 */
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

    public static XoConnection of(RunContext runContext, XoConnectionInterface properties) throws IllegalVariableEvaluationException {
        var rUrl = runContext.render(properties.getUrl()).as(String.class).orElse(null);
        var rToken = runContext.render(properties.getToken()).as(String.class).orElse(null);
        var rUsername = runContext.render(properties.getUsername()).as(String.class).orElse(null);
        var rPassword = runContext.render(properties.getPassword()).as(String.class).orElse(null);
        var rInsecure = runContext.render(properties.getInsecure()).as(Boolean.class).orElse(false);

        XoAuth.validate(rToken, rUsername, rPassword);

        return new XoConnection(XoUrls.restBaseUri(rUrl), rToken, rUsername, rPassword, rInsecure, CONNECT_TIMEOUT, READ_TIMEOUT);
    }

    @Override
    public String toString() {
        return "XoConnection[restBaseUri=" + restBaseUri + ", insecure=" + insecure + "]";
    }
}
