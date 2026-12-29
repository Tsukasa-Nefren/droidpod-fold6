package me.hyunseob.droidpod;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.runner.Description;
import org.junit.runner.JUnitCore;
import org.junit.runner.Request;
import org.junit.runner.Runner;
import org.junit.runner.manipulation.Filter;
import org.junit.runner.notification.Failure;
import org.junit.runner.notification.RunListener;
import org.junit.runners.model.FrameworkMethod;

/**
 * Runs the test classes side by side: "RunTests jobs folder Class...". Most tests wait in real time, as the phone does, and
 * leave the processor idle meanwhile. The app keeps its state in static fields, so every worker is a Java process of its own;
 * each takes the next few tests of a class until none is left.
 */
public final class RunTests {
    /** So many tests go to a worker at a time: the last one to finish should not keep the others waiting for long. */
    private static final int AT_ONCE = 4;
    /**
     * Some tests look at the time, and a computer that is busy with the others fails them now and then. So few that failed run once
     * more, and the output names those that passed only then. More than that is a fault of something else.
     */
    private static final int AGAIN = 5;
    /** The slowest classes come first, for the same reason. Any order gives the same result. */
    private static final List<String> SLOW = Arrays.asList("WindowGapsTest", "SettleLatencyTest", "HangingAppTest", "SplitOpenTest",
            "LongPageTest", "WebPageScrollTest", "TypeTextTest", "KeyboardInsertTest", "WindowTargetTest", "ReadListRowsTest");

    public static void main(String[] args) throws Exception {
        if (args[0].equals("worker")) {
            work(new File(args[1]), Arrays.asList(args).subList(3, args.length), args[2]);
            return;
        }
        int jobs = Math.max(1, Integer.parseInt(args[0]));
        File dir = new File(args[1]);
        List<String> classes = new ArrayList<>(Arrays.asList(args).subList(2, args.length));
        classes.sort((a, b) -> Integer.compare(slow(a), slow(b)));
        long at = System.nanoTime();
        List<Process> workers = Collections.synchronizedList(new ArrayList<>());
        Runtime.getRuntime().addShutdownHook(new Thread(() -> new ArrayList<>(workers).forEach(Process::destroy)));
        for (int i = 1; i <= jobs; i++) workers.add(start(dir, "" + i, classes));
        boolean died = false;
        for (int i = 1; i <= jobs; i++) {
            int code = workers.get(i - 1).waitFor();
            if (code == 0) continue;
            died = true;
            System.out.println("Worker " + i + " ended with " + code + ", see " + new File(dir, "worker-" + i + ".log"));
        }
        List<String> failed = report(dir, jobs, (System.nanoTime() - at) / 1e9);
        if (failed == null) died = true;
        else if (!failed.isEmpty() && failed.size() <= AGAIN && jobs > 1 && !died) {
            System.out.println("Those once more, one after the other, now that nothing else runs:");
            Files.write(new File(dir, "tests-again").toPath(), failed);
            workers.add(start(dir, "again", classes));
            workers.get(jobs).waitFor();
            List<String> passed = new ArrayList<>();
            for (String line : Files.readAllLines(new File(dir, "results-again.tsv").toPath())) {
                if (line.endsWith("\tok")) passed.add(line.substring(0, line.indexOf('\t')));
            }
            for (String line : Files.readAllLines(new File(dir, "failures-again").toPath())) System.out.println(line);
            for (String test : failed) System.out.println((passed.contains(test) ? "PASSED ONLY ON ITS OWN " : "FAILED AGAIN ") + test);
            failed.removeAll(passed);
            System.out.println(failed.isEmpty() ? "OK, but look at the tests above if they come up often" : "FAILURES");
        }
        System.exit(!died && failed.isEmpty() ? 0 : 1);
    }

