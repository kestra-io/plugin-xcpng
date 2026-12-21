package io.kestra.plugin.xcpng;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SseParserTest {
    private static List<XoEventStream.Event> parse(String stream) throws IOException {
        var events = new ArrayList<XoEventStream.Event>();
        SseParser.parse(new StringReader(stream), () -> {
        }, events::add);
        return events;
    }

    private static XoEventStream.Event event(String name, String data) {
        return new XoEventStream.Event(name, data);
    }

    @Test
    void an_event_is_its_name_and_data_up_to_the_empty_line() throws IOException {
        assertThat(parse("event: init\ndata: conn-1\n\nevent: ping\ndata: 1700000000\n\n"), contains(event("init", "conn-1"), event("ping", "1700000000")));
    }

    @Test
    void data_lines_are_joined_by_a_line_feed() throws IOException {
        assertThat(parse("event: add\ndata: {\"id\":\"vm-1\",\ndata: \"name_label\":\"web\"}\n\n"), contains(event("add", "{\"id\":\"vm-1\",\n\"name_label\":\"web\"}")));
    }

    @Test
    void an_event_without_a_name_is_a_message() throws IOException {
        assertThat(parse("data: hello\n\n"), contains(event("message", "hello")));
    }

    @Test
    void the_name_does_not_leak_into_the_next_event() throws IOException {
        assertThat(parse("event: add\ndata: a\n\ndata: b\n\n"), contains(event("add", "a"), event("message", "b")));
    }

    @Test
    void comments_are_ignored_and_still_count_as_a_line() throws IOException {
        var lines = new AtomicInteger();
        var events = new ArrayList<XoEventStream.Event>();

        SseParser.parse(new StringReader(": keep-alive\n\nevent: add\n: in the middle\ndata: x\n\n"), lines::incrementAndGet, events::add);

        assertThat(events, contains(event("add", "x")));
        assertThat(lines.get(), is(6));
    }

    @Test
    void only_one_space_after_the_colon_is_removed() throws IOException {
        assertThat(parse("event:add\ndata:  two spaces\n\n"), contains(event("add", " two spaces")));
    }

    @Test
    void crlf_and_cr_line_ends_are_accepted() throws IOException {
        assertThat(parse("event: add\r\ndata: a\r\n\r\nevent: remove\rdata: b\r\r"), contains(event("add", "a"), event("remove", "b")));
    }

    @Test
    void an_event_without_data_is_dropped() throws IOException {
        assertThat(parse("event: add\n\nevent: update\ndata:\n\n"), empty());
    }

    @Test
    void a_field_without_a_colon_is_a_field_with_an_empty_value() throws IOException {
        assertThat(parse("data\ndata\n\n"), contains(event("message", "\n")));
    }

    @Test
    void id_and_retry_are_ignored() throws IOException {
        assertThat(parse("id: 7\nretry: 1000\nevent: add\ndata: x\n\n"), contains(event("add", "x")));
    }

    @Test
    void an_event_cut_off_by_the_end_of_the_stream_is_not_dispatched() throws IOException {
        assertThat(parse("event: add\ndata: a\n\nevent: update\ndata: half"), contains(event("add", "a")));
    }

    @Test
    void an_event_larger_than_the_cap_fails_the_read() {
        var huge = "data: " + "x".repeat(SseParser.MAX_EVENT_CHARS + 1) + "\n\n";

        assertThrows(IOException.class, () -> parse(huge));
    }
}
