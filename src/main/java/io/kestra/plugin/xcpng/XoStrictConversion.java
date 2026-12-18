package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;

import java.util.Collection;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * The SDK mapper ignores unknown properties, so a typo in a free-form map would be dropped and XO would silently
 * apply its defaults. These conversions fail instead, naming the offending key and the accepted ones.
 */
public final class XoStrictConversion {
    private XoStrictConversion() {
    }

    /**
     * @param property   name of the Kestra property being converted, used in the message
     * @param fieldsHelp what the accepted keys are, e.g. "camelCase field names of the XO PATCH /vms/{id} body"
     */
    public static <T> T convert(ObjectMapper sdkMapper, Object value, Class<T> type, String property, String fieldsHelp) {
        try {
            return sdkMapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).convertValue(value, type);
        } catch (IllegalArgumentException e) {
            if (e.getCause() instanceof UnrecognizedPropertyException unknown) {
                throw unknownKey(unknown.getPropertyName(), property, fieldsHelp, unknown.getKnownPropertyIds(), e);
            }
            throw new IllegalArgumentException("Invalid '" + property + "' value: " + e.getMessage(), e);
        }
    }

    /**
     * For the SDK's {@code anyOf} wrappers: their deserializer swallows the per-variant failures ("no match found"),
     * so the keys are checked against the union of the variants' fields before converting.
     *
     * @param variants the wrapper's {@code schemas} values
     */
    public static <T> T convertAnyOf(
        ObjectMapper sdkMapper, Map<?, ?> value, Class<T> wrapper, Collection<Class<?>> variants, String property, String fieldsHelp
    ) {
        var known = new TreeSet<String>();
        for (var variant : variants) {
            sdkMapper.getDeserializationConfig().introspect(sdkMapper.constructType(variant)).findProperties().stream()
                .map(BeanPropertyDefinition::getName)
                .forEach(known::add);
        }
        for (var key : value.keySet()) {
            if (!known.contains(String.valueOf(key))) {
                throw unknownKey(String.valueOf(key), property, fieldsHelp, known, null);
            }
        }
        try {
            return sdkMapper.convertValue(value, wrapper);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid '" + property + "' value: " + e.getMessage(), e);
        }
    }

    private static IllegalArgumentException unknownKey(String key, String property, String fieldsHelp, Collection<?> known, Throwable cause) {
        return new IllegalArgumentException(
            "Unknown key '" + key + "' in '" + property + "'. Use the " + fieldsHelp + ", one of: "
                + known.stream().map(Object::toString).sorted().collect(Collectors.joining(", ")), cause
        );
    }
}
