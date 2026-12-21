package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.kestra.core.exceptions.IllegalVariableEvaluationException;
import io.kestra.core.models.property.Property;
import io.kestra.core.runners.RunContext;

import java.util.List;

public final class XoLists {
    private XoLists() {
    }

    /**
     * A scalar such as {@code fields: id,name} validates as a flow but fails to parse as a list at run time with a bare
     * Jackson error: this names the property and shows the expected syntax. Comma strings are deliberately not split.
     * The Jackson exception is logged at DEBUG only and not chained, so it does not add a second ERROR line.
     */
    public static <L extends List<?>, I> L render(RunContext runContext, Property<L> property, Class<I> itemType, String name) throws IllegalVariableEvaluationException {
        try {
            return runContext.render(property).asList(itemType);
        } catch (Exception e) {
            if (!hasCause(e, JsonProcessingException.class)) {
                throw e;
            }
            runContext.logger().debug("Cannot read '{}' as a list", name, e);
            throw new IllegalArgumentException("`" + name + "` must be a list, e.g. `" + name + ": [a, b]` or one `- item` per line; got `" + property + "`");
        }
    }

    private static boolean hasCause(Throwable e, Class<? extends Throwable> type) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
        }
        return false;
    }
}
