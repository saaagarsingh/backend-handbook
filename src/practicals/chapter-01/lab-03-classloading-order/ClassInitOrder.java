/**
 * Lab 03 — Static Initialization Order
 *
 * READ README.md FIRST. Write your predictions BEFORE compiling.
 *
 * There are 4 classes in this file.
 * Your job: predict the EXACT print order when main() runs.
 *
 * WRITE YOUR PREDICTION HERE (before running):
 *
 * Line 1:  _______________________________________________
 * Line 2:  _______________________________________________
 * Line 3:  _______________________________________________
 * Line 4:  _______________________________________________
 * Line 5:  _______________________________________________
 * Line 6:  _______________________________________________
 * Line 7:  _______________________________________________
 * Line 8:  _______________________________________________
 * Line 9:  _______________________________________________
 * Line 10: _______________________________________________
 */

// ─────────────────────────────────────────────────────────
// Class A: the parent
// ─────────────────────────────────────────────────────────
class Animal {
    // YOUR TASK: add a static field `String kingdom` initialized to "Animalia"
    // and print: "[Animal] static field initialized: kingdom = Animalia"

    static String kingdom = init();

    static String init() {
        System.out.println("[Animal] static field 'kingdom' initializing...");
        return "Animalia";
    }

    static {
        System.out.println("[Animal] static block running. kingdom = " + kingdom);
    }

    Animal() {
        System.out.println("[Animal] constructor called");
    }
}

// ─────────────────────────────────────────────────────────
// Class B: child of Animal
// ─────────────────────────────────────────────────────────
class Dog extends Animal {
    static String species = initSpecies();

    static String initSpecies() {
        System.out.println("[Dog] static field 'species' initializing...");
        return "Canis lupus familiaris";
    }

    static {
        System.out.println("[Dog] static block running. species = " + species);
    }

    Dog() {
        System.out.println("[Dog] constructor called");
    }
}

// ─────────────────────────────────────────────────────────
// Class C: a utility class, only has static members
// ─────────────────────────────────────────────────────────
class Registry {

    // This field references Dog — triggering Dog's initialization
    // when Registry is first initialized
    static String firstRegisteredBreed = Dog.species;

    static {
        System.out.println("[Registry] static block running. firstRegisteredBreed = " + firstRegisteredBreed);
    }

    // Private constructor — this class is never instantiated
    private Registry() {}
}

// ─────────────────────────────────────────────────────────
// Main
// ─────────────────────────────────────────────────────────
public class ClassInitOrder {

    public static void main(String[] args) {
        System.out.println("=== main() starts ===\n");

        // YOUR TASK:
        // Step 1: Just print Registry.firstRegisteredBreed
        //         Observe what happens.
        //
        // Step 2: Then add: Dog d = new Dog();
        //         Does Dog's static block run again? Why or why not?
        //
        // Step 3: Add a second Dog: Dog d2 = new Dog();
        //         What runs vs what doesn't?

        System.out.println("\n--- Step 1: access Registry ---");
        System.out.println("Registry.firstRegisteredBreed = " + Registry.firstRegisteredBreed);

        System.out.println("\n--- Step 2: create first Dog ---");
        // YOUR TASK: uncomment and observe
        // Dog d = new Dog();

        System.out.println("\n--- Step 3: create second Dog ---");
        // YOUR TASK: uncomment and observe
        // Dog d2 = new Dog();

        System.out.println("\n=== main() ends ===");


        // ─── PART D: Circular initialization ──────────────────────────
        // YOUR TASK (after completing above):
        // Add two new classes CircularA and CircularB as described in README.md Part D
        // Instantiate them here and print their values.
        // See README.md Part D for the exact pattern.
    }
}
