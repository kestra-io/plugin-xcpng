package io.kestra.plugin.xcpng;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.util.function.Consumer;

/**
 * Server-Sent Events line parser. An event is the {@code event:} name and the {@code data:} lines (joined by a line feed)
 * received before an empty line. An event without a name is {@code message}, an event without data is dropped, a comment
 * line is ignored, and an event cut off by the end of the stream is never dispatched.
 */
final class SseParser {
    // a VM with every field is a few KB: this only stops a broken or hostile peer from filling the heap
    static final int MAX_EVENT_CHARS = 4 * 1024 * 1024;

    private SseParser() {
    }

    /**
     * Reads until the end of the stream. {@code onLine} runs for every line, comments included: XO's keep-alive
     * is an event, but a proxy may send comments, and either proves the connection is alive.
     */
    static void parse(Reader reader, Runnable onLine, Consumer<XoEventStream.Event> sink) throws IOException {
        var lines = reader instanceof BufferedReader buffered ? buffered : new BufferedReader(reader);
        String name = null;
        var data = new StringBuilder();
        var hasData = false;

        for (var line = lines.readLine(); line != null; line = lines.readLine()) {
            onLine.run();
            if (line.isEmpty()) {
                if (data.length() > 0) {
                    sink.accept(new XoEventStream.Event(name == null || name.isEmpty() ? "message" : name, data.toString()));
                }
                name = null;
                data.setLength(0);
                hasData = false;
                continue;
            }
            if (line.charAt(0) == ':') {
                continue;
            }

            var colon = line.indexOf(':');
            var field = colon < 0 ? line : line.substring(0, colon);
            var value = colon < 0 ? "" : line.substring(colon + 1);
            if (value.startsWith(" ")) {
                value = value.substring(1);
            }

            switch (field) {
                case "event" -> name = value;
                case "data" -> {
                    if (hasData) {
                        data.append('\n');
                    }
                    data.append(value);
                    hasData = true;
                    if (data.length() > MAX_EVENT_CHARS) {
                        throw new IOException("An event of the stream is larger than " + MAX_EVENT_CHARS + " characters");
                    }
                }
                default -> {
                    // `id` and `retry` mean nothing here: XO events cannot be replayed
                }
            }
        }
    }
}
