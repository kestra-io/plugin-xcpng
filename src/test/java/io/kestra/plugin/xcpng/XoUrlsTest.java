package io.kestra.plugin.xcpng;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;

class XoUrlsTest {
    @Test
    void plain_host() {
        assertThat(XoUrls.restBaseUri("https://xo.example.org"), is("https://xo.example.org/rest/v0"));
    }

    @Test
    void trailing_slash() {
        assertThat(XoUrls.restBaseUri("https://xo.example.org/"), is("https://xo.example.org/rest/v0"));
    }

    @Test
    void already_suffixed() {
        assertThat(XoUrls.restBaseUri("https://xo.example.org/rest/v0"), is("https://xo.example.org/rest/v0"));
        assertThat(XoUrls.restBaseUri("https://xo.example.org/rest/v0/"), is("https://xo.example.org/rest/v0"));
    }

    @Test
    void port_and_context_path_are_kept() {
        assertThat(XoUrls.restBaseUri(" http://10.0.0.1:8080/xo/ "), is("http://10.0.0.1:8080/xo/rest/v0"));
    }

    @Test
    void invalid_urls_are_rejected() {
        assertThat(assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri(null)).getMessage(), containsString("required"));
        assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri("xo.example.org"));
        assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri("ftp://xo.example.org"));
        assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri("https://bad host"));
        assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri("https://xo.example.org?x=1"));
        assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri("https://xo.example.org/#frag"));
        var e = assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri("https://admin:secret@xo.example.org"));
        assertThat(e.getMessage(), not(containsString("secret")));
        for (var leaky : new String[]{"admin:secret@xo.example.org", "ftp://admin:secret@xo.example.org", "https://admin:secret@bad host"}) {
            assertThat(assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri(leaky)).getMessage(), not(containsString("secret")));
        }
    }
}
