package org.tinymire;

import java.io.IOException;

final class ResponseBuffer {
    static final class LimitExceededException extends IOException {
        LimitExceededException() {
            super("Response output limit exceeded");
        }
    }

    private final int limit;
    private final StringBuilder content = new StringBuilder();

    ResponseBuffer(int limit) {
        if (limit < 0) {
            throw new IllegalArgumentException("Response limit cannot be negative");
        }
        this.limit = limit;
    }

    void append(String text) throws LimitExceededException {
        if (text.length() > limit - content.length()) {
            throw new LimitExceededException();
        }
        content.append(text);
    }

    String take() {
        String text = content.toString();
        content.setLength(0);
        return text;
    }
}
