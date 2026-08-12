# Chapter 3 — Collections + Functional Java

> **Goal:** Understand what's really inside `HashMap`, why it breaks under concurrency,
> how `ConcurrentHashMap` fixes it, how streams work lazily, and what functional
> interfaces actually compile down to.

---

## 3.1 — The Collection Hierarchy (Runtime Reality)

```
                    Iterable<E>
                        │
                        ▼
                   Collection<E>
                  /      |      \
                 /       |       \
            List<E>   Set<E>   Queue<E>
              /          \          \
    ArrayList           HashSet    PriorityQueue
    LinkedList          TreeSet    ArrayDeque
    Vector              LinkedHashSet

            Map<K,V>   (separate hierarchy — NOT a Collection)
              /    \
         HashMap   TreeMap
        LinkedHashMap
        ConcurrentHashMap
```

**Key truth:** `Map` does not extend `Collection`. It's a parallel hierarchy.

---

## 3.2 — ArrayList Internals

```java
List<String> list = new ArrayList<>();
```

Internally:

```
ArrayList object (heap)
┌────────────────────────────┐
│ Object[] elementData       │ → [ "a", "b", "c", null, null, null, null, null, null, null ]
│ int size = 3               │                               ▲
└────────────────────────────┘              capacity = 10 ──┘
```

### Growth Strategy

Default capacity: **10**

When you call `add()` and the array is full:

```
size == capacity
    │
    ▼
newCapacity = oldCapacity + (oldCapacity >> 1)
            = oldCapacity * 1.5
    │
    ▼
Arrays.copyOf(elementData, newCapacity)
    ← creates new array, copies all elements
    │
    ▼
Old array becomes garbage → GC'd
```

**O(1) amortized** for `add()` — occasional O(n) copy, but rare.
**O(n)** for `add(index, element)` — shifts all elements right.
**O(1)** for `get(index)` — direct array access.

### When to NOT use ArrayList

- Frequent insertions/removals in the **middle** → use `LinkedList` (O(1) pointer update vs O(n) shift)
- But: `LinkedList` has poor cache locality (each node is a separate heap object). For most real workloads, ArrayList beats LinkedList even for middle insertions due to CPU cache effects.

---

## 3.3 — HashMap Internals (The Deep Dive)

This is one of the most important data structures to understand deeply.

### The Structure

```
HashMap<String, Integer>

Internal array (table):
index  0      1      2      3      4      5      6      7  ...  15
     [ null ][ ─── ][null][ ─── ][null][null][null][ ─── ] ...  (16 buckets default)
              │              │                      │
              ▼              ▼                      ▼
           Node           Node                   Node
         key="b"        key="d"                key="h"
         val=2          val=4                  val=8
         next=null      next=─►Node            next=null
                              key="p"  ← collision! same bucket
                              val=16
                              next=null
```

### The `put()` Pipeline

```java
map.put("Alice", 42);
```

```
1. key.hashCode()
   ─────────────
   "Alice".hashCode() → some int, e.g., 63476538

2. hash spreading (JVM applies additional mixing)
   h = key ^ (key >>> 16)
   Spreads high bits into low bits to reduce clustering

3. bucket index = hash & (capacity - 1)
   e.g.,  63476538 & 15 = some index 0–15
   (capacity is always a power of 2, so & is faster than %)

4. Is bucket empty?
   YES → create Node, place it there. Done.
   NO  → collision. Walk the linked list:
         for each existing Node:
           if (node.hash == hash && node.key.equals(key))
             → REPLACE value  (same key)
           else
             → continue to next node
         If no match → append new Node at end

5. After insert: check size > capacity * loadFactor (default 0.75)
   YES → resize (see below)
```

### Collision Handling

```
Before Java 8:            After Java 8 (Java 8+):
                          (when bucket has ≥ 8 nodes)

Bucket 3:                 Bucket 3:
Node("a")                 TreeNode("a")
  │                       /          \
  ▼                   TreeNode      TreeNode
Node("q")             ("q")          ("z")
  │                   /    \
  ▼               TreeNode  ...
Node("z")
(linked list O(n))       (red-black tree O(log n))
```

