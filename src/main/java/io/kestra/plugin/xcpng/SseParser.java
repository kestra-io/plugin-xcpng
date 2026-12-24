package io.kestra.plugin.xcpng;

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
    // a line holds at most one event's data plus its field name
    static final int MAX_LINE_CHARS = MAX_EVENT_CHARS + 16;

    private SseParser() {
    }

    /**
     * Reads until the end of the stream. {@code onLine} runs for every line, comments included: XO's keep-alive
     * is an event, but a proxy may send comments, and either proves the connection is alive.
     *
     * @throws IOException also when a line or an event is over its cap: the stream is then broken, and the caller reconnects
     */
    static void parse(Reader reader, Runnable onLine, Consumer<XoEventStream.Event> sink) throws IOException {
        var lines = new Lines(reader);
        String name = null;
        var data = new StringBuilder();
        var hasData = false;

        for (var line = lines.next(); line != null; line = lines.next()) {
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

    /**
     * {@code BufferedReader.readLine()} buffers a whole line before anything can check its size, so a peer that never
     * sends a line end would fill the heap. Same line ends (LF, CR, CR LF), with a cap.
     */
    private static final class Lines {
        private final Reader reader;
        private final char[] buffer = new char[8192];
        private int position;
        private int limit;
        private boolean afterCarriageReturn;

        private Lines(Reader reader) {
            this.reader = reader;
        }

        private String next() throws IOException {
            var line = new StringBuilder();
            while (true) {
                if (position == limit) {
                    var read = reader.read(buffer);
                    if (read < 0) {
                        return line.isEmpty() ? null : line.toString();
                    }
                    position = 0;
                    limit = read;
                    continue;
                }
                // the LF of a CR LF is skipped when it shows up: waiting for it would hold the line back
                if (afterCarriageReturn) {
                    afterCarriageReturn = false;
                    if (buffer[position] == '\n') {
                        position++;
                        continue;
                    }
                }
                var end = position;
                while (end < limit && buffer[end] != '\n' && buffer[end] != '\r') {
                    end++;
                }
                if (line.length() + end - position > MAX_LINE_CHARS) {
                    throw new IOException("A line of the stream is longer than " + MAX_LINE_CHARS + " characters");
                }
                line.append(buffer, position, end - position);
                position = end;
                if (end < limit) {
                    afterCarriageReturn = buffer[end] == '\r';
                    position++;
                    return line.toString();
                }
            }
        }
    }
}
