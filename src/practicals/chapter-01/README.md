# Chapter 01 — Practicals: What Happens When You Run `java Main`?

> **Rule:** Do NOT run anything until you've written your prediction.
> Wrong predictions are MORE valuable than correct ones.

---

## Labs in This Chapter

| Lab | Topic | What You'll Break |
|-----|-------|-------------------|
| [Lab 01](lab-01-stack-overflow/) | StackOverflowError | Infinite recursion → observe stack depth |
| [Lab 02](lab-02-heap-oom/) | Heap OOM + GC | Fill the heap → watch GC struggle → OOM |
| [Lab 03](lab-03-classloading-order/) | Static init order | Predict class init sequence across 4 classes |
| [Lab 04](lab-04-classloader-hierarchy/) | ClassLoader hierarchy | Which loader loaded what? |
| [Lab 05](lab-05-init-error-cascade/) | ExceptionInInitializerError | Break a static block → cascade failure |
| [Lab 06](lab-06-jit-warmup/) | JIT warm-up | Cold vs hot performance numbers |
| [Lab 07](lab-07-thread-stacks/) | Thread stacks + memory | Multiple threads, dump stacks, cap with -Xss |
| [Lab 08](lab-08-bytecode-reverse/) | Bytecode reverse engineering | Reconstruct Java from javap output |

---

## How to Work Through a Lab

Each lab has:
- A **skeleton Java file** — you implement the TODOs
- A **README** — prediction questions, run commands, what to observe
- A **BREAK IT** section — deliberately break it to understand failure modes
- A **FIX IT** section — understand why it broke and fix it

**Workflow:**
```
Read the README
    ↓
Write your prediction (pen + paper or comment in code)
    ↓
Implement the TODO
    ↓
Run the experiment
    ↓
Compare prediction vs reality
    ↓
BREAK IT
    ↓
Observe the failure
    ↓
FIX IT
    ↓
Answer the interview questions at the bottom
```

---

## JVM Flags Reference (you'll use these)

```bash
# Heap size
-Xms256m -Xmx512m

# See GC activity
-verbose:gc
-Xlog:gc*

# See all class loading
-verbose:class

# See JIT compilation
-XX:+PrintCompilation

# Set thread stack size
-Xss256k

# Disable JIT (run purely interpreted)
-Xint

# Force C1 only (no C2)
-XX:TieredStopAtLevel=1

# Dump heap on OOM
-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=./heap-dump.hprof

# Show JVM memory at startup
-XX:+PrintFlagsFinal | grep -i heap
```

---

## Setup

All labs are in `/lab-XX-*/`.

Compile and run from within each lab folder:
```bash
cd practicals/chapter-01/lab-01-stack-overflow
javac StackCrasher.java
java StackCrasher
```

Or compile from project root:
```bash
javac practicals/chapter-01/lab-01-stack-overflow/StackCrasher.java
java -cp practicals/chapter-01/lab-01-stack-overflow StackCrasher
```