**Treeification threshold = 8.** If a bucket has 8+ nodes, it converts to a red-black tree. This protects against hash flooding attacks where an attacker deliberately crafts keys to pile into one bucket.

### Resize (Rehash)

```
When: size > capacity * loadFactor
      e.g., 16 * 0.75 = 12 → resize at 13th entry

What happens:
┌────────────────────────────────────┐
│ New table = new array[capacity*2]  │  ← double the size
│ For EVERY existing node:           │
│   Recalculate bucket index         │
│   Place into new table             │
│ Old table → garbage                │
└────────────────────────────────────┘

Cost: O(n) — all n entries must be rehashed
```

**Pre-size your HashMap if you know the number of entries:**

```java
// Bad: will resize multiple times for 1000 entries
Map<String, Integer> map = new HashMap<>();

// Good: capacity = 1000/0.75 + 1 = 1335, rounds to 2048
Map<String, Integer> map = new HashMap<>(1334);
```

### Why HashMap Is NOT Thread-Safe

Under concurrent `put()` from two threads:

```
Thread 1                    Thread 2
────────                    ────────
put("a", 1)                 put("b", 2)
  hash → bucket 5             hash → bucket 5 (collision!)
  reads bucket 5 → null       reads bucket 5 → null
  creates Node("a")           creates Node("b")
  writes to bucket 5          writes to bucket 5
                              ← Thread 2 OVERWRITES Thread 1's node
                              Data loss!
```

Worse, during resize, two threads can create infinite loops in the internal linked list (pre-Java 8 bug — Java 8+ mitigates but still unsafe).

### The `equals` / `hashCode` Contract

```
If a.equals(b) is true  →  a.hashCode() == b.hashCode()  MUST be true
If a.hashCode() == b.hashCode()  →  a.equals(b) MAY be true or false (collision is ok)
```

**Breaking this contract corrupts HashMap:**

```java
class BadKey {
    int id;
    @Override public boolean equals(Object o) { return ((BadKey)o).id == this.id; }
    // hashCode NOT overridden → uses Object's identity hash
}

Map<BadKey, String> map = new HashMap<>();
BadKey k1 = new BadKey(1);
map.put(k1, "hello");

BadKey k2 = new BadKey(1); // same id, equals() returns true
map.get(k2);  // returns null!
// k1 and k2 have different hashCodes → different buckets → k2 not found
```

**Rule: Always override `hashCode` when overriding `equals`.**

---

## 3.4 — TreeMap Internals

```java
Map<String, Integer> map = new TreeMap<>();
```

Uses a **red-black tree** (self-balancing BST) internally.

```
       "mango"
      /        \
  "apple"     "orange"
      \           \
     "cherry"    "peach"
```

- `put()` / `get()` / `remove()` → O(log n)
- Keys are **always sorted** (natural order or custom `Comparator`)
- No `null` keys (would break comparison)
- Operations like `firstKey()`, `lastKey()`, `headMap()`, `tailMap()` are O(log n)

**Use TreeMap when you need sorted traversal. Use HashMap for raw O(1) speed.**

---

## 3.5 — ConcurrentHashMap (The Thread-Safe Fix)

### Java 7: Segment Locking

```
ConcurrentHashMap divided into 16 segments (default)
Each segment has its own lock

Segment 0   Segment 1  ...  Segment 15
[lock]      [lock]          [lock]
[bucket 0]  [bucket 1]      [bucket 15]
[bucket 16] [bucket 17]     [bucket 31]
...
```

16 threads can write simultaneously — each to a different segment.

### Java 8+: Per-Bucket CAS + Synchronized

Segments removed. Finer-grained locking:

```
For an EMPTY bucket:
  Use CAS (Compare-And-Swap) to insert atomically — no lock needed!

For a NON-EMPTY bucket:
  synchronized(firstNodeOfBucket) { ... }
  Only locks that one bucket's head node

For READ:
  No lock at all — volatile reads of node values
```

