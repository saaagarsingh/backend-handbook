# Lab 04 — ClassLoader Hierarchy: Who Loaded What?

## What You're Exploring

Every class in the JVM was loaded by a ClassLoader.
Different ClassLoaders handle different classes:
- `Bootstrap` → `java.lang.*`, `java.util.*` (the JDK core)
- `Platform` → extension/platform modules
- `Application` → your code

And there's the parent delegation model:
> Before loading a class, always ask your parent first.

---

## Part A — Predict

```
PREDICTION 1:
What ClassLoader loaded java.lang.String?
Your answer: _______________________________________________

PREDICTION 2:
What ClassLoader loaded java.util.ArrayList?
Your answer: _______________________________________________

PREDICTION 3:
What ClassLoader loaded YOUR ClassLoaderExplorer class?
Your answer: _______________________________________________

PREDICTION 4:
If you print String.class.getClassLoader() what will it return?
(Hint: Bootstrap ClassLoader is native — it's not a Java object)
Your answer: _______________________________________________
```

---

## Part B — Run It

```bash
javac ClassLoaderExplorer.java
java ClassLoaderExplorer
```

---

## Part C — The Parent Chain

Your `Application ClassLoader` has a parent chain. Walk it:

```java
ClassLoader cl = ClassLoaderExplorer.class.getClassLoader();
while (cl != null) {
    System.out.println(cl);
    cl = cl.getParent();
}
```

**Observe:**
- How many loaders in the chain?
- What are their class names?
- What is at the top? (`null` represents Bootstrap — it's native code)

---

## Part D — BREAK IT: Load the Same Class Twice

Can two ClassLoaders load the same class? Are the resulting `Class` objects equal?

Implement `DoubleLoader` in the skeleton:
- Create two separate `URLClassLoader` instances pointing to the same directory
- Load `ClassLoaderExplorer` with each
- Compare with `==` and `.equals()`

**Predict:** Are the two `Class` objects the same? Can you cast an instance from one to the other?

This is the root cause of `ClassCastException` in application servers. You'll understand it after this lab.

---

## Part E — Security: Try to Override String

Try to write your own `java/lang/String.java`:
1. Create file `java/lang/String.java` in this directory
2. Add a method that prints "HACKED"
3. Compile: `javac java/lang/String.java`
4. Run: `java -cp . ClassLoaderExplorer`

**Predict:** Does your `String` class get loaded?

Observe the result. Explain WHY the parent delegation model protects against this.

---

## Interview Questions

1. What are the three ClassLoaders in the JVM hierarchy?
2. What is parent delegation? Why was it designed this way?
3. If Bootstrap ClassLoader is asked to load `com.myapp.MyClass`, what happens?
4. Why does `String.class.getClassLoader()` return null?
5. In a Java EE / Spring Boot app, are all classes loaded by the same ClassLoader?
6. What is a `ClassCastException` caused by ClassLoader isolation?
7. Why does `instanceof` return false even if the class names are identical?
