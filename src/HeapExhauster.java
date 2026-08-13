import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Lab 02 — Heap OutOfMemoryError
 *
 * BEFORE YOU RUN THIS, answer predictions in README.md
 *
 * Run with:
 *   java -Xms32m -Xmx64m -verbose:gc HeapExhauster
 *
 * YOUR PREDICTIONS (fill these in before running):
 *   Prediction 1: _______________________________________________
 *   Prediction 2: _______________________________________________
 *   Prediction 3: _______________________________________________
 */
public class HeapExhauster {

    // Each chunk = 1MB. We'll keep adding to this list.
    // Because we hold a reference in this list, GC CANNOT collect them.
    static List<byte[]> held = new ArrayList<>();

    /**
     * YOUR TASK A:
     * Implement this method to:
     *   1. Allocate a byte[] of size `chunkSizeBytes`
     *   2. Fill it with non-zero data (so the JVM doesn't optimize it away)
     *      Hint: array[0] = (byte) allocationNumber; is enough
     *   3. Add it to `held`
     *   4. Print a status line: "Allocated chunk #N  | Total held: X MB"
     *      Hint: total MB = (held.size() * chunkSizeBytes) / (1024 * 1024)
     */
    static void allocateChunk(int chunkSizeBytes, int allocationNumber) {
        // YOUR TASK: implement allocation and tracking
        byte[] chunk = new byte[chunkSizeBytes];
        Arrays.fill(chunk, (byte) allocationNumber);
        held.add(chunk);

        System.out.println("Allocated chunk #" + allocationNumber + " | Total held: " + (held.size() * chunkSizeBytes) / (1024 * 1024) + " MB");
    }

    public static void main(String[] args) {
        final int CHUNK_SIZE = 1024 * 1024; // 1MB per chunk
        int chunkNumber = 0;

        System.out.println("Starting heap exhaustion.");
        System.out.println("Each chunk = 1MB. Nothing is ever released.");
        System.out.println("Watch GC output — it will get more and more desperate.\n");

        try {
            while (true) {
//                allocateChunk(CHUNK_SIZE, chunkNumber++);
                simulateLeakyServer();
                // Small pause so GC output is readable
                // YOUR TASK B: uncomment this if the output scrolls too fast
//                 try { Thread.sleep(100); } catch (InterruptedException e) { }
            }
        } catch (OutOfMemoryError e) {
            // At this point we have almost no heap left.
            // Even printing might trigger another OOM!
            System.err.println("\n--- OutOfMemoryError ---");
            System.err.println("Message: " + e.getMessage());
//            System.err.println("Chunks allocated before death: " + chunkNumber);

//            held.clear();                          // break all references
            byte[] recovery = new byte[1024 * 1024];      // try a small allocation
            System.err.println("Recovery allocation worked: " + recovery.length + " bytes");
            // YOUR TASK C:
            // After catching OOM, try to free some memory and continue.
            // Add: held.clear();
            // Then try allocating one more small byte[].
            // Does it work? What does this tell you about OOM recovery?
        }

        // YOUR TASK D — SILENT MEMORY LEAK SIMULATION:
        // Comment out the while(true) loop above.
        // Implement the pattern below instead.
        // See README Part D for instructions.
    }

    /**
     * YOUR TASK D:
     * Simulate a server that handles requests but has a memory leak.
     *
     * Each "request" creates temporary data but accidentally retains it.
     * Implement this method and the static leakyCache below.
     * See README.md Part D for the exact pattern.
     */
     static List<byte[]> leakyCache = new ArrayList<>();
    static void simulateLeakyServer() {
        byte[] data = new byte[1024 * 1024]; // "temporary" request data
        process(data);
        // leakyCache.clear();             
        // caller thinks this is ephemeral
    }

    static void process(byte[] data) {
        /**
         * In production you'd never call clear() blindly 
         * — you'd use a bounded cache like LinkedHashMap with max size, 
         * or a proper cache like Caffeine/Guava with eviction policies. 
         * The pattern you have (unbounded static list that grows forever) is exactly 
         * what causes memory leaks in Spring @Service beans that accidentally accumulate state.
         */

        if(leakyCache.size() > 10) {
            leakyCache.clear(); // pretend we have a max size
        }
        leakyCache.add(data);  // bug buried here, not visible to the caller
    }
}
