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

    private XoItems() {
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
                items.add(item);
            }
        }
        return items;
    }
}
