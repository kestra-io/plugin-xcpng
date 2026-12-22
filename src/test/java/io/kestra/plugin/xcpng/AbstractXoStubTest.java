package io.kestra.plugin.xcpng;

import io.kestra.core.junit.annotations.KestraTest;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;
import io.kestra.core.runners.RunContextFactory;
import io.kestra.core.utils.IdUtils;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.Mockito;
import org.slf4j.Logger;
import org.slf4j.helpers.MessageFormatter;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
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

    // logback is not on the test classpath: a recording slf4j Logger keeps "level: message" of every debug, info, warn and error call
    protected static Logger recordingLogger(List<String> logs) {
        return (Logger) Proxy.newProxyInstance(Logger.class.getClassLoader(), new Class<?>[]{Logger.class}, (proxy, method, args) -> {
            if (args != null && args.length > 0 && args[0] instanceof String format && List.of("debug", "info", "warn", "error").contains(method.getName())) {
                var params = args.length > 1 && args[1] instanceof Object[] varargs ? varargs : Arrays.copyOfRange(args, 1, args.length);
                logs.add(method.getName() + ": " + MessageFormatter.arrayFormat(format, params).getMessage());
            }
            return null;
        });
    }

    protected RunContext runContext(List<String> logs) {
        var runContext = Mockito.spy(runContext());
        Mockito.doReturn(recordingLogger(logs)).when(runContext).logger();
        return runContext;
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
