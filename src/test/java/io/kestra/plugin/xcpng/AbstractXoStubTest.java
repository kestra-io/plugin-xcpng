package io.kestra.plugin.xcpng;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.io.IOException;
import java.util.Map;

@KestraTest
public abstract class AbstractXoStubTest {
    protected static final String TOKEN = "test-token";

    @Inject
    protected RunContextFactory runContextFactory;

    protected XoStubServer stub;

    @BeforeEach
    void startStub() throws IOException {
        stub = XoStubServer.start();
    }

    @AfterEach
    void stopStub() {
        stub.close();
    }

    protected RunContext runContext() {
        return runContextFactory.of(Map.of());
    }

    protected static String id() {
        return IdUtils.create();
    }

    protected static <T> Property<T> prop(T value) {
        return Property.ofValue(value);
    }

    protected static String taskJson(String taskId, String status, String resultJson) {
        return "{\"id\":\"" + taskId + "\",\"status\":\"" + status + "\",\"start\":1,\"result\":" + resultJson + "}";
    }
}
