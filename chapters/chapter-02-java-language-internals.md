# Chapter 2 — Java Language Internals

> **Goal:** Move beyond "how to use" inheritance, polymorphism, generics, and exceptions —
> to understanding exactly what the JVM does with them at runtime.

---

## 2.1 — Inheritance and the Object Graph

Every class in Java secretly extends `java.lang.Object`. Even if you write:

```java
public class Animal {
    String name;
}
```

The JVM sees:

```
java.lang.Object
       │
       ▼
    Animal
```

### What does inheritance mean in memory?

When you create an object, the heap allocation includes fields from **all ancestors**, laid out contiguously:

```
new Dog("Rex", "Labrador")

Heap object layout:
┌──────────────────────────────────┐
│ Object header (mark word + klass)│  ← JVM internal, ~16 bytes
├──────────────────────────────────┤
│ Object.fields (none here)        │
├──────────────────────────────────┤
│ Animal.name = "Rex"              │  ← reference to String on heap
├──────────────────────────────────┤
│ Dog.breed = "Labrador"           │  ← reference
└──────────────────────────────────┘
```

The object header contains a **klass pointer** — a reference to the class metadata in Metaspace. This is how the JVM knows what type the object really is at runtime.

---

## 2.2 — Polymorphism and Dynamic Dispatch

This is the most important runtime concept in OOP.

### The Setup

```java
class Animal {
    void speak() { System.out.println("..."); }
}

class Dog extends Animal {
    @Override
    void speak() { System.out.println("Woof"); }
}

class Cat extends Animal {
    @Override
    void speak() { System.out.println("Meow"); }
}
```

```java
Animal a = new Dog();
a.speak();  // Which speak() runs?
```

**Prediction question:** At compile time, the variable `a` is typed as `Animal`. Does `javac` call `Animal.speak()` or `Dog.speak()`?

---

### How It Actually Works: The vtable

The JVM uses a structure called the **virtual method table (vtable)**. Every class has one in Metaspace.

```
Animal vtable:
┌──────────────────────────────┐
│ 0: Object.toString → ...     │
│ 1: Object.equals   → ...     │
│ 2: Object.hashCode → ...     │
│ 3: Animal.speak    → Animal.speak() code │
└──────────────────────────────┘

Dog vtable (inherits + overrides):
┌──────────────────────────────┐
│ 0: Object.toString → ...     │
│ 1: Object.equals   → ...     │
│ 2: Object.hashCode → ...     │
│ 3: Animal.speak    → Dog.speak() code  │  ← overridden!
└──────────────────────────────┘
```

When you call `a.speak()`:

```
a.speak()
    │
    ▼
JVM follows klass pointer in a's object header
    │
    ▼
Finds: this object is a Dog
    │
    ▼
Looks up index 3 in Dog's vtable
    │
    ▼
Executes Dog.speak()
```

This is called **invokevirtual** in bytecode — the same instruction you saw in Chapter 1.

### The Bytecode Proof

```bash
javap -c YourClass
```

You'll see `invokevirtual` for overridable methods and `invokespecial` for constructors, `super.` calls, and `private` methods (which can't be overridden, so no vtable lookup needed).

| Instruction | Used for |
|-------------|----------|
| `invokevirtual` | Instance methods (virtual dispatch via vtable) |
| `invokespecial` | Constructors, `super.method()`, `private` methods |
| `invokestatic` | Static methods |
| `invokeinterface` | Interface method calls (slightly different lookup) |
| `invokedynamic` | Lambdas, method handles (Java 7+) |

---

## 2.3 — Interfaces vs Abstract Classes (Runtime Reality)

You know the syntax difference. Let's understand the runtime difference.

### Abstract Class

```java
abstract class Shape {
    abstract double area();
    void describe() { System.out.println("I am a shape"); }
}
```

- Forms a normal inheritance chain.
- `describe()` is placed in the vtable.
- `area()` has a vtable slot but points to nothing (must be overridden).

