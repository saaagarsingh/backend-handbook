# Chapter 1 — What Exactly Happens When You Run `java Main`?

> **Goal:** Understand the full pipeline from `.java` source file to CPU executing machine code.
> This is not syntax. This is the engine underneath every Java program you've ever written.

---

## The Big Picture

Before we go deep, here's the pipeline you'll fully understand by the end of this chapter:

```
Your Source Code
      │
      ▼
  ┌─────────┐
  │  javac  │  ← Java Compiler
  └─────────┘
      │
      ▼
  .class file  ← Bytecode (NOT machine code)
      │
      ▼
  ┌─────────────────────────────────────┐
  │              JVM                    │
  │                                     │
  │  ┌──────────┐   ┌───────────────┐   │
  │  │  Class   │   │  Runtime Data │   │
  │  │  Loader  │   │    Areas      │   │
  │  └──────────┘   │  (Heap/Stack) │   │
  │       │         └───────────────┘   │
  │       ▼                             │
  │  ┌──────────┐                       │
  │  │Execution │                       │
  │  │ Engine   │                       │
  │  │          │                       │
  │  │Interpreter│                      │
  │  │   +JIT   │                       │
  │  └──────────┘                       │
  └─────────────────────────────────────┘
      │
      ▼
  Machine Code → CPU
```

---

## 1.1 — The Experiment: Run It Yourself

You already have `Main.java`. Let's observe the pipeline directly.

### Step 1: Compile

```bash
cd src
javac Main.java
ls -la
```

You'll now see `Main.class` next to `Main.java`.

**Before you look at it — prediction question:**

> What do you think is inside `Main.class`? Is it machine code your CPU can directly execute?

---

### Step 2: Look at the Bytecode

```bash
javap -c Main
```

You'll see something like:

```
Compiled from "Main.java"
public class Main {
  public static void main(java.lang.String[]);
    Code:
       0: bipush        10
       2: istore_1
       3: bipush        20
       5: istore_2
       6: getstatic     #7   // Field java/lang/System.out:Ljava/io/PrintStream;
       9: iload_1
      10: iload_2
      11: iadd
      12: invokevirtual #13  // Method java/io/PrintStream.println:(I)V
      15: return
}
```

**Stop. Look at those instructions. What do you notice?**

- `bipush 10` → push the value 10 onto the stack
- `istore_1` → store that int into local variable slot 1
- `iload_1` → load it back
- `iadd` → pop two ints, add them, push the result
- `invokevirtual` → call a method

This is **not** x86 assembly. It's not ARM instructions. It runs on an imaginary machine — the **Java Virtual Machine**. The JVM is a stack-based virtual processor.

---

## 1.2 — What Is Bytecode and Why Does It Exist?

### The Problem

Before Java, if you wrote C and compiled it on macOS, it produced macOS/x86 machine code. Run it on Linux/ARM? Recompile. Windows? Recompile again. Each platform needed a different binary.

### The Solution: Write Once, Run Anywhere

```
Java Source
    │
    ▼
  javac
    │
    ▼
Bytecode (.class)  ← Platform-independent
    │
    ├──────────────────────────────────────┐
    ▼                                      ▼
JVM on macOS                         JVM on Linux
(translates to x86)                  (translates to ARM)
```

The `.class` file is always identical. Each platform has its own JVM that knows how to translate that bytecode into the local machine's instructions.

**Bytecode is the contract. JVM is the translator.**

---

## 1.3 — Step 2: The JVM Launches

When you run `java Main`, the following happens:

```
java Main
   │
   ▼
OS forks a new process
   │
   ▼
JVM native executable starts
   │
   ▼
JVM initializes its internal structures:
  - Heap (object storage)
  - Method Area / Metaspace (class metadata)
  - JVM Stack (per-thread call stack)
  - PC Register (per-thread program counter)
  - Native Method Stack
   │
   ▼
Class Loader subsystem activates
   │
   ▼
Loads Main.class
```

---

## 1.4 — Class Loading: The Three-Phase Process

Class loading is not just "reading the .class file." It has three distinct phases:

