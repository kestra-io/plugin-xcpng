package io.kestra.plugin.xcpng;

import org.apache.commons.lang3.StringUtils;

import java.net.URI;
import java.net.URISyntaxException;

final class XoUrls {
    private static final String REST_PATH = "/rest/v0";

    private XoUrls() {
    }

    /**
     * Returns the REST base URI whatever the user typed: with or without a trailing slash, with or
     * without the {@code /rest/v0} suffix.
     */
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
            throw new IllegalArgumentException("'url' is not a valid URL: " + url, e);
        }
        if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))) {
            throw new IllegalArgumentException("'url' must be an absolute http(s) URL, e.g. https://xo.example.org, but was: " + url);
        }

        if (uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException(
                "'url' must not contain a query string, a fragment or credentials (user:password@): pass the token or username and password in their own properties. Got: " + url.replaceAll("//[^/@]*@", "//***@")
            );
        }

        return cleaned + REST_PATH;
    }
}