### Interface

```java
interface Drawable {
    void draw();
    default void highlight() { System.out.println("highlighted"); }
}
```

Interfaces have their own method table: the **itable** (interface table).

```
Circle object
    │
    │ klass pointer
    ▼
Circle class metadata (Metaspace)
    │
    ├── vtable (for class hierarchy: Object, Shape, Circle)
    │
    └── itable (for each interface implemented)
         ├── Drawable → [draw → Circle.draw(), highlight → default]
         └── Serializable → [...]
```

**Why does this matter?**

- `invokevirtual` (class methods) is a direct vtable index lookup — O(1).
- `invokeinterface` (interface methods) requires scanning the itable — slightly more expensive.

The JIT eliminates this overhead for monomorphic call sites (where only one concrete type is ever used in practice).

---

## 2.4 — `final`, Immutability, and Inlining

### `final` class

```java
public final class String { ... }
```

`String` is `final` — no subclasses possible. This means:
- No vtable slot needed for String methods.
- JIT can **inline** calls directly (no dispatch overhead).
- This is a major reason String operations are fast.

### `final` field vs immutability

```java
class Point {
    final int x;
    final int y;
    Point(int x, int y) { this.x = x; this.y = y; }
}
```

`final` fields get a special JVM guarantee: **safe publication**. Once a constructor completes, other threads are guaranteed to see the initialized values of `final` fields — without explicit synchronization. This matters enormously for concurrency (more in Chapter 4).

### True Immutability

An immutable object requires:
1. All fields `final`
2. No mutable fields exposed
3. Fields only set in constructor
4. No subclassing (or `final` class)

`String`, `Integer`, `LocalDate` are all immutable this way.

---

## 2.5 — Records (Java 16+)

```java
record Point(int x, int y) {}
```

The compiler generates:
- Constructor
- `x()` and `y()` accessors
- `equals()` based on all fields
- `hashCode()` based on all fields
- `toString()`

Under the hood, a record is:
- A `final` class
- With `private final` fields
- Shallow immutability (the references are final, but if a field is a mutable object, it can change)

**Interview gotcha:** A `record` with a `List` field is NOT deeply immutable.

---

## 2.6 — Enums: More Than Constants

```java
enum Status { PENDING, ACTIVE, CLOSED }
```

`javac` compiles this into roughly:

```java
public final class Status extends Enum<Status> {
    public static final Status PENDING = new Status("PENDING", 0);
    public static final Status ACTIVE  = new Status("ACTIVE", 1);
    public static final Status CLOSED  = new Status("CLOSED", 2);

    private static final Status[] $VALUES = { PENDING, ACTIVE, CLOSED };
}
```

Important implications:
- Enum constants are **singleton objects** — safe to compare with `==`.
- They're initialized in the static initializer of the class — loaded once.
- Enums can have fields, methods, and implement interfaces.

---

## 2.7 — Exceptions and Stack Unwinding

### The Exception Pipeline

```java
void methodC() { throw new RuntimeException("fail"); }
void methodB() { methodC(); }
void methodA() { methodB(); }
```

```
Thread Stack before throw:
┌────────────────┐
│ methodC() frame│  ← throw happens here
├────────────────┤
│ methodB() frame│
├────────────────┤
│ methodA() frame│
├────────────────┤
│ main() frame   │
└────────────────┘

After throw (unwinding):
JVM looks in methodC's exception table → no handler
    │
    ▼
methodC frame POPPED
    │
JVM looks in methodB's exception table → no handler
    │
    ▼
methodB frame POPPED
    │
JVM looks in methodA's exception table → no handler
    │
    ▼
methodA frame POPPED
    │
Reaches main() → no handler
    │
    ▼
Thread terminates with stack trace printed
```

The **stack trace** you see is a snapshot of the frame stack at the moment the exception was created (`new RuntimeException()`), not at the moment it was thrown or caught.

### Checked vs Unchecked — The JVM Doesn't Care

