/**
 * Lab 01 — StackOverflowError
 *
 * BEFORE YOU RUN THIS, answer the predictions in README.md
 *
 * YOUR PREDICTIONS (fill these in before running):
 *   Prediction 1: it'll fill the stack size ____________________________________________
 *   Prediction 2 (approximate depth): __________________________
 *   Prediction 3 (can you catch it?): __________________________
 */
public class StackCrasher {

    // This field tracks how deep we've gone.
    // It's static so we can read it from the catch block.
    static int maxDepthReached = 0;

    /**
     * YOUR TASK A:
     * Implement a recursive method that:
     *   1. Takes an int parameter called `depth`
     *   2. Tracks the max depth reached in `maxDepthReached`
     *   3. Prints "Starting descent..." when depth == 0
     *   4. Calls itself with depth + 1
     *
     * Do NOT add a base case — we WANT it to overflow.
     */
    static void countDown(int depth) {
//        long a = depth * 2;
//        long b = depth * 3;
//        long c = a + b;
        // String label = "depth-" + depth;
        maxDepthReached++;
        countDown(depth + 1);
    }

    public static void main(String[] args) {
        System.out.println("JVM Stack size for main thread (default): ~512KB to 1MB on most JVMs");
        System.out.println("Starting recursion...\n");

        try {
            countDown(0);
        } catch (StackOverflowError e) {
            System.out.println("\n--- StackOverflowError caught ---");
            System.out.println("Max depth reached: " + maxDepthReached);
//            e.printStackTrace();

            // YOUR TASK B:
            // Print the length of the stack trace.
            // Use: e.getStackTrace().length
            // Why might this number be LESS than maxDepthReached?
        }

        System.out.println("\nProgram continues after catching StackOverflowError.");
        System.out.println("Is that surprising? Why or why not?");
    }
}
