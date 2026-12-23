package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.kestra.core.serializers.JacksonMapper;
import org.apache.commons.lang3.StringUtils;
import tech.vates.xenorchestra.client.ApiException;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.util.regex.Pattern;

public final class XoErrors {
    private static final Pattern BAD_POWER_STATE = Pattern.compile("VM_BAD_POWER_STATE\\(([^)]*)\\)");
    private static final int MAX_DATA = 200;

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

    public static <T> T call(String action, boolean filtered, ApiCall<T> call) {
        try {
            return call.call();
        } catch (ApiException e) {
            throw translate(action, e, filtered);
        }
    }

    public static IllegalStateException translate(String action, ApiException e) {
        return translate(action, e, false);
    }

    // XO answers a malformed `filter` with a bare 400 or 500, hence `filtered`
    public static IllegalStateException translate(String action, ApiException e, boolean filtered) {
        var code = e.getCode();
        if (code == 0) {
            return new IllegalStateException(connectionMessage(action, e));
        }

        var message = new StringBuilder("Xen Orchestra call '").append(action).append("' failed with HTTP ").append(code);
        if (StringUtils.isNotBlank(e.getResponseBody())) {
            message.append(": ").append(StringUtils.removeEnd(withXapiHint(singleLine(e.getResponseBody())), "."));
        }
        message.append(". ").append(hint(code));
        if (code >= 300 && code < 400 && e.getResponseHeaders() != null) {
            // without the query, which a login redirect may fill with secrets
            e.getResponseHeaders().firstValue("Location")
                .ifPresent(location -> message.append(" It redirects to ").append(StringUtils.abbreviate(StringUtils.substringBefore(location, "?"), MAX_DATA)).append('.'));
        }
        if (filtered && (code == 400 || (code >= 500 && code != 501))) {
            message.append(" The request carried a `filter`: check its syntax (XO live filter: terms separated by a space are ANDed, OR is `|(a b)`, for example `|(name_label:web name_label:db)`).");
        }
        return new IllegalStateException(message.toString());
    }

    public static String withXapiHint(String message) {
        if (message == null) {
            return null;
        }
        // first: XAPI nests the error of the VM in this one, and `force: true` would then leave the VM on the host
        if (message.contains("CANNOT_EVACUATE_HOST")) {
            return message + " (the running VMs cannot be moved off their host, usually because no other host can take them (single-host pool or VMs on local storage), "
                + "or because the guest tools (PV drivers) of a VM are not running: "
                + "migrate or stop them, or use `evacuate: false` on DisableHost; RollingUpdate needs VMs that can be evacuated (at least 2 hosts with shared storage, or halted VMs))";
        }
        if (message.contains("VM_LACKS_FEATURE")) {
            return message + " (the VM guest tools (PV drivers) are not running yet: wait for the guest to finish booting and retry, or set `force: true` where the task supports it)";
        }
        if (message.contains("NO_HOSTS_AVAILABLE")) {
            return message + " (no host can take the VM: check that another enabled host has enough memory and access to its storage. "
                + "When evacuating a host (single-host pool or local storage), migrate or stop its VMs, or use `evacuate: false` on DisableHost)";
        }
        var badState = BAD_POWER_STATE.matcher(message);
        if (badState.find()) {
            var args = badState.group(1).split(",");
            if (args.length >= 3) {
                return message + " (the VM is " + args[args.length - 1].trim() + " but this operation needs it " + args[args.length - 2].trim() + ")";
            }
            return message + " (the VM is not in the power state this operation needs)";
        }
        return message;
    }

    /**
     * XO answers errors with a multi-line JSON body: keep its message on one line, capped.
     */
    static String singleLine(String body) {
        String text = null;
        try {
            var json = JacksonMapper.ofJson().readTree(body);
            for (var field : new String[]{"message", "error"}) {
                if (json.path(field).isTextual()) {
                    text = json.get(field).asText();
                    break;
                }
            }
            if (text != null && json.hasNonNull("data")) {
                var data = collapse(json.get("data").toString());
                if (data.length() <= MAX_DATA) {
                    text += " (data: " + data + ")";
                }
            }
        } catch (JsonProcessingException ignored) {
            // not JSON: fall through to the raw text
        }
        return StringUtils.abbreviate(collapse(text != null ? text : body), 1000);
    }

    private static String collapse(String text) {
        return text.trim().replaceAll("\\s+", " ");
    }

    private static String hint(int code) {
        return switch (code) {
            case 301, 302, 303, 307, 308 -> "Redirects are not followed: check the 'url' (scheme and host), for example 'https' instead of 'http'.";
            case 401 -> "Check that the token or the username and password are valid and have not been revoked.";
            case 403 -> "The authenticated user lacks the permission for this operation: check its XO ACLs and RBAC privileges, or use an admin token.";
            case 404 -> "The object does not exist, or this XO version does not expose the endpoint: check the id and that your Xen Orchestra is 6.11.0 or later, the minimum supported version.";
            case 501 -> "This Xen Orchestra version (or a proxy in front of it) does not implement this endpoint: check that your Xen Orchestra is 6.11.0 or later, the minimum supported version.";
            case 409 -> "The object is in a state that does not allow this operation.";
            default -> code >= 500 ? "Xen Orchestra reported an internal error: check its logs." : "Check the request properties.";
        };
    }

    // a refused certificate has no HTTP status, like a lost connection, but a retry cannot fix it. Any other TLS failure can be
    // a proxy or an XO that closes the connection while it restarts
    static boolean isCertificateFailure(ApiException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof CertificateException || cause instanceof CertPathValidatorException || cause instanceof CertPathBuilderException || cause instanceof SSLPeerUnverifiedException) {
                return true;
            }
        }
        return false;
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
                return "Xen Orchestra call '" + action + "' failed on the TLS handshake (" + cause.getMessage() + "). "
                    + (isCertificateFailure(e)
                        ? "For a self-signed or privately signed certificate, set 'insecure: true' (unsafe) or add the CA to the worker's trust store."
                        : "The TLS connection failed or was closed: check that the server or proxy is up and speaks TLS on this port.");
            }
        }
        return "Xen Orchestra call '" + action + "' failed: cannot reach the server (" + rootCause(e)
            + "). Check the 'url', the network path and that XO is running.";
    }
}