The `checked`/`unchecked` distinction is **entirely enforced by `javac`**, not the JVM.

At the bytecode level, all exceptions behave identically. The JVM has no concept of "you must declare this." The compiler adds that rule on top.

```
javac enforces: "you must catch or declare IOException"
JVM sees:       "throw, unwind, catch — same mechanism either way"
```

### `try-with-resources` and `AutoCloseable`

```java
try (Connection conn = getConnection()) {
    // use conn
}
```

`javac` desugars this into:

```java
Connection conn = getConnection();
Throwable primary = null;
try {
    // use conn
} catch (Throwable t) {
    primary = t;
    throw t;
} finally {
    if (conn != null) {
        if (primary != null) {
            try {
                conn.close();
            } catch (Throwable suppressed) {
                primary.addSuppressed(suppressed);  // ← suppressed exceptions
            }
        } else {
            conn.close();
        }
    }
}
```

**Suppressed exceptions** exist because without this mechanism, if both the body and `close()` throw, the body's exception would be lost. `getSuppressed()` lets you retrieve the secondary exceptions.

---

## 2.8 — Generics and Type Erasure

### What You Write

```java
List<String> names = new ArrayList<>();
names.add("Alice");
String s = names.get(0);
```

### What the JVM Sees

```java
List names = new ArrayList();      // ← no type parameter at runtime
names.add("Alice");
String s = (String) names.get(0);  // ← compiler inserted cast
```

The type parameter `<String>` is **erased** at compile time. The JVM has no knowledge of generics. This is called **type erasure**.

```
Compile time (javac knows types):
  List<String>  →  compiler checks types  →  inserts casts
         │
         ▼
Runtime (JVM sees):
  List (raw)   →  no type info  →  just Object references
```

### Why Was Type Erasure Chosen?

Backward compatibility. Java 1.4 and earlier had raw `List`. When generics were added in Java 5, the bytecode format couldn't change — existing JVMs had to remain compatible. So generics became a compile-time-only feature.

### Implications

```java
// This works at compile time:
List<String> a = new ArrayList<>();
List<Integer> b = new ArrayList<>();

// At runtime, both are just ArrayList — they're the same type:
a.getClass() == b.getClass()  // TRUE
```

```java
// You CANNOT do:
List<String> list = new ArrayList<>();
if (list instanceof List<String>) { }  // ← compile error (can't check erased type)

// You CAN do:
if (list instanceof List) { }  // ← fine, checks raw type
```

### Wildcards and Bounds

```java
// Upper bounded: read-safe, write-unsafe
List<? extends Animal> animals;   // "List of some subtype of Animal"

// Lower bounded: write-safe, read-unsafe
List<? super Dog> dogs;           // "List of some supertype of Dog"
```

**PECS rule: Producer Extends, Consumer Super**

```
If you're READING from a collection  → use ? extends T  (producer)
If you're WRITING to a collection    → use ? super T    (consumer)
```

```java
// Copy from source to destination:
static <T> void copy(List<? extends T> src, List<? super T> dest) {
    for (T item : src) dest.add(item);
}
```

---

## 2.9 — Nested and Anonymous Classes

### Static Nested Class

```java
class Outer {
    static class Inner { }
}
```

Compiled to: `Outer$Inner.class`
- Has no reference to the enclosing `Outer` instance.
- Behaves like a top-level class that happens to be scoped inside another.

### Inner Class (Non-static)

```java
class Outer {
    class Inner {
        void hello() { System.out.println(Outer.this.name); }
    }
}
```

Compiled to: `Outer$Inner.class`
- **Secretly holds a reference to the enclosing `Outer` instance.**
- This reference is passed as a hidden constructor parameter.
- **Memory leak risk:** If `Inner` escapes its enclosing `Outer`, it keeps `Outer` alive in the heap.

### Anonymous Class

```java
Runnable r = new Runnable() {
    @Override
    public void run() { System.out.println("running"); }
};
```

Compiled to: `YourClass$1.class`