```
Thread 1 writes bucket 3    Thread 2 writes bucket 7
synchronized(bucket3.head)  synchronized(bucket7.head)
  → proceed simultaneously ✓
```

This means up to N-bucket concurrent writes (effectively lock-free for most operations).

### Key Differences from HashMap

| Feature | HashMap | ConcurrentHashMap |
|---------|---------|-------------------|
| Thread-safe | No | Yes |
| Null keys | Allowed | NOT allowed |
| Null values | Allowed | NOT allowed |
| Iteration consistency | Fail-fast (ConcurrentModificationException) | Weakly consistent (no exception) |
| `size()` accuracy | Exact | Approximate (uses LongAdder internally) |

**Why no null in ConcurrentHashMap?**

```java
map.get("key"); // returns null

// Was it null because the key doesn't exist?
// Or because the value IS null?

// In HashMap (single-thread), you can check containsKey().
// In ConcurrentHashMap (multi-thread), between get() and containsKey()
// another thread might have inserted or removed the key.
// → null is ambiguous → banned entirely.
```

---

## 3.6 — Other Collections Worth Knowing

### LinkedHashMap

- `HashMap` + doubly-linked list through entries
- Maintains **insertion order** (or access order if configured)
- Foundation for LRU cache:

```java
Map<String, Integer> lru = new LinkedHashMap<>(16, 0.75f, true) {
    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
        return size() > 100; // evict when over 100 entries
    }
};
```

### PriorityQueue

- Min-heap (binary heap) backed by an array
- `peek()` / `poll()` → O(log n)
- Not thread-safe → use `PriorityBlockingQueue`

### ArrayDeque

- Double-ended queue backed by a resizable circular array
- Preferred over `Stack` and `LinkedList` for queue/stack use cases
- Better cache locality than `LinkedList`

---

## 3.7 — Streams and Lazy Evaluation

### The Key Mental Model

A stream is a **pipeline of operations** that doesn't execute until a terminal operation is called.

```
List<String> names = List.of("Alice", "Bob", "Charlie", "Dave");

long count = names.stream()           // ← source (no work yet)
    .filter(n -> n.length() > 3)      // ← intermediate (no work yet)
    .map(String::toUpperCase)         // ← intermediate (no work yet)
    .count();                         // ← TERMINAL → pipeline executes NOW
```

### How the Pipeline Executes

NOT like this (eager, processes all elements per step):

```
// WRONG mental model:
Step 1: filter → ["Alice", "Charlie", "Dave"]   // entire list filtered
Step 2: map    → ["ALICE", "CHARLIE", "DAVE"]   // entire list mapped
Step 3: count  → 3
```

ACTUALLY like this (lazy, one element at a time):

```
// CORRECT mental model:
"Alice"   → filter (len>3: YES) → map → "ALICE"   → count++
"Bob"     → filter (len>3: NO)  → STOP. Bob never reaches map.
"Charlie" → filter (len>3: YES) → map → "CHARLIE" → count++
"Dave"    → filter (len>3: YES) → map → "DAVE"    → count++
count = 3
```

Each element travels through the entire pipeline before the next element starts.

### Short-Circuit Operations

Lazy evaluation enables short-circuiting:

```java
Optional<String> first = names.stream()
    .filter(n -> n.startsWith("C"))
    .findFirst();  // stops after first match — doesn't process rest
```

```
"Alice"   → filter (starts C: NO)
"Bob"     → filter (starts C: NO)
"Charlie" → filter (starts C: YES) → FOUND → pipeline stops
"Dave"    → never evaluated
```

### Stream Internal Structure

```
Stream pipeline is a linked list of Stage objects:

Source Stage (ReferencePipeline.Head)
     │
     ▼
Filter Stage (StatelessOp)
     │
     ▼
Map Stage    (StatelessOp)
     │
     ▼
Terminal Op  (TerminalOp) ← drives iteration
```

