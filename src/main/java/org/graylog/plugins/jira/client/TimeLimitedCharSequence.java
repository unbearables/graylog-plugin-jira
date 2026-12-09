package org.graylog.plugins.jira.client;

import java.io.Serial;

/**
 * {@link CharSequence} wrapper which aborts regex evaluation after given time. Java regex engine has no timeout and
 * a badly written (user-defined) pattern can backtrack catastrophically, blocking a Graylog worker thread at 100% CPU.
 * The matcher reads input exclusively through {@link #charAt(int)}, so the deadline is checked there.
 */
final class TimeLimitedCharSequence implements CharSequence {

    static final class TimeoutException extends RuntimeException {
        @Serial
        private static final long serialVersionUID = 1L;

        TimeoutException() {
            super("Regex evaluation timed out", null, false, false);
        }
    }

    private static final int CHECK_INTERVAL = 4096;

    private final CharSequence inner;
    private final long deadlineNanos;
    private int counter;

    TimeLimitedCharSequence(final CharSequence inner, final long timeoutMillis) {
        this(inner, System.nanoTime() + timeoutMillis * 1_000_000L, true);
    }

    private TimeLimitedCharSequence(final CharSequence inner, final long deadlineNanos, final boolean ignored) {
        this.inner = inner;
        this.deadlineNanos = deadlineNanos;
    }

    @Override
    public char charAt(final int index) {
        if (++counter >= CHECK_INTERVAL) {
            counter = 0;
            if (System.nanoTime() - deadlineNanos > 0) {
                throw new TimeoutException();
            }
        }
        return inner.charAt(index);
    }

    @Override
    public int length() {
        return inner.length();
    }

    @Override
    public CharSequence subSequence(final int start, final int end) {
        return new TimeLimitedCharSequence(inner.subSequence(start, end), deadlineNanos, true);
    }

    @Override
    public String toString() {
        return inner.toString();
    }
}
