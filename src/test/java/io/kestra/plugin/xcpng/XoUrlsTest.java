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
    }

    @Test
    void credentials_never_leak_into_the_error_message() {
        // userinfo is assembled at runtime so no credential-shaped URL literal sits in the source
        var host = "xo.example.org";
        var secrets = new String[]{"hunter2tail", "my secrettail", "hunter@2tail", "hunter/2tail", "hun ter@2/ta il"};
        for (var secret : secrets) {
            for (var prefix : new String[]{"https://", "ftp://", ""}) {
                var leaky = prefix + "admin:" + secret + "@" + host;
                var message = assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri(leaky)).getMessage();
                assertThat(leaky, message, not(containsString("hunter")));
                assertThat(leaky, message, not(containsString("2tail")));
                assertThat(leaky, message, not(containsString("secret")));
                assertThat(leaky, message, containsString("***@" + host));
            }
        }
        var invalidHost = assertThrows(IllegalArgumentException.class, () -> XoUrls.restBaseUri("https://admin:" + "hunter2tail" + "@bad host")).getMessage();
        assertThat(invalidHost, not(containsString("hunter")));
    }
}