```
┌─────────────────────────────────────────────────────────────┐
│                     CLASS LOADING                           │
│                                                             │
│  1. LOADING          2. LINKING           3. INITIALIZATION │
│  ──────────          ─────────           ──────────────────  │
│  Read .class file    a) Verify           Run static blocks   │
│  into memory         b) Prepare          Assign static vars  │
│                      c) Resolve                              │
└─────────────────────────────────────────────────────────────┘
```

### Phase 1: Loading

The ClassLoader reads the raw bytes of `Main.class` from the filesystem (or JAR, or network — ClassLoader doesn't care). It creates an internal `Class` object in the JVM's **Metaspace**.

### Phase 2: Linking

Three sub-steps:

**a) Verification** — The JVM checks the bytecode is structurally valid and safe.
- Does the method exist?
- Are types compatible?
- Are there illegal jumps?
- This is what makes Java secure even though bytecode can come from anywhere.

**b) Preparation** — JVM allocates memory for class-level (static) variables and sets them to default values (0, null, false). NOT your assigned values yet.

**c) Resolution** — Symbolic references in the bytecode (like `"java/io/PrintStream"` as a string) are replaced with direct memory references to the actual class.

### Phase 3: Initialization

Now static initializers and static field assignments run for the first time.

```java
class Example {
    static int count = 42;         // ← this runs here
    static {
        System.out.println("init"); // ← this too
    }
}
```

**Important:** A class is only initialized once, the first time it's actively used.

---

## 1.5 — The ClassLoader Hierarchy

The JVM doesn't have a single ClassLoader. It has a delegation tree:

```
Bootstrap ClassLoader   ← Built into the JVM (native code)
       │                  Loads: java.lang.*, java.util.*, etc.
       ▼
Extension / Platform ClassLoader
       │                  Loads: JDK extension classes
       ▼
Application ClassLoader
                          Loads: YOUR code (classpath)
```

### Parent Delegation Model

When your `Application ClassLoader` is asked to load `Main`:

```
Request: "Load Main"
    │
    ▼
AppClassLoader asks Bootstrap: "Do you have Main?"
    │
Bootstrap says: "No, I only have java.* classes"
    │
    ▼
AppClassLoader asks Extension: "Do you have Main?"
    │
Extension says: "No"
    │
    ▼
AppClassLoader loads it itself
```

**Why this design?**

Security. You can't write a `java.lang.String` class in your app and have it loaded instead of the real one. The Bootstrap ClassLoader always wins for core classes.

---

## 1.6 — Runtime Data Areas

Once the JVM is running, it manages several memory regions:

```
┌────────────────────────────────────────────────────────────┐
│                         JVM Memory                         │
│                                                            │
│  ┌─────────────────────────────────────────────────────┐   │
│  │                    HEAP                             │   │
│  │   All objects live here.                           │   │
│  │   Garbage collected.                               │   │
│  │   Shared across ALL threads.                       │   │
│  └─────────────────────────────────────────────────────┘   │
│                                                            │
│  ┌─────────────────────────────────────────────────────┐   │
│  │                  METASPACE                          │   │
│  │   Class definitions, method bytecode, constants.   │   │
│  │   Grows dynamically. NOT in the heap.              │   │
│  └─────────────────────────────────────────────────────┘   │
│                                                            │
│  Per-Thread (each thread owns its own):                    │
│  ┌──────────────┐  ┌───────────┐  ┌───────────────────┐   │
│  │  JVM Stack   │  │PC Register│  │ Native Method Stack│   │
│  │              │  │           │  │                    │   │
│  │ Stack frames │  │ Points to │  │ For native (JNI)   │   │
│  │ for each     │  │ current   │  │ method calls       │   │
│  │ method call  │  │ instruction│  │                    │   │
│  └──────────────┘  └───────────┘  └───────────────────┘   │
└────────────────────────────────────────────────────────────┘
```

### The Stack Frame

Every method call creates a **stack frame** on the thread's JVM stack:

```
Thread Stack (grows downward)

┌──────────────────────────────┐
│   main() frame               │
│   ─────────────────────────  │
│   Local Variables:           │
│     slot 0: args (String[])  │
│     slot 1: x = 10           │
│     slot 2: y = 20           │
│   Operand Stack:             │
│     [empty after computation]│
│   Return address             │
└──────────────────────────────┘
```