The terminal operation calls `spliterator()` on the source and pulls elements through each stage.

---

## 3.8 — Collectors

```java
Map<Integer, List<String>> byLength = names.stream()
    .collect(Collectors.groupingBy(String::length));
```

Common collectors:

| Collector | What it produces |
|-----------|-----------------|
| `toList()` | `ArrayList` |
| `toSet()` | `HashSet` |
| `toMap(k, v)` | `HashMap` |
| `groupingBy(fn)` | `Map<K, List<V>>` |
| `partitioningBy(pred)` | `Map<Boolean, List<V>>` |
| `joining(", ")` | `String` |
| `counting()` | `Long` |
| `summingInt(fn)` | `Integer` |

---

## 3.9 — Parallel Streams

```java
long count = names.parallelStream()
    .filter(n -> expensiveCheck(n))
    .count();
```

```
ForkJoinPool.commonPool()   (default: number of CPU cores - 1 threads)
        │
        ▼
Splits source into sub-ranges
        │
   ┌────┴────┐
   ▼         ▼
Thread 1   Thread 2   ...
filter     filter
   │         │
   └────┬────┘
        ▼
     combine results
```

### When Parallel Streams Help vs Hurt

| Scenario | Parallel | Why |
|----------|----------|-----|
| Large dataset, CPU-bound work | ✓ Good | More cores = faster |
| Small dataset (<1000 elements) | ✗ Bad | Thread overhead exceeds benefit |
| IO-bound operations | ✗ Bad | Threads block, don't help |
| Operations with shared mutable state | ✗ Dangerous | Race conditions |
| Ordered operations (`findFirst`, sorted) | ✗ Bad | Requires coordination |

**Rule: Default to sequential streams. Only go parallel for large, CPU-bound, stateless pipelines.**

---

## 3.10 — Functional Interfaces and Lambdas

### The Four Core Functional Interfaces

```
┌──────────────────────────────────────────────────────────────┐
│                   Functional Interface               │ Method  │
├──────────────────────────────────────────────────────────────┤
│ Supplier<T>        ()     → T                        │ get()   │
│ Consumer<T>        T      → void                     │ accept()│
│ Function<T,R>      T      → R                        │ apply() │
│ Predicate<T>       T      → boolean                  │ test()  │
│ BiFunction<T,U,R>  (T,U)  → R                        │ apply() │
│ UnaryOperator<T>   T      → T  (Function where T=R)  │ apply() │
│ BinaryOperator<T>  (T,T)  → T                        │ apply() │
└──────────────────────────────────────────────────────────────┘
```

### What a Lambda Compiles To

```java
Predicate<String> isLong = s -> s.length() > 5;
```

At the bytecode level:

```
1. javac emits an invokedynamic instruction
2. At runtime, first call triggers LambdaMetafactory
3. LambdaMetafactory generates a class on the fly that
   implements Predicate<String> and delegates to a
   synthetic static method in your class
4. Result is cached — subsequent calls reuse the object
```

This is NOT an anonymous class. No `MyClass$1.class` file is created. The class is generated at runtime in memory.

### Capturing Variables

```java
String prefix = "Hello";
Predicate<String> check = s -> s.startsWith(prefix);
```

`prefix` is captured. The lambda object holds a copy of `prefix`.

```
Lambda object (heap):
┌─────────────────────────────┐
│ captured: prefix = "Hello"  │  ← copy of the reference
│ method: test(String s) {    │
│   return s.startsWith(prefix);│
│ }                           │
└─────────────────────────────┘
```

`prefix` must be effectively final because if it could change after capture, the lambda would see the old value — confusing and bug-prone.

### Method References

```java
names.stream().map(String::toUpperCase)
// equivalent to: names.stream().map(s -> s.toUpperCase())
```

| Syntax | Equivalent lambda |
|--------|------------------|
| `String::toUpperCase` | `s -> s.toUpperCase()` |
| `System.out::println` | `s -> System.out.println(s)` |
| `String::new` | `s -> new String(s)` |
| `Integer::parseInt` | `s -> Integer.parseInt(s)` |