    private static Process start(File dir, String me, List<String> classes) throws IOException {
        List<String> cmd = new ArrayList<>();
        cmd.add(new File(System.getProperty("java.home"), "bin/java").getPath());
        cmd.addAll(ManagementFactory.getRuntimeMXBean().getInputArguments());
        cmd.addAll(Arrays.asList("-cp", System.getProperty("java.class.path"), RunTests.class.getName(), "worker", dir.getPath(), me));
        cmd.addAll(classes);
        ProcessBuilder worker = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(new File(dir, "worker-" + me + ".log"));
        // The C library keeps memory for each of the many threads otherwise.
        worker.environment().put("MALLOC_ARENA_MAX", "2");
        return worker.start();
    }

    private static int slow(String name) {
        int i = SLOW.indexOf(name.substring(name.lastIndexOf('.') + 1));
        return i < 0 ? SLOW.size() : i;
    }

    /**
     * Every test has to be there exactly once: one that a dead worker took with it is no test that passed.
     *
     * @return the tests that failed, or null when tests are missing
     */
    private static List<String> report(File dir, int jobs, double seconds) throws IOException {
        Set<String> expected = new HashSet<>();
        Map<String, Integer> ran = new TreeMap<>();
        Map<String, Long> took = new LinkedHashMap<>();
        List<String> failed = new ArrayList<>();
        int ignored = 0;
        for (int i = 1; i <= jobs; i++) {
            Path tests = new File(dir, "tests-" + i).toPath(), results = new File(dir, "results-" + i + ".tsv").toPath();
            if (Files.exists(tests)) expected.addAll(Files.readAllLines(tests));
            if (!Files.exists(results)) continue;
            for (String line : Files.readAllLines(results)) {
                String[] f = line.split("\t");
                ran.merge(f[0], 1, Integer::sum);
                took.merge(f[0].substring(0, f[0].indexOf('#')), Long.parseLong(f[1]), Long::sum);
                if (f[2].equals("failed")) failed.add(f[0]);
                if (f[2].equals("ignored")) ignored++;
            }
            for (String line : Files.readAllLines(new File(dir, "failures-" + i).toPath())) System.out.println(line);
        }
        Set<String> missing = new HashSet<>(expected);
        missing.removeAll(ran.keySet());
        List<String> twice = new ArrayList<>();
        for (Map.Entry<String, Integer> e : ran.entrySet()) if (e.getValue() > 1) twice.add(e.getKey());
        for (String test : missing) System.out.println("Not run: " + test);
        for (String test : twice) System.out.println("Run more than once: " + test);
        boolean all = missing.isEmpty() && twice.isEmpty() && !ran.isEmpty();
        System.out.printf("%n%s (%d tests, %d failed, %d ignored, %d not run) in %.0f s with %d workers, %.0f s one after the other%n", all && failed.isEmpty() ? "OK" : "FAILURES",
                ran.size(), failed.size(), ignored, missing.size(), seconds, jobs, took.values().stream().mapToLong(Long::longValue).sum() / 1e3);
        return all ? failed : null;
    }

    /** The next few tests of a class that run on the same Android version. */
    private static final class Part {
        final Class<?> c;
        final String sdk;
        final Set<String> tests = new HashSet<>();
        final int number;

        Part(Class<?> c, String sdk, int number) {
            this.c = c;
            this.sdk = sdk;
            this.number = number;
        }
    }