When `main` calls `println`, a new frame is pushed on top. When `println` returns, it's popped.

---

## 1.7 — Execution: Interpreter → JIT Compiler

The JVM doesn't immediately compile bytecode to machine code (unlike, say, Go or C). It starts by **interpreting**.

```
Bytecode instruction
        │
        ▼
   Interpreter
   (executes one instruction at a time)
        │
        ▼
   Machine code executed
```

This is slow but allows immediate startup. Then the JIT kicks in:

```
              JVM Execution Engine
              ┌──────────────────────────────────┐
              │                                  │
              │   Interpreter                    │
              │   (cold code, first calls)       │
              │        │                         │
              │        │ hot code detected        │
              │        ▼                         │
              │   JIT Compiler (C1 → C2)         │
              │   (compile to native machine     │
              │    code, cache it)               │
              │        │                         │
              │        ▼                         │
              │   Native code runs directly      │
              │   (no interpretation overhead)   │
              └──────────────────────────────────┘
```

### Two Tiers of JIT

| Tier | Name | When | What it does |
|------|------|------|--------------|
| C1 | Client Compiler | After ~1,000 invocations | Fast compilation, basic optimization |
| C2 | Server Compiler | After ~10,000 invocations | Aggressive optimization, inlining |

**This is why Java apps are slow to start but fast after warm-up.** The JIT needs to observe real execution patterns before optimizing.

---

## 1.8 — Full End-to-End Trace for `java Main`

Let's trace every step:

```
$ java Main
    │
    ▼
1. OS creates a process. JVM native binary starts.

    │
    ▼
2. JVM allocates Heap, Metaspace, bootstraps itself.

    │
    ▼
3. Bootstrap ClassLoader loads java.lang.Object, java.lang.String,
   java.lang.System, etc. from rt.jar / jdk modules.

    │
    ▼
4. Application ClassLoader locates Main.class on classpath.
   Reads bytes. Creates internal Class object. (Loading)

    │
    ▼
5. Verification: JVM validates bytecode structure. (Linking/Verify)

    │
    ▼
6. Preparation: static fields of Main get default values. (Linking/Prepare)

    │
    ▼
7. Resolution: symbolic references resolved. (Linking/Resolve)

    │
    ▼
8. Initialization: Main has no static blocks, so this is trivial.

    │
    ▼
9. JVM locates the main(String[]) method in Main's Class object.

    │
    ▼
10. JVM creates the main thread. Allocates a JVM Stack for it.

    │
    ▼
11. A Stack Frame is pushed for main().
    Local variable slots allocated: args, x, y.

    │
    ▼
12. Interpreter begins executing bytecode:
    bipush 10  → push 10 onto operand stack
    istore_1   → pop 10, store into slot 1 (x)
    bipush 20  → push 20
    istore_2   → store into slot 2 (y)
    getstatic  → push System.out reference
    iload_1    → push x (10)
    iload_2    → push y (20)
    iadd       → pop both, push 30
    invokevirtual → call println(30)

    │
    ▼
13. New Stack Frame pushed for println().
    println executes. Output: 30.
    Frame popped.

    │
    ▼
14. main() finishes. Frame popped. Stack empty.

    │
    ▼
15. JVM initiates shutdown. Runs shutdown hooks.
    GC cleans up. Process exits.
```

---

## 1.9 — Experiments To Run

### Experiment 1: See the bytecode

```bash
cd src
javac Main.java
javap -c Main
```

Try to match each bytecode instruction to the line in your source code.

### Experiment 2: See verbose class loading

```bash
java -verbose:class Main
```

Watch which classes are loaded and in what order. Notice how many classes are loaded just to run `System.out.println`.

### Experiment 3: See JIT compilation in action

```bash
java -XX:+PrintCompilation Main
```

You'll see which methods are JIT compiled. (Most of what prints will be JDK internal methods warming up.)

### Experiment 4: Inspect the .class file size

```bash
ls -la *.class
xxd Main.class | head -20
```

