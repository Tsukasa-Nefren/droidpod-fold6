package me.hyunseob.droidpod;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;

/** What only one test on this machine can have at a time: tsfunnel's port, and the folders with a fixed name. {@link RunTests} runs several side by side. */
final class OnlyOne {
    private static RandomAccessFile file;
    private static FileLock lock;
    private static int holders;

    private OnlyOne() {
    }

    /** Waits until no other process has it. Each call needs a {@link #give} of its own. */
    static synchronized void take() throws IOException {
        if (holders++ > 0) return;
        file = new RandomAccessFile(new File(System.getProperty("java.io.tmpdir"), "droidpod-test.lock"), "rw");
        lock = file.getChannel().lock();
    }

    static synchronized void give() throws IOException {
        if (--holders > 0) return;
        lock.release();
        file.close();
    }
}
