package io.kestra.plugin.xcpng;

import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.net.URISyntaxException;

final class XoUrls {
    private static final String REST_PATH = "/rest/v0";

    private XoUrls() {
    }

    static String restBaseUri(String url) {
        if (StringUtils.isBlank(url)) {
            throw new IllegalArgumentException("'url' is required, e.g. https://xo.example.org");
        }

        var cleaned = StringUtils.stripEnd(url.trim(), "/");
        if (StringUtils.endsWithIgnoreCase(cleaned, REST_PATH)) {
            cleaned = StringUtils.stripEnd(cleaned.substring(0, cleaned.length() - REST_PATH.length()), "/");
        }

        URI uri;
        try {
            uri = new URI(cleaned);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("'url' is not a valid URL: " + redact(url));
        }
        if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("'url' must be an absolute http(s) URL, e.g. https://xo.example.org, but was: " + redact(url));
        }

        if (uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(
                "'url' must not contain a query string, a fragment or credentials (user:password@): pass the token or username and password in their own properties. Got: " + redact(url)
            );
        }

        return cleaned + REST_PATH;
    }

    // greedy up to the last '@': a password may itself contain spaces, '@' or '/'
    private static String redact(String url) {
        return url.trim().replaceFirst("(?s)^([a-zA-Z][a-zA-Z0-9+.-]*://)?.*@", "$1***@");
    }
}