If it captures a local variable, that variable must be **effectively final** — because the anonymous class copies the variable's value (it can't update the original since it may outlive the stack frame).

### Lambda (Java 8+)

```java
Runnable r = () -> System.out.println("running");
```

Lambdas are **not** anonymous classes at the bytecode level. They use `invokedynamic` and `LambdaMetafactory` to create lightweight objects at runtime. Less overhead than anonymous classes.

---

## 2.10 — Initialization Order (The Full Picture)

This is a common source of bugs and interview questions.

```java
class Parent {
    static int parentStatic = initParentStatic();
    int parentInstance = initParentInstance();

    static { System.out.println("Parent static block"); }
    { System.out.println("Parent instance block"); }

    Parent() { System.out.println("Parent constructor"); }
}

class Child extends Parent {
    static int childStatic = initChildStatic();
    int childInstance = initChildInstance();

    static { System.out.println("Child static block"); }
    { System.out.println("Child instance block"); }

    Child() { System.out.println("Child constructor"); }
}
```

**Predict the output order when `new Child()` is called.**

The actual order:

```
1. Parent class loaded → Parent static field initialized → Parent static block
2. Child class loaded  → Child static field initialized  → Child static block
(Steps 1 & 2 happen once per class, on first use)

3. new Child() called:
   a. super() called implicitly (or explicitly)
   b. Parent instance field initialized → Parent instance block
   c. Parent constructor body
   d. Child instance field initialized → Child instance block
   e. Child constructor body
```

```
Output:
Parent static field
Parent static block
Child static field
Child static block
--- (above only once, on first use of Child) ---
Parent instance field
Parent instance block
Parent constructor
Child instance field
Child instance block
Child constructor
```

**Rule:** Static things fire top-to-bottom, parent-before-child, once. Instance things fire each time — parent-before-child — on every `new`.

---

## 2.11 — Experiments To Run

### Experiment 1: Prove dynamic dispatch with javap

Create:
```java
// Animal.java
class Animal {
    void speak() { System.out.println("..."); }
}

// Dog.java
class Dog extends Animal {
    @Override
    void speak() { System.out.println("Woof"); }
}

// Main.java
public class Main {
    public static void main(String[] args) {
        Animal a = new Dog();
        a.speak();
    }
}
```

Compile and run:
```bash
javac *.java
javap -c Main
```

Look for `invokevirtual` — the JVM doesn't know at compile time what `speak()` to call. It decides at runtime via the vtable.

### Experiment 2: Prove type erasure

```java
import java.util.*;
import java.lang.reflect.*;

public class ErasureDemo {
    public static void main(String[] args) throws Exception {
        List<String> strings = new ArrayList<>();
        List<Integer> ints    = new ArrayList<>();

        System.out.println(strings.getClass() == ints.getClass()); // true!

        // Bypass generics at runtime (unsafe, but proves erasure)
        Field f = ArrayList.class.getDeclaredField("elementData");
        // Even reflection can't tell you the original <String>
    }
}
```

### Experiment 3: Initialization order trap

```java
class Config {
    static final int VALUE = compute();

    static int compute() {
        System.out.println("compute() called, VALUE=" + VALUE);
        return 42;
    }
}
```

What prints? Why? (VALUE is 0 at the time `compute()` runs — still in Preparation phase.)

### Experiment 4: Anonymous class vs lambda — class files

Write both an anonymous `Runnable` and a lambda `Runnable`. Compile and count the `.class` files.

```bash
javac Demo.java
ls Demo*.class
```

The anonymous class produces `Demo$1.class`. The lambda does not produce an extra class file.

---

## 2.12 — Mental Model

```
class definition
    │
    │ stored in Metaspace
    ▼
Class object + vtable + itable

new Object()
    │
    │ allocated on Heap
    ▼
Object memory:
  [header: mark + klass pointer]
  [parent fields]
  [own fields]

method call a.speak()
    │
    │ follow klass pointer → find vtable
    ▼
vtable[speak index] → actual implementation
    │ (invokevirtual)
    ▼
Correct method runs regardless of declared type
```

