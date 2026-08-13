# Lab 07 — Thread Stacks: Every Thread Pays Memory, Even Waiting

## What You're Exploring

The JVM Stack is **per-thread**.
Each thread gets its own stack at creation — even if that thread is just sleeping.

This is the fundamental reason why:
- You can't have millions of Java threads
- Blocking I/O is expensive (thread holds its stack while waiting)
- Thread pools exist
- Reactive/virtual thread models were invented

---

## Part A — Predict

```
PREDICTION 1:
If you create 100 threads each with a 1MB stack (-Xss1m),
how much memory do their stacks consume?
Your answer: _______________________________________________

PREDICTION 2:
A thread is BLOCKED waiting for I/O (sleeping in this lab).
Does it still own its stack? Does it release it?
Your answer: _______________________________________________

PREDICTION 3:
How many OS threads can a typical 8GB machine support,
given that each thread needs ~1MB of stack?
(Ignore heap and other overhead)
Your answer: _______________________________________________
```

---

## Part B — Run It: Inspect Live Stacks

```bash
javac ThreadStackInspector.java
java ThreadStackInspector
```

---

## Part C — Get a Thread Dump

While the program is running (it pauses for input), open a NEW terminal and:

```bash
# Find the Java process PID
jps

# Send SIGQUIT to get a thread dump to stdout
kill -3 <PID>

# Or use jstack
jstack <PID>
```

**Observe in the thread dump:**
- How many threads exist? (More than you created — JVM creates GC threads, etc.)
- What is the state of your worker threads?
- What is the state of the main thread?
- What does each stack frame show?

---

## Part D — Memory Per Thread

```bash
# Create 50 threads, each with a 2MB stack
java -Xss2m -Xmx64m ThreadStackInspector 50

# Create 200 threads with default stack
java -Xss512k ThreadStackInspector 200

# Try to create 5000 threads
java -Xss512k ThreadStackInspector 5000
```

**Observe:**
- At what count do you start failing?
- What error appears?
- How does this help you understand why Tomcat's default thread pool is 200?

---

## Part E — Stack Depth Under Calls

Each lab-01 recursive call deepened the stack. Now visualize it while the thread runs.

The skeleton creates threads at varying call depths. Use `Thread.getAllStackTraces()` to print all stacks live.

---

## Interview Questions

1. How much memory does a Java thread consume? Where does it come from?
2. A server has 200 threads and each is blocked waiting on a database query. What's wrong?
3. What is the relationship between thread count and `-Xss`?
4. What does "thread dump" mean? How do you get one in production?
5. What is "BLOCKED" vs "WAITING" vs "TIMED_WAITING" in a thread dump?
6. How does virtual threads (Project Loom) change this memory model?