The first 4 bytes will always be `CA FE BA BE` — the Java class file magic number. That's how the JVM knows a file is a valid class.

---

## 1.10 — Mental Model

After this chapter, this is what you should visualize:

```
Your .java file
    │
    │ javac compiles
    ▼
.class (bytecode)  ← Portable. Not machine code.
    │
    │ JVM loads via ClassLoader (Bootstrap → App)
    ▼
Class metadata in Metaspace
    │
    │ Initialization (static blocks run)
    ▼
JVM finds main(), creates main thread
    │
    │ Push Stack Frame
    ▼
Interpreter executes bytecode instruction by instruction
    │
    │ Hot code detected (many calls)
    ▼
JIT compiles hot methods to native machine code
    │
    ▼
CPU executes native instructions
    │
    ▼
Process exits
```

---

## 1.11 — Important Rules

1. **`.class` files contain bytecode, not machine code.** They're platform-independent.
2. **The JVM is a stack machine.** Operations happen by pushing/popping the operand stack.
3. **Class loading has three phases:** Loading → Linking (verify/prepare/resolve) → Initialization.
4. **Parent delegation:** ClassLoaders always ask their parent first. Core JDK classes can never be overridden.
5. **Heap is shared. Stack is per-thread.** This is the root cause of most concurrency issues.
6. **JIT only kicks in for hot code.** Cold code runs interpreted. This is why JVM apps are "slow to start, fast under load."
7. **Stack frames track method calls.** StackOverflowError happens when the stack grows too deep (infinite recursion).

---

## 1.12 — Failure Modes

| Failure | Root Cause |
|---------|------------|
| `ClassNotFoundException` | ClassLoader can't find the `.class` file on the classpath |
| `NoClassDefFoundError` | Class was found at compile time but missing at runtime |
| `VerifyError` | Bytecode failed JVM verification (malformed .class) |
| `StackOverflowError` | Thread's JVM stack exhausted (infinite recursion) |
| `OutOfMemoryError: Java heap space` | Heap exhausted, GC can't reclaim enough |
| `OutOfMemoryError: Metaspace` | Too many classes loaded, Metaspace full |
| `ExceptionInInitializerError` | An exception was thrown during class initialization (static block) |

---

## 1.13 — Interview Questions

Try answering these without looking at the notes:

1. **What is bytecode? Why does it exist?**
2. **What happens when you run `java Main`? Walk me through it.**
3. **What is the difference between the JDK, JRE, and JVM?**
4. **What is the parent delegation model in ClassLoading? Why was it designed that way?**
5. **What is the difference between Heap and Stack in the JVM?**
6. **What is a Stack Frame?**
7. **What is the JIT compiler? What problem does it solve? What are the trade-offs?**
8. **What is Metaspace? What was it called before Java 8?** (PermGen)
9. **When does class initialization happen?**
10. **What happens if a static initializer throws an exception?**

---

## 1.14 — Trade-offs

| Design Choice | Benefit | Cost |
|---------------|---------|------|
| Bytecode + JVM | Write once, run anywhere | Startup overhead, memory overhead |
| Interpreter-first | Fast startup | Slower peak throughput |
| JIT compilation | Fast peak throughput | Warm-up time, JIT overhead |
| Shared heap | Easy object sharing between threads | GC pauses, concurrency bugs |
| Parent delegation | Security, predictability | Complexity in frameworks (OSGi, app servers) |

---

## What's Next

Once you're comfortable explaining this chapter:
- You can trace `java Main` from OS → CPU
- You understand what bytecode is and why it exists
- You understand class loading and initialization order
- You understand the memory layout of the JVM
- You can explain JIT compilation trade-offs

**Chapter 2** will go deeper into: inheritance, polymorphism, interfaces, and what actually happens at runtime with dynamic dispatch — building on the JVM foundation you now have.

---

*Experiments to complete before moving on:*
- [ ] Run `javap -c Main` and trace each instruction
- [ ] Run `java -verbose:class Main` and count how many classes load
- [ ] Run `java -XX:+PrintCompilation Main`
- [ ] Find the `CA FE BA BE` magic bytes in `Main.class`
