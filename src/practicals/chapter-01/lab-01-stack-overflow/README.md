# Lab 01 — StackOverflowError: The Thread Stack Has a Limit

## What You're Exploring

Every thread gets its own JVM Stack.
Every method call pushes a new **Stack Frame** onto that stack.
The stack has a finite size.
When you push too many frames — it overflows.

---

## Part A — Predict Before You Code

Read `StackCrasher.java`. Before you run it, answer these:

```
PREDICTION 1:
What will happen when you call countDown(1_000_000)?
Your answer: it'll fill the stack quickly and once stack limit is reached it'll overflow

PREDICTION 2:
At what approximate recursion depth will the JVM throw?
Your answer: well it'll depend on the stack frame size for frame with no variables it'll be on higher size while for stack frame with variable it'll take fewer stack frames

PREDICTION 3:
Can you catch StackOverflowError with a try-catch?
What would happen if you tried?
Your answer: You can catch an error using try-catch and show a message in catch block once the catch block ends the execution resumes you need to throw the error to stop execution right there (right?)
```

Write your predictions in the comments at the top of the file before running.

---

## Part B — Run It (Default Stack)

```bash
javac StackCrasher.java
java StackCrasher
```

**Observe:**
- What is the actual depth at overflow?
- What does the stack trace look like?
- How many lines does the stack trace print? Why does it stop there?

---

## Part C — Change the Stack Size

The JVM allows you to control the thread stack size with `-Xss`.

Try:
```bash
java -Xss512k StackCrasher   # smaller stack
java -Xss4m   StackCrasher   # larger stack
java -Xss64m  StackCrasher   # very large stack
```

**Observe:**
- How does depth change with stack size?
- Is the relationship linear?
- What happens if you set it too small? (Try `-Xss64k`)

---

## Part D — BREAK IT: Make It Harder to Diagnose

Modify `StackCrasher.java` to add a few local variables inside the recursive method:

```java
// Add these inside countDown():
long a = depth * 2;
long b = depth * 3;
long c = a + b;
String label = "depth-" + depth;
```

**Predict:** Will the overflow depth change? By more or less? Why?

Run and observe. Then explain WHY the depth changes based on what you know about stack frames.

---

## Part E — FIX IT: Tail Recursion (Sort Of)

Rewrite `countDown` iteratively so it never overflows regardless of `n`.

The fix is trivial. But before fixing, answer:

> "Why doesn't Java optimize tail recursion automatically the way Scala or Kotlin can?"
> (Hint: think about the JVM stack frame contract and debugging)

---

## Part F — BREAK IT: Catch the Error

Add a try-catch around your recursive call that catches `StackOverflowError`.

```java
try {
    countDown(1_000_000);
} catch (StackOverflowError e) {
    System.out.println("Caught at depth: ???");
}
```

**Predict:** Will this even work? What will the output be?

Run it. Then explain what you see.

---

## Interview Questions (answer without looking at notes)

1. What is a JVM Stack Frame? What does it contain?
Answer: A stack frame is part of the JVM stack and a frame is pushed whenever a method is invoked, every JVM stack has a finite size and stack frames occupy some sizes of it, while stack frame size depends on the local variable, operand stack, return address, method metadata.
2. What causes StackOverflowError?
Answer: When the java stack finite size is filled and still stack frames are pushed it causes memory space to overflow.
3. What's the default stack size per thread on a 64-bit JVM?
Its about 512kb to 1MB
4. Why is StackOverflowError an `Error` and not an `Exception`?
An Error is something that occured on the JVM level and application can't reasonably recover from that while exception is something that is caused due to your code and the application is expected handle that on its own.
5. If you had 1000 threads each with a 1MB stack — how much memory is that?
1000 * 1MB = 1GB
6. How does this relate to why you can't have millions of threads in a Java server?
We can't have millions of threads because every thread has JVM stack associated with it and has size of 1MB per thread. so one thread all method calls(stack frames) should fit within that 1MB size. 


