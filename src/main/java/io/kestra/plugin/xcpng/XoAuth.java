package io.kestra.plugin.xcpng;

import org.apache.commons.lang3.StringUtils;

/**
 * XO answers 400 when a request carries both a token and basic credentials, and the SDK's two auth
 * setters silently replace each other, so exactly one form is enforced before any call.
 */
final class XoAuth {
    private XoAuth() {
    }

    static void validate(String token, String username, String password) {
        var hasToken = StringUtils.isNotBlank(token);
        var hasUsername = StringUtils.isNotBlank(username);
        var hasPassword = StringUtils.isNotBlank(password);

        if (hasToken && (hasUsername || hasPassword)) {
            throw new IllegalArgumentException(
                "Set either 'token' or 'username' and 'password', not both: Xen Orchestra rejects requests that carry two authentication forms."
            );
        }
        if (!hasToken && !hasUsername && !hasPassword) {
            throw new IllegalArgumentException(
                "No authentication configured: set 'token' (preferred) or both 'username' and 'password'."
            );
        }
        if (!hasToken && hasUsername != hasPassword) {
            throw new IllegalArgumentException(
                "Basic authentication needs both 'username' and 'password'."
            );
        }
    }
}
