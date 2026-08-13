/**
 * Lab 05 — ExceptionInInitializerError Cascade
 *
 * WRITE YOUR PREDICTIONS in README.md before running.
 *
 * YOUR PREDICTIONS:
 *   Prediction 1: _______________________________________________
 *   Prediction 2: _______________________________________________
 *   Prediction 3: _______________________________________________
 */

// ─── The Broken Class ─────────────────────────────────────────────────────────
/**
 * This class has a bug in its static initializer.
 * It simulates a real scenario: a config file is missing at startup.
 */
class DatabaseConfig {

    static final String DB_URL;

    static {
        System.out.println("[DatabaseConfig] Static block starting...");

        // YOUR TASK A:
        // Simulate reading a config that fails.
        // Throw a RuntimeException with message "Config file not found: db.properties"
        // THEN assign DB_URL = "jdbc:postgresql://localhost:5432/mydb"
        //
        // Note: The assignment will never execute because the exception comes first.
        // This is intentional — the bug is that the exception escapes the static block.

        // throw new RuntimeException("Config file not found: db.properties");
        DB_URL = "jdbc:postgresql://localhost:5432/mydb"; // unreachable
    }
}


// ─── A service that depends on the broken class ───────────────────────────────
class UserService {

    // This reference to DatabaseConfig.DB_URL triggers DatabaseConfig's initialization
    static String connectionUrl = DatabaseConfig.DB_URL;

    static {
        System.out.println("[UserService] initialized with URL: " + connectionUrl);
    }

    static String getUser(int id) {
        return "User#" + id + " from " + connectionUrl;
    }
}


// ─── Main ─────────────────────────────────────────────────────────────────────
public class BrokenInitializer {

    public static void main(String[] args) {

        System.out.println("=== Attempt 1: First use of DatabaseConfig ===\n");

        // YOUR TASK B:
        // Wrap this in a try-catch for ExceptionInInitializerError
        // Print:
        //   - The error class name
        //   - The error message
        //   - The CAUSE (e.getCause()) — this is the real exception
        //   - The cause message
        System.out.println("DB_URL = " + DatabaseConfig.DB_URL);


        System.out.println("\n=== Attempt 2: Try to use DatabaseConfig again ===\n");

        // YOUR TASK C:
        // After catching the first error, try to access DatabaseConfig.DB_URL again.
        // Wrap in another try-catch and print what exception you get THIS time.
        // Is it the same? Different?
        //
        // PREDICT BEFORE RUNNING:
        // Second attempt exception type: _______________________________________________


        System.out.println("\n=== Attempt 3: UserService (depends on DatabaseConfig) ===\n");

        // YOUR TASK D:
        // Try to call UserService.getUser(1).
        // Wrap in try-catch and print the exception.
        // This simulates how the error cascades to dependent classes.
        //
        // PREDICT BEFORE RUNNING:
        // What exception does UserService throw? _______________________________________________


        System.out.println("\n=== Exception Chain Analysis ===\n");

        // YOUR TASK E:
        // Write a helper method printExceptionChain(Throwable t)
        // that walks the getCause() chain and prints each level:
        //
        //   Level 0: ExceptionInInitializerError: ...
        //   Level 1: RuntimeException: Config file not found: db.properties
        //   Level 2: null (end of chain)
        //
        // Call it on the exception from Attempt 1.
        // This is the technique senior engineers use to diagnose cascading failures in production.
    }

    // YOUR TASK E (helper method):
    // static void printExceptionChain(Throwable t) { ... }
}