Method references are not faster — they compile to the same `invokedynamic`. They're just more readable.

---

## 3.11 — The `Optional` Type

```java
Optional<String> name = Optional.of("Alice");
Optional<String> empty = Optional.empty();
```

**What it is:** A container that may or may not hold a value. It forces the caller to handle the absent case.

**What it is NOT:** A replacement for null everywhere. Specifically:
- Don't use `Optional` as a method parameter
- Don't use `Optional` in fields
- Don't use `Optional` in collections
- Use `Optional` only as a **return type** for methods that may have no result

```java
// Good use:
Optional<User> findUser(int id) {
    return Optional.ofNullable(userMap.get(id));
}

// Usage:
findUser(42)
    .map(User::getName)
    .orElse("Unknown");

// Bad: throws NoSuchElementException if empty — just as bad as NPE
findUser(42).get();
```

---

## 3.12 — Experiments To Run

### Experiment 1: HashMap collision proof

```java
import java.util.*;

public class CollisionDemo {
    // These strings all have hashCode() == 0 in Java
    static List<String> collidingStrings() {
        // "Aa" and "BB" have the same hashCode
        return List.of("Aa", "BB", "Ca", "DB");
    }

    public static void main(String[] args) {
        System.out.println("Aa".hashCode()); // 2112
        System.out.println("BB".hashCode()); // 2112 — collision!

        Map<String, Integer> map = new HashMap<>();
        map.put("Aa", 1);
        map.put("BB", 2);
        System.out.println(map.get("Aa")); // 1 — correct, equals() differentiates
        System.out.println(map.get("BB")); // 2
    }
}
```

### Experiment 2: Break HashMap with bad hashCode

```java
class AlwaysZeroKey {
    String value;
    AlwaysZeroKey(String v) { this.value = v; }

    @Override public int hashCode() { return 0; }  // ALL go to bucket 0!
    @Override public boolean equals(Object o) {
        return o instanceof AlwaysZeroKey k && k.value.equals(this.value);
    }
}

Map<AlwaysZeroKey, String> map = new HashMap<>();
for (int i = 0; i < 100; i++) {
    map.put(new AlwaysZeroKey("key" + i), "val" + i);
}
// All 100 entries in bucket 0 — O(log 100) after treeification
// Observe: with i < 8, it's a linked list. With i >= 8, it treeifies.
```

### Experiment 3: Stream laziness — prove it

```java
List<Integer> numbers = List.of(1, 2, 3, 4, 5);

Optional<Integer> result = numbers.stream()
    .filter(n -> {
        System.out.println("filter: " + n);
        return n > 2;
    })
    .map(n -> {
        System.out.println("map: " + n);
        return n * 10;
    })
    .findFirst();

System.out.println("Result: " + result.get());
```

Predict the exact output. Is `map` called for all filtered elements or just the first?

### Experiment 4: ConcurrentModificationException

```java
List<String> list = new ArrayList<>(List.of("a", "b", "c"));
for (String s : list) {
    if (s.equals("b")) list.remove(s); // throws ConcurrentModificationException
}
// Fix: use list.removeIf(s -> s.equals("b"));
```

---

## 3.13 — Mental Model

```
HashMap
    │
    ├── array of buckets (power-of-2 size)
    │     each bucket: linked list → red-black tree (if ≥8 nodes)
    │
    ├── put():  hash → spread → bucket index → equals check → insert/replace
    │
    ├── resize: triggered at size > capacity * 0.75
    │           O(n) rehash of all entries
    │
    └── NOT thread-safe: concurrent put() → data loss / infinite loop

Stream
    │
    ├── lazy pipeline: no work until terminal op
    │
    ├── one element travels full pipeline before next element starts
    │
    └── short-circuit ops (findFirst, anyMatch) stop early
```

---

## 3.14 — Important Rules

