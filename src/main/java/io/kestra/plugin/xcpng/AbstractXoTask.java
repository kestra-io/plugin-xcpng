package io.kestra.plugin.xcpng;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.tasks.Task;
import io.kestra.core.runners.RunContext;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractXoTask extends Task implements XoConnectionInterface {
    @Schema(
        title = "Xen Orchestra URL",
        description = """
            Base URL of Xen Orchestra, for example `https://xo.example.org`. The `/rest/v0` suffix and a trailing slash are optional."""
    )
    @NotNull
    @PluginProperty(group = "connection")
    private Property<String> url;

    @Schema(
        title = "Authentication token",
        description = """
            XO authentication token, sent as the `authenticationToken` cookie. Preferred over a username and password because it is revocable. \
            Set either `token` or `username` and `password`, not both. A non-admin token is limited by its XO ACLs and RBAC privileges."""
    )
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> token;

    @Schema(
        title = "Username",
        description = "XO user name for basic authentication. Use together with `password`, and not with `token`."
    )
    @PluginProperty(group = "connection")
    private Property<String> username;

    @Schema(
        title = "Password",
        description = "XO password for basic authentication. Use together with `username`, and not with `token`."
    )
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> password;

    @Schema(
        title = "Skip TLS verification",
        description = """
            When `true`, the TLS certificate chain and host name are not checked for the calls of this task. Unsafe: only use it for a self-signed Xen Orchestra \
            appliance you trust, or add its CA to the worker's trust store instead. Defaults to `false`."""
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<Boolean> insecure = Property.ofValue(false);

    protected XoClient connect(RunContext runContext) throws IllegalVariableEvaluationException {
        return XoClientFactory.create(XoConnection.of(runContext, this));
    }
}
