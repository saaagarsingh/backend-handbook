import java.util.List;

/**
 * Lab 08 — Bytecode Reverse Engineering
 *
 * This file has TWO purposes:
 * 1. Write the mystery methods from README.md and verify your reconstructions
 * 2. See what the compiler generates for different Java constructs
 *
 * Run after completing: javap -c -p BytecodeReverseEngineer
 */
public class BytecodeReverseEngineer {

    // ─── YOUR RECONSTRUCTIONS ──────────────────────────────────────────────────
    // After writing your guesses in README.md, implement them here and compile.
    // Then run: javap -c BytecodeReverseEngineer
    // Compare the bytecode output with the snippets in README.md.

    /**
     * YOUR TASK — Snippet 1:
     * Implement mystery1 based on your reconstruction.
     * Then compile and compare bytecode with the snippet.
     */
    static int mystery1(int a, int b) {
        // YOUR RECONSTRUCTION HERE
        return 0;
    }

    /**
     * YOUR TASK — Snippet 2:
     */
    static String mystery2(String name) {
        // YOUR RECONSTRUCTION HERE
        return "";
    }

    /**
     * YOUR TASK — Snippet 3:
     */
    static int mystery3(int n) {
        // YOUR RECONSTRUCTION HERE
        return 0;
    }

    /**
     * YOUR TASK — Snippet 4:
     */
    static int mystery4(String s) {
        // YOUR RECONSTRUCTION HERE
        return 0;
    }


    // ─── LAMBDA BYTECODE EXPLORATION ───────────────────────────────────────────

    /**
     * YOUR TASK — Snippet 5:
     * Uncomment this method, compile, and run javap -c -p BytecodeReverseEngineer
     * Count how many methods appear. The lambda generates a synthetic method.
     * Find "invokedynamic" in the bytecode.
     */
    // static void lambdaExplorer() {
    //     List<String> names = List.of("Alice", "Bob", "Charlie");
    //     names.stream()
    //          .filter(s -> s.length() > 4)
    //          .map(String::toUpperCase)
    //          .forEach(System.out::println);
    // }


    // ─── STRING CONCATENATION EVOLUTION ────────────────────────────────────────

    /**
     * YOUR TASK — String concat:
     * Implement this method, then look at its bytecode.
     * Does the JVM use StringBuilder? Or invokedynamic?
     *
     * PREDICT: How many objects does "Hello " + name + "!" allocate?
     * Your prediction: _______________________________________________
     */
    static String greet(String name) {
        // YOUR TASK: return "Hello " + name + "!"
        return "";
    }


    // ─── MAIN ──────────────────────────────────────────────────────────────────

    public static void main(String[] args) {
        // Test your reconstructions
        System.out.println("mystery1(5, 3) = " + mystery1(5, 3));    // expect 8 (a > 0 → a+b)
        System.out.println("mystery1(-5, 3) = " + mystery1(-5, 3));  // expect -8 (a <= 0 → a-b)

        System.out.println("mystery2(\"World\") = " + mystery2("World"));   // expect "Hello, World"

        System.out.println("mystery3(5) = " + mystery3(5));  // expect 10 (0+1+2+3+4 or sum up to n?)

        System.out.println("mystery4(\"42\") = " + mystery4("42"));       // expect 42
        System.out.println("mystery4(\"abc\") = " + mystery4("abc"));     // expect -1

        System.out.println("greet(\"Sagar\") = " + greet("Sagar"));

        System.out.println("\n--- After verifying output, run: ---");
        System.out.println("javap -c -p BytecodeReverseEngineer");
        System.out.println("javap -verbose BytecodeReverseEngineer   (see constant pool)");
    }
}
