# Lab 03 — Static Initialization Order: The Order You Think Is Wrong

## What You're Exploring

When does a class actually initialize?
What order do static blocks run across multiple classes?
What happens when initialization fails?
What happens when two classes depend on each other during initialization?

This lab will break your intuition about "when things run."

---

## Part A — Predict the Output BEFORE compiling

Open `ClassInitOrder.java`. Read through ALL four classes.

**Do NOT compile or run yet.**

Write down, line by line, exactly what you think will print when `main()` runs:

```
PREDICTION (write exact expected output, one line per println):
Line 1: _______________
Line 2: _______________
Line 3: _______________
Line 4: _______________
Line 5: _______________
Line 6: _______________
...and so on
```

Seriously — do this before you run. This is the entire point of the lab.

---

## Part B — Compile and Run

```bash
javac ClassInitOrder.java
java ClassInitOrder
```

Compare your prediction with reality. If you were wrong (you probably were):
- Identify exactly WHERE your mental model diverged
- Explain WHY the actual order is what it is

---

## Part C — Rule Extraction

From what you observed, complete these rules:

```
RULE 1: A class is initialized when ___________________________
         (NOT when it is declared, loaded, or referenced as a type)

RULE 2: Parent class is initialized _____________ child class.

RULE 3: Static fields are initialized _____________ static blocks
         (or are they interleaved?)

RULE 4: If class A references class B, B is initialized _______________
```

---

## Part D — BREAK IT: Circular Static Initialization

Add this to your experiment: Class A references B in its static block,
and class B references A in its static block.

**Predict:** Does this compile? Does it run? What happens?

```java
class CircularA {
    static int value = CircularB.value + 1;
}
class CircularB {
    static int value = CircularA.value + 1;
}
```

Run it. Observe. What are the actual values? Are they what you expect?

**This is a real production bug.** It silently produces wrong values, not an exception.

---

## Part E — BREAK IT: ExceptionInInitializerError

Modify one class's static block to throw a RuntimeException.

```
PREDICT: What happens to:
  - That class?       _______________
  - Other classes that try to use it?  _______________
  - The JVM?         _______________
```

Run it. You'll see `ExceptionInInitializerError` wrapping your original exception.

Now: try to instantiate that class a SECOND time after catching the error.
What happens? (Hint: the JVM remembers failed initialization.)

---

## Interview Questions

1. When is a class initialized? What triggers it?
2. What is the difference between "class loading" and "class initialization"?
3. What is `ExceptionInInitializerError`? Can you recover from it?
4. Why should you avoid complex logic in static initializers?
5. What is the "double-checked locking" singleton pattern and how does static initialization relate to it?
6. You have class A with a static field that depends on class B's static field. B depends on A. What happens?
