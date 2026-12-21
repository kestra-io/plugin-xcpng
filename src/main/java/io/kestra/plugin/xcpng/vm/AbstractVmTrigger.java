package io.kestra.plugin.xcpng.vm;

import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.annotations.PluginProperty;
import io.kestra.core.models.property.Property;
import io.kestra.core.models.triggers.AbstractTrigger;
import io.kestra.core.runners.RunContext;
import io.kestra.plugin.xcpng.XoConnectionInterface;
import io.kestra.plugin.xcpng.XoLists;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import lombok.experimental.SuperBuilder;

import java.util.List;
import java.util.Map;
import java.util.Set;

@SuperBuilder
@ToString
@EqualsAndHashCode
@Getter
@NoArgsConstructor
public abstract class AbstractVmTrigger extends AbstractTrigger implements XoConnectionInterface {
    public enum EventType {
        ADD,
        UPDATE,
        REMOVE
    }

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
        description = """
            XO user name for basic authentication. Use together with `password`, and not with `token`."""
    )
    @PluginProperty(group = "connection")
    private Property<String> username;

    @Schema(
        title = "Password",
        description = """
            XO password for basic authentication. Use together with `username`, and not with `token`."""
    )
    @PluginProperty(secret = true, group = "connection")
    @ToString.Exclude
    private Property<String> password;

    @Schema(
        title = "Skip TLS verification",
        description = """
            When `true`, the TLS certificate chain and host name are not checked for the calls of this trigger. Unsafe: only use it for a self-signed Xen Orchestra \
            appliance you trust, or add its CA to the worker's trust store instead. Defaults to `false`."""
    )
    @Builder.Default
    @PluginProperty(group = "connection")
    private Property<Boolean> insecure = Property.ofValue(false);

    @Schema(
        title = "XO filter",
        description = """
            XO live-filter expression, for example `power_state:Running tags:prod`."""
    )
    @PluginProperty(group = "processing")
    private Property<String> filter;

    @Schema(
        title = "Fields to watch",
        description = """
            XO fields to fetch and compare, as a YAML list. `id` is always added. A VM is reported as updated when one of these fields changes. \
            Defaults to `id`, `name_label` and `power_state`."""
    )
    @PluginProperty(group = "processing")
    private Property<List<String>> fields;

    @Schema(
        title = "VM name pattern",
        description = """
            Regular expression searched in the VM `name_label`, for example `^web-`. Anchor it with `^` and `$` to match the whole name. Only the VMs whose name matches are watched."""
    )
    @PluginProperty(group = "processing")
    private Property<String> nameRegex;

    @Schema(
        title = "Event types",
        description = """
            Events that start an execution, among `ADD`, `UPDATE` and `REMOVE`. Defaults to all three."""
    )
    @Builder.Default
    @PluginProperty(group = "processing")
    private Property<List<EventType>> eventType = Property.ofValue(List.of(EventType.ADD, EventType.UPDATE, EventType.REMOVE));

    protected Set<EventType> renderedEventTypes(RunContext runContext) throws IllegalVariableEvaluationException {
        return Set.copyOf(XoLists.render(runContext, eventType, EventType.class, "eventType"));
    }

    @Getter
    @EqualsAndHashCode
    @ToString
    @NoArgsConstructor
    public static class Change {
        @Schema(
            title = "VM id",
            description = """
                Id of the VM that changed."""
        )
        private String id;

        @Schema(
            title = "Event type",
            description = """
                `ADD`, `UPDATE` or `REMOVE`."""
        )
        private EventType eventType;

        @Schema(
            title = "VM fields",
            description = """
                The watched fields of the VM, as last seen. For `REMOVE`, their last known values."""
        )
        private Map<String, Object> vm;

        Change(String id, EventType eventType, Map<String, Object> vm) {
            this.id = id;
            this.eventType = eventType;
            this.vm = vm;
        }
    }
}
