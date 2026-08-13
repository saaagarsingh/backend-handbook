/**
 * Lab 06 — JIT Warm-up: Measuring Cold vs Hot Performance
 *
 * WRITE YOUR PREDICTIONS in README.md before running.
 *
 * YOUR PREDICTIONS:
 *   Prediction 1: _______________________________________________
 *   Prediction 2: _______________________________________________
 *   Prediction 3: _______________________________________________
 */
public class JITWarmup {

    /**
     * The workload: a computation the JVM can't trivially eliminate.
     * It's complex enough to be interesting but fast enough to call 100,000 times.
     *
     * YOUR TASK A:
     * Implement this method to do some real computation:
     *   - Take a long `n` as input
     *   - Compute a sum: add (n * i) for i from 1 to 100
     *   - Return the result
     *
     * Why not just return n + 1?
     * Because the JIT will eliminate trivial computations entirely (dead code elimination).
     * We need work that's just complex enough to survive optimization.
     */
    static long compute(long n) {
        // YOUR TASK: implement the computation
        return 0; // replace this
    }

    public static void main(String[] args) {
        final int TOTAL_CALLS = 50_000;
        final int BATCH_SIZE  = 1_000;
        final int BATCHES     = TOTAL_CALLS / BATCH_SIZE;

        // Prevent JIT from eliminating our result as dead code
        long blackhole = 0;

        System.out.println("JIT Warm-up Benchmark");
        System.out.println("Total calls: " + TOTAL_CALLS);
        System.out.println("Batch size: " + BATCH_SIZE);
        System.out.println();
        System.out.printf("%-10s %-20s %-20s%n", "Batch", "Call range", "Avg ns/call");
        System.out.println("-".repeat(52));

        for (int batch = 0; batch < BATCHES; batch++) {
            int startCall = batch * BATCH_SIZE;
            int endCall   = startCall + BATCH_SIZE;

            // YOUR TASK B:
            // 1. Record the start time using System.nanoTime()
            //
            // 2. Call compute(i) for i from startCall to endCall
            //    Add the return value to `blackhole` (prevents dead code elimination)
            //
            // 3. Record end time
            //
            // 4. Calculate average nanoseconds per call:
            //    long avgNs = (endTime - startTime) / BATCH_SIZE;
            //
            // 5. Print the batch summary:
            //    System.out.printf("%-10d %-20s %-20d%n",
            //        batch + 1,
            //        startCall + "-" + endCall,
            //        avgNs);

        }

        // Consume blackhole so JVM doesn't eliminate the entire computation
        System.out.println("\nBlackhole (ignore): " + (blackhole % 7));

        // YOUR TASK C:
        // After the benchmark, print:
        //   - "JIT observations: check output of: java -XX:+PrintCompilation JITWarmup"
        //   - "Interpreter-only mode: java -Xint JITWarmup"
        //   - "C1 only mode: java -XX:TieredStopAtLevel=1 JITWarmup"

        System.out.println("\n--- Commands to run next ---");
        System.out.println("java -XX:+PrintCompilation JITWarmup 2>&1 | grep compute");
        System.out.println("java -Xint JITWarmup");
        System.out.println("java -XX:TieredStopAtLevel=1 JITWarmup");
    }
}
