package me.hyunseob.droidpod;

/** The clock of a test that does not want to wait as long as a phone. */
final class TestClock {
    private TestClock() {
    }

    /**
     * How far to move such a clock: by waiting while app waits, and only by working, which is about the time that has passed, while it is
     * busy. A cold or busy computer would otherwise use up the time that a call has.
     *
     * @param app the thread that runs the call
     */
    static java.time.Duration step(Thread app, int waiting, int working) {
        return java.time.Duration.ofMillis(app.getState() == Thread.State.RUNNABLE ? working : waiting);
    }
}