1. **HashMap bucket index = `hash & (capacity-1)`** — capacity is always power of 2 for this to work.
2. **Treeification at 8+ nodes** — protects against hash flooding attacks.
3. **Always override `hashCode` when overriding `equals`.**
4. **ConcurrentHashMap bans null keys/values** — null is ambiguous in concurrent context.
5. **Streams are lazy** — intermediate operations do nothing until a terminal op drives them.
6. **`findFirst()` short-circuits** — elements after the first match are never processed.
7. **Parallel streams use ForkJoinPool.commonPool()** — shared across the whole JVM.
8. **Lambdas use `invokedynamic`** — not anonymous classes, generated at runtime.
9. **Captured lambda variables must be effectively final** — because the lambda holds a copy.
10. **`Optional.get()` without `isPresent()` check is as bad as NPE.** Use `orElse()` or `map()`.

---

## 3.15 — Failure Modes

| Failure | Root Cause |
|---------|------------|
| `ConcurrentModificationException` | Modifying collection while iterating (fail-fast iterator detects modCount change) |
| Silent data loss in HashMap | Concurrent `put()` from multiple threads |
| Wrong bucket / infinite lookup | `hashCode()` and `equals()` contract violated |
| `NullPointerException` in TreeMap | Attempted to insert null key (can't be compared) |
| `NoSuchElementException` | `Optional.get()` on empty Optional |
| Memory pressure from over-allocation | Large HashMap pre-sized too big |
| Parallel stream thread starvation | Blocking IO inside parallel stream blocks commonPool |

---

## 3.16 — Interview Questions

1. **Walk me through what happens when you call `map.put("key", value)` in HashMap.**
2. **What is treeification? When does it happen? Why?**
3. **What happens during HashMap resize? What's the cost?**
4. **Why is HashMap not thread-safe? What exactly goes wrong?**
5. **How does ConcurrentHashMap achieve thread-safety in Java 8+?**
6. **Why does ConcurrentHashMap not allow null keys?**
7. **Why must `equals()` and `hashCode()` agree? What breaks if they don't?**
8. **What is the difference between `HashMap`, `LinkedHashMap`, and `TreeMap`?**
9. **Are streams eager or lazy? Prove it with an example.**
10. **What is a short-circuit operation in streams? Give two examples.**
11. **When should you NOT use parallel streams?**
12. **What is `invokedynamic`? How do lambdas use it?**
13. **Why must lambda-captured variables be effectively final?**
14. **What is wrong with `Optional.get()`?**

---

## 3.17 — Trade-offs

| Design | Benefit | Cost |
|--------|---------|------|
| HashMap over TreeMap | O(1) vs O(log n) | No ordering |
| ConcurrentHashMap | Thread-safe | Higher memory, no null, approx size() |
| Lazy streams | No work for unused elements, short-circuit | Harder to debug (stack traces point to pipeline) |
| Parallel streams | CPU parallelism | ForkJoinPool contention, ordering costs |
| Treeification | O(log n) worst case buckets | More memory per node (TreeNode > Node) |

---

## What's Next

You now understand:
- How HashMap works from `hashCode` → bucket → linked list/tree
- Why HashMap is not thread-safe and what ConcurrentHashMap does differently
- How streams are lazy and how short-circuit operations save work
- What lambdas compile to (`invokedynamic`, not anonymous classes)

**Chapter 4** is the highest-priority chapter in the whole course: **Threads + Concurrency**. We go deep into the Java Memory Model, race conditions, `synchronized`, `volatile`, CAS, and every synchronization primitive — because this is where most production failures live.

---

*Experiments to complete before moving on:*
- [ ] Prove "Aa".hashCode() == "BB".hashCode() → both in same bucket → equals() distinguishes them
- [ ] Build a `AlwaysZeroKey` HashMap and observe O(n) → O(log n) treeification
- [ ] Trace stream laziness output with `filter` + `map` + `findFirst`
- [ ] Trigger and fix `ConcurrentModificationException`
