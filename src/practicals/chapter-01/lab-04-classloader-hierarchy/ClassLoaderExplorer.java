import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Lab 04 — ClassLoader Hierarchy
 *
 * WRITE YOUR PREDICTIONS in README.md before running.
 *
 * YOUR PREDICTIONS:
 *   Prediction 1 (String's classloader): _________________________
 *   Prediction 2 (ArrayList's classloader): ______________________
 *   Prediction 3 (this class's classloader): _____________________
 *   Prediction 4 (String.class.getClassLoader() output): __________
 */
public class ClassLoaderExplorer {

    public static void main(String[] args) throws Exception {

        System.out.println("=== Part A: Who loaded what? ===\n");

        // YOUR TASK A1: print the ClassLoader for java.lang.String
        // Use: String.class.getClassLoader()
        // Why is the output surprising?


        // YOUR TASK A2: print the ClassLoader for java.util.ArrayList
        // Use: ArrayList.class.getClassLoader()


        // YOUR TASK A3: print the ClassLoader for THIS class
        // Use: ClassLoaderExplorer.class.getClassLoader()


        System.out.println("\n=== Part B: Walk the parent chain ===\n");

        // YOUR TASK B:
        // Get the ClassLoader for this class.
        // Walk up the parent chain using .getParent()
        // Print each loader until you reach null (the Bootstrap loader).
        // Format: "Level N: <classloader>"


        System.out.println("\n=== Part C: Load a class twice ===\n");

        // YOUR TASK C:
        // 1. Get the URL of the current directory (where .class files are)
        //    Path currentDir = Paths.get(".").toAbsolutePath().normalize();
        //    URL[] urls = {currentDir.toUri().toURL()};
        //
        // 2. Create TWO separate URLClassLoader instances with those URLs
        //
        // 3. Load "ClassLoaderExplorer" using EACH loader:
        //    Class<?> clazz1 = loader1.loadClass("ClassLoaderExplorer");
        //    Class<?> clazz2 = loader2.loadClass("ClassLoaderExplorer");
        //
        // 4. Print:
        //    - Are clazz1 == clazz2?  (reference equality)
        //    - Are clazz1.equals(clazz2)?
        //    - clazz1.getClassLoader() vs clazz2.getClassLoader()
        //
        // 5. Try creating an instance of clazz1 and casting it:
        //    Object instance = clazz1.getDeclaredConstructor().newInstance();
        //    ClassLoaderExplorer casted = (ClassLoaderExplorer) instance;
        //    What happens? Why?


        System.out.println("\n=== Part D: System properties about classpath ===\n");

        // YOUR TASK D:
        // Print these system properties to understand what the JVM sees:
        //   System.getProperty("java.class.path")
        //   System.getProperty("java.home")
        //   System.getProperty("java.version")
    }
}
