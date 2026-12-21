package io.kestra.plugin.xcpng;

import org.junit.jupiter.api.Test;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class XoAuthTest {
    @Test
    void token_only_is_valid() {
        assertDoesNotThrow(() -> XoAuth.validate("abc", null, null));
    }

    @Test
    void basic_only_is_valid() {
        assertDoesNotThrow(() -> XoAuth.validate(null, "admin", "secret"));
    }

    @Test
    void token_and_basic_is_rejected() {
        var e = assertThrows(IllegalArgumentException.class, () -> XoAuth.validate("abc", "admin", "secret"));
        assertThat(e.getMessage(), containsString("not both"));
    }

    @Test
    void token_and_partial_basic_is_rejected() {
        assertThrows(IllegalArgumentException.class, () -> XoAuth.validate("abc", "admin", null));
    }

    @Test
    void nothing_is_rejected() {
        var e = assertThrows(IllegalArgumentException.class, () -> XoAuth.validate(" ", "", null));
        assertThat(e.getMessage(), containsString("No authentication"));
    }

    @Test
    void username_without_password_is_rejected() {
        var e = assertThrows(IllegalArgumentException.class, () -> XoAuth.validate(null, "admin", null));
        assertThat(e.getMessage(), containsString("both 'username' and 'password'"));
    }
}