    /** All parts of a class; which tests are in which is the same in every worker. */
    private static List<Part> parts(Class<?> c) throws Exception {
        Runner runner = Request.aClass(c).getRunner();
        Method children = null;
        for (Class<?> k = runner.getClass(); children == null; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) if (m.getName().equals("getChildren") && !m.isBridge()) children = m;
        }
        children.setAccessible(true);
        Map<String, List<String>> bySdk = new TreeMap<>();
        for (Object test : (List<?>) children.invoke(runner)) {
            Method sdk = test.getClass().getMethod("getSdk");
            sdk.setAccessible(true);
            bySdk.computeIfAbsent(sdk.invoke(test).toString(), k -> new ArrayList<>())
                    .add(c.getSimpleName() + "#" + ((FrameworkMethod) test).getName());
        }
        List<Part> out = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : bySdk.entrySet()) {
            int count = (e.getValue().size() + AT_ONCE - 1) / AT_ONCE;
            for (int i = 0; i < count; i++) {
                Part p = new Part(c, e.getKey(), out.size());
                // Neighbours are often as slow as each other.
                for (int t = i; t < e.getValue().size(); t += count) p.tests.add(e.getValue().get(t));
                out.add(p);
            }
        }
        return out;
    }

    private static void work(File dir, List<String> classes, String me) throws Exception {
        List<Part> all = new ArrayList<>();
        Map<String, Integer> count = new TreeMap<>();
        List<String> ids = new ArrayList<>();
        for (String name : classes) all.addAll(parts(Class.forName(name)));
        if (me.equals("again")) {
            Set<String> again = new HashSet<>(Files.readAllLines(new File(dir, "tests-again").toPath()));
            for (Part p : all) p.tests.retainAll(again);
            all.removeIf(p -> p.tests.isEmpty());
        }
        for (Part p : all) {
            ids.addAll(p.tests);
            count.merge(p.sdk, p.tests.size(), Integer::sum);
        }
        if (!me.equals("again")) Files.write(new File(dir, "tests-" + me).toPath(), ids);
        // Each Android version that a process has loaded costs it seconds and a lot of memory. Nearly all tests run on the same one,
        // so the first worker begins with the others.
        String most = Collections.max(count.entrySet(), Map.Entry.comparingByValue()).getKey();
        boolean first = me.equals("1");
        all.sort(Comparator.comparing((Part p) -> p.sdk.equals(most) == first).thenComparing(p -> p.sdk.equals(most) ? "" : p.sdk));
        try (BufferedWriter results = Files.newBufferedWriter(new File(dir, "results-" + me + ".tsv").toPath());
                BufferedWriter failures = Files.newBufferedWriter(new File(dir, "failures-" + me).toPath())) {
            for (Part p : all) {
                // Only one worker can make this file.
                if (me.equals("again") || new File(dir, "taken-" + p.c.getSimpleName() + "-" + p.number).createNewFile()) run(p, results, failures);
            }
        }
        // Threads of the app are still there, and nobody waits for them.
        System.exit(0);
    }

    private static void run(Part p, BufferedWriter results, BufferedWriter failures) {
        JUnitCore core = new JUnitCore();
        core.addListener(new RunListener() {
            private long at;
            private String state = "ok";

            @Override public void testStarted(Description d) {
                at = System.nanoTime();
                state = "ok";
            }
            @Override public void testFailure(Failure f) throws IOException {
                state = "failed";
                failures.write("FAILED " + id(f.getDescription()) + "\n" + f.getTrace() + "\n");
                failures.flush();
                // Not a test, but what comes before or after all of them.
                if (!f.getDescription().isTest()) line(f.getDescription(), 0);
            }
            @Override public void testIgnored(Description d) throws IOException {
                state = "ignored";
                line(d, 0);
            }
            @Override public void testFinished(Description d) throws IOException {
                line(d, (System.nanoTime() - at) / 1_000_000);
            }
            private void line(Description d, long ms) throws IOException {
                results.write(id(d) + "\t" + ms + "\t" + state + "\n");
                results.flush();
            }
        });
        core.run(Request.aClass(p.c).filterWith(new Filter() {
            @Override public boolean shouldRun(Description d) {
                return !d.isTest() || p.tests.contains(id(d));
            }
            @Override public String describe() {
                return "part " + p.number;
            }
        }));
    }

    private static String id(Description d) {
        String name = d.getClassName();
        return name.substring(name.lastIndexOf('.') + 1) + "#" + d.getMethodName();
    }
}
