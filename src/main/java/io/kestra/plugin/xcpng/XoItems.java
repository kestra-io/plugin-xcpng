package io.kestra.plugin.xcpng;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The SDK returns collections as {@code anyOf} wrappers (a list of hrefs, a list of objects, or a raw
 * ndjson/markdown string). This flattens the wrapper's actual instance into plain maps.
 */
public final class XoItems {
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() {
    };

    private static final double MAX_EXACT = 9.0e15;

    private XoItems() {
    }

    /**
     * The SDK models declare numbers as {@code Double}, so {@code 2} comes back as {@code 2.0}: turn whole numbers
     * back into longs, at any depth.
     */
    public static Object integral(Object value) {
        return switch (value) {
            case Double d when Double.isFinite(d) && d == Math.rint(d) && Math.abs(d) < MAX_EXACT -> (Object) d.longValue();
            case Map<?, ?> map -> {
                var copy = new LinkedHashMap<Object, Object>();
                map.forEach((key, entry) -> copy.put(key, integral(entry)));
                yield copy;
            }
            case List<?> list -> list.stream().map(XoItems::integral).toList();
            case null, default -> value;
        };
    }

    public static List<Map<String, Object>> toItems(Object actualInstance, ObjectMapper sdkMapper) {
        if (actualInstance == null) {
            return List.of();
        }
        if (!(actualInstance instanceof List<?> list)) {
            throw new IllegalStateException(
                "Unexpected collection payload of type " + actualInstance.getClass().getSimpleName() + " returned by Xen Orchestra: expected a JSON list."
            );
        }

        var mapper = sdkMapper.copy().setSerializationInclusion(JsonInclude.Include.NON_NULL);
        var items = new ArrayList<Map<String, Object>>(list.size());
        for (var element : list) {
            if (element instanceof String href) {
                // without `fields`, XO lists resource URIs such as /rest/v0/vms/<id>
                var item = new LinkedHashMap<String, Object>();
                item.put("id", StringUtils.substringAfterLast(href, "/"));
                item.put("href", href);
                items.add(item);
            } else {
                // some model properties are always serialised, even when absent from the response (e.g. href=null)
                var item = mapper.convertValue(element, MAP);
                item.values().removeIf(Objects::isNull);
                item.replaceAll((key, value) -> integral(value));
                items.add(item);
            }
        }
        return items;
    }
}
