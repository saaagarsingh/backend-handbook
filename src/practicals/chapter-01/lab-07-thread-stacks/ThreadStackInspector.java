import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Scanner;

/**
 * Lab 07 — Thread Stacks: Visualizing Per-Thread Memory
 *
 * WRITE YOUR PREDICTIONS in README.md before running.
 *
 * Usage:
 *   java ThreadStackInspector          (creates 10 threads by default)
 *   java ThreadStackInspector 50       (creates 50 threads)
 *   java -Xss2m ThreadStackInspector   (custom stack size)
 *
 * YOUR PREDICTIONS:
 *   Prediction 1: _______________________________________________
 *   Prediction 2: _______________________________________________
 *   Prediction 3: _______________________________________________
 */
public class ThreadStackInspector {

    /**
     * Simulates a "worker" thread doing some nested work, then blocking.
     * The call depth is parameterized so we can see stack frames.
     *
     * YOUR TASK A:
     * Implement this method:
     *   1. If depth > 0, call doWork(depth - 1, threadName, latch)
     *      This creates nested stack frames so the dump is interesting.
     *   2. If depth == 0:
     *      a. Print: "[threadName] at max depth, now blocking..."
     *      b. Block the thread indefinitely using Object.wait() on a private lock,
     *         or just: Thread.currentThread().join();
     *         (We want the thread alive but blocked during our inspection)
     */
    static void doWork(int depth, String threadName, Object doneSignal) throws InterruptedException {
        if (depth > 0) {
            doWork(depth - 1, threadName, doneSignal);
        } else {
            System.out.println("[" + threadName + "] at max depth (" + depth + "), blocking...");
            // YOUR TASK: block this thread here
            // Use: synchronized(doneSignal) { doneSignal.wait(); }
        }
    }

    public static void main(String[] args) throws InterruptedException {

        int threadCount = args.length > 0 ? Integer.parseInt(args[0]) : 10;

        System.out.println("=== Thread Stack Inspector ===");
        System.out.println("Creating " + threadCount + " threads...\n");

        // A shared lock that keeps threads alive (we'll never notify)
        Object blockingLock = new Object();

        List<Thread> threads = new ArrayList<>();

        // YOUR TASK B:
        // Create `threadCount` threads. Give each a meaningful name: "worker-N"
        // Each thread should call doWork() with a depth that varies:
        //   depth = (i % 5) + 1   → depths 1,2,3,4,5,1,2,3,4,5,...
        // This creates threads at different call stack depths — interesting in the dump.
        //
        // Start each thread and add to `threads` list.
        for (int i = 0; i < threadCount; i++) {
            // YOUR TASK: create and start thread
        }

        // Brief pause to let threads settle into their blocked state
        Thread.sleep(500);

        System.out.println("\n=== Live Stack Traces (via Thread.getAllStackTraces()) ===\n");

        // YOUR TASK C:
        // Use Thread.getAllStackTraces() to get a Map<Thread, StackTraceElement[]>
        // For each entry:
        //   1. Print: "Thread: <name> | State: <state>"
        //   2. Print each StackTraceElement indented with "\t"
        //   3. Only print threads whose name starts with "worker-" (filter out JVM internals)
        //
        // Format example:
        //   Thread: worker-3 | State: WAITING
        //       ThreadStackInspector.doWork(ThreadStackInspector.java:42)
        //       ThreadStackInspector.doWork(ThreadStackInspector.java:38)
        //       ...


        System.out.println("\n=== Memory Estimation ===\n");

        // YOUR TASK D:
        // Print estimated stack memory usage.
        // Default stack size on most JVMs for 64-bit: 512KB to 1MB
        // Print:
        //   "Threads created: N"
        //   "Estimated stack memory: ~N MB  (assuming 512KB per thread)"
        //   "Use: jstack <PID> to see the full native thread dump"
        //   "Use: jps   to find the PID"


        System.out.println("\n=== Press ENTER to take a thread dump, then ENTER again to exit ===");
        System.out.println("While paused, run in a NEW terminal:");
        System.out.println("  jps");
        System.out.println("  jstack <PID>");
        System.out.println("  kill -3 <PID>   (also prints dump to stdout)");

        new Scanner(System.in).nextLine(); // wait for input

        // YOUR TASK E (optional — advanced):
        // Print thread dump again AFTER interrupting some threads.
        // Interrupt the first 3 worker threads.
        // Show how their state changes (WAITING → RUNNABLE briefly → terminated).
        // This demonstrates thread state transitions.

        System.out.println("\nCleaning up — interrupting all worker threads.");
        for (Thread t : threads) {
            t.interrupt();
        }
        for (Thread t : threads) {
            t.join(1000);
        }
        System.out.println("All threads done. Exiting.");
    }
}
