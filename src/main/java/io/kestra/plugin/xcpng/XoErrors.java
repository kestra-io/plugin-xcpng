package io.kestra.plugin.xcpng;

import org.apache.commons.lang3.StringUtils;
import tech.vates.xenorchestra.client.ApiException;

import javax.net.ssl.SSLException;

/**
 * Translates SDK exceptions into messages that say what failed and what to do about it.
 */
public final class XoErrors {
    private XoErrors() {
    }

    @FunctionalInterface
    public interface ApiCall<T> {
        T call() throws ApiException;
    }

    @FunctionalInterface
    public interface ApiRun {
        void run() throws ApiException;
    }

    public static <T> T call(String action, ApiCall<T> call) {
        try {
            return call.call();
        } catch (ApiException e) {
            throw translate(action, e);
        }
    }

    public static void run(String action, ApiRun run) {
        call(action, () -> {
            run.run();
            return null;
        });
    }

    public static IllegalStateException translate(String action, ApiException e) {
        var code = e.getCode();
        if (code == 0) {
            return new IllegalStateException(connectionMessage(action, e));
        }

        var message = new StringBuilder("Xen Orchestra call '").append(action).append("' failed with HTTP ").append(code);
        if (StringUtils.isNotBlank(e.getResponseBody())) {
            message.append(": ").append(StringUtils.abbreviate(e.getResponseBody(), 1000));
        }
        message.append(". ").append(hint(code));
        return new IllegalStateException(message.toString(), e);
    }

    private static String hint(int code) {
        return switch (code) {
            case 401 -> "Check that the token or the username and password are valid and have not been revoked.";
            case 403 -> "The authenticated user lacks the permission for this operation: check its XO ACLs and RBAC privileges, or use an admin token.";
            case 404 -> "The object does not exist, or this XO version does not expose the endpoint: check the id and that your XO is recent enough.";
            case 409 -> "The object is in a state that does not allow this operation.";
            default -> code >= 500 ? "Xen Orchestra reported an internal error: check its logs." : "Check the request properties.";
        };
    }

    private static String rootCause(Throwable e) {
        var root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getClass().getSimpleName() + ": " + root.getMessage();
    }

    private static String connectionMessage(String action, ApiException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) {
                return "Xen Orchestra call '" + action + "' failed on the TLS handshake (" + cause.getMessage()
                    + "). For a self-signed or privately signed certificate, set 'insecure: true' (unsafe) or add the CA to the worker's trust store.";
            }
        }
        return "Xen Orchestra call '" + action + "' failed: cannot reach the server (" + rootCause(e)
            + "). Check the 'url', the network path and that XO is running.";
    }
}
