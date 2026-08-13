# Lab 05 — ExceptionInInitializerError: When Static Blocks Explode

## What You're Exploring

If an exception escapes a static block, the class is permanently poisoned.
No code can ever successfully use that class again — in the same JVM process.

This is one of the nastiest failure modes because:
1. The original exception is often lost (wrapped)
2. Every subsequent attempt to use the class fails with a different error
3. It's hard to diagnose from logs alone

---

## Part A — Predict

```
PREDICTION 1:
If a static block throws RuntimeException, what exception
does the CALLER get?
Your answer: _______________________________________________

PREDICTION 2:
If you catch ExceptionInInitializerError and then try to
use the same class again, what happens?
Your answer: _______________________________________________

PREDICTION 3:
Can you "reset" a class after its initialization failed?
Your answer: _______________________________________________
```

---

## Part B — Run It

```bash
javac BrokenInitializer.java
java BrokenInitializer
```

---

## Part C — Dig Into the Exception Chain

When you catch `ExceptionInInitializerError`, look at:

```java
} catch (ExceptionInInitializerError e) {
    System.out.println("Caught: " + e);
    System.out.println("Cause: " + e.getCause());      // original exception
    System.out.println("Cause class: " + e.getCause().getClass().getName());
}
```

**Observe:**
- The error wraps the original cause
- The original message is preserved

In production, junior devs often only look at the top-level error and miss the actual cause.

---

## Part D — BREAK IT: The Class Is Permanently Dead

After catching `ExceptionInInitializerError`, try to use the broken class again in the same try-catch.

```
PREDICT: What exception do you get on the second attempt?
   a) ExceptionInInitializerError again
   b) NoClassDefFoundError
   c) ClassNotFoundException
   d) It works fine the second time

Your answer: _______________
```

Run it. The answer reveals something important about the JVM's class lifecycle.

---

## Part E — Real-World Scenario

In production, this failure mode appears as:

```
ERROR: Could not autowire bean 'DatabaseService'
Caused by: java.lang.NoClassDefFoundError: Could not initialize class DatabaseService
```

If you only look at `NoClassDefFoundError`, you'll never find the real cause.

**Your task:** 
- Look at the CAUSE chain: `NoClassDefFoundError` → what caused it?
- The real error was earlier in the log

Implement `ProductionSimulator` (skeleton below the main class) to simulate this pattern.

---

## Interview Questions

1. What is `ExceptionInInitializerError`? What causes it?
2. What is `NoClassDefFoundError`? How is it different from `ClassNotFoundException`?
3. Why does trying to use a class with failed initialization throw `NoClassDefFoundError` (not the original error)?
4. In a Spring app, where do you typically see `ExceptionInInitializerError`?
5. How would you diagnose this in production logs?
