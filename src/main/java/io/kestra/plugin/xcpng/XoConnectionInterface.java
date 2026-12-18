package io.kestra.plugin.xcpng;

import io.kestra.core.models.property.Property;

public interface XoConnectionInterface {
    Property<String> getUrl();

    Property<String> getToken();

    Property<String> getUsername();

    Property<String> getPassword();

    Property<Boolean> getInsecure();
}