---

## 2.13 — Important Rules

1. **Dynamic dispatch happens via vtable lookup** on the object's actual runtime type, not the declared type.
2. **`invokespecial` bypasses vtable** — used for constructors, private methods, and `super.` calls.
3. **Generics are compile-time only.** The JVM has no generic type information at runtime (type erasure).
4. **Inner (non-static) classes hold a hidden reference** to the enclosing instance — memory leak risk.
5. **Lambdas are NOT anonymous classes.** They use `invokedynamic` and are lighter.
6. **Static things first, instance things per-object.** Parent before child. Top to bottom within a class.
7. **`final` fields have a JVM-level safety guarantee** — visible to other threads after constructor completes.
8. **Checked vs unchecked is a compiler fiction.** The JVM treats all exceptions identically.

---

## 2.14 — Failure Modes

| Failure | Root Cause |
|---------|------------|
| `ClassCastException` | Erased generic type cast failed at runtime |
| Memory leak with inner class | Non-static inner class keeps enclosing object alive |
| `NullPointerException` in constructor | Calling overridable method in constructor — subclass method runs before subclass fields are initialized |
| `ExceptionInInitializerError` | Static block or static field initializer threw |
| Initialization deadlock | Two classes' static initializers depend on each other |

### The Constructor + Polymorphism Trap

```java
class Parent {
    Parent() {
        init();  // ← calling overridable method in constructor!
    }
    void init() { System.out.println("Parent.init"); }
}

class Child extends Parent {
    String name = "Child";
    @Override
    void init() { System.out.println("name=" + name); }
}

new Child();
// Prints: name=null
// Because Child.init() runs BEFORE Child's fields are initialized
```

**Rule: Never call overridable methods in constructors.**

---

## 2.15 — Interview Questions

1. **How does method overriding work at the JVM level?**
2. **What is the difference between `invokevirtual` and `invokespecial`?**
3. **What is type erasure? Why was it designed that way?**
4. **Can you check `instanceof List<String>` at runtime? Why or why not?**
5. **What is the PECS rule?**
6. **What is the difference between a static nested class and an inner class?**
7. **Why can a lambda only capture effectively final variables?**
8. **What is the initialization order when `new Child()` is called?**
9. **Why should you never call an overridable method from a constructor?**
10. **What is the runtime difference between an anonymous class and a lambda?**
11. **What does `final` on a field guarantee in a concurrent context?**
12. **Are enums singletons? Is `==` comparison safe for enums?**

---

## 2.16 — Trade-offs

| Design | Benefit | Cost |
|--------|---------|------|
| Type erasure | Backward compatibility with pre-generics code | No runtime generic type info, ugly wildcards |
| Dynamic dispatch via vtable | Flexibility, polymorphism | Slight indirection vs direct call |
| `final` class/method | JIT can inline, better performance | Less flexibility |
| Checked exceptions | Compiler enforces error handling | Verbose, leaks implementation details |
| Immutability | Thread safety, no defensive copies | More object allocation |

---

## What's Next

You now understand:
- How objects are laid out in memory
- How vtable dispatch works (why `Animal a = new Dog(); a.speak()` calls `Dog.speak()`)
- Why generics disappear at runtime
- The full initialization order
- The real difference between lambdas and anonymous classes

**Chapter 3** goes into Collections and Functional Java — specifically, what's really happening inside `HashMap`, why it's not thread-safe, how `ConcurrentHashMap` fixes it, and how streams use lazy evaluation.

---

*Experiments to complete before moving on:*
- [ ] Run `javap -c` on a class that calls overridden methods — find `invokevirtual`
- [ ] Prove type erasure: two different `List<X>` have the same `.getClass()`
- [ ] Trigger the constructor + polymorphism NPE trap deliberately
- [ ] Count `.class` files: anonymous class vs lambda
