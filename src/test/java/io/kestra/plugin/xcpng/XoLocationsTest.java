package io.kestra.plugin.xcpng;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

class XoLocationsTest {
    @Test
    void relative_location() {
        assertThat(XoLocations.taskId("/rest/v0/tasks/0mj1c2d3e4f"), is(Optional.of("0mj1c2d3e4f")));
    }

    @Test
    void absolute_location_with_trailing_slash_and_query() {
        assertThat(XoLocations.taskId("https://xo.example.org/rest/v0/tasks/abc123/"), is(Optional.of("abc123")));
        assertThat(XoLocations.taskId("/rest/v0/tasks/abc123?wait=true"), is(Optional.of("abc123")));
    }

    @Test
    void unrelated_or_empty_location() {
        assertThat(XoLocations.taskId("/rest/v0/vms/abc"), is(Optional.empty()));
        assertThat(XoLocations.taskId(""), is(Optional.empty()));
        assertThat(XoLocations.taskId((String) null), is(Optional.empty()));
    }

    @Test
    void header_lookup_is_case_insensitive() {
        assertThat(XoLocations.taskId(Map.of("location", List.of("/rest/v0/tasks/t1"))), is(Optional.of("t1")));
        assertThat(XoLocations.taskId(Map.of("Location", List.of("/rest/v0/tasks/t2"))), is(Optional.of("t2")));
        assertThat(XoLocations.taskId(Map.of("Content-Type", List.of("application/json"))), is(Optional.empty()));
        assertThat(XoLocations.taskId((Map<String, List<String>>) null), is(Optional.empty()));
    }
}
