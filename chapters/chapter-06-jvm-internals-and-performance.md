# Chapter 6 — JVM Internals + Performance

> **Goal:** Understand the JVM's memory management and execution engine deeply enough
> to diagnose OOM errors, GC pauses, memory leaks, JIT deoptimizations, and
> performance cliffs in production — using real tools: `jcmd`, `jmap`, `jstack`,
> JFR, and heap dumps.

---

## 6.1 — JVM Runtime Data Areas (The Full Map)

Every Java program runs inside these memory regions:

```
┌─────────────────────────────────────────────────────────────────────┐
│                          JVM Process Memory                         │
│                                                                     │
│  ┌──────────────────────────────────────────────────────────────┐   │
│  │                        HEAP                                  │   │
│  │  All objects live here. Garbage collected.                  │   │
│  │  Shared across all threads.                                 │   │
│  │                                                              │   │
│  │  ┌────────────────────┐  ┌──────────────────────────────┐   │   │
│  │  │   Young Generation  │  │      Old Generation          │   │   │
│  │  │                    │  │  (Tenured Space)              │   │   │
│  │  │  ┌──────┐ ┌──┐ ┌──┐│  │  Long-lived objects          │   │   │
│  │  │  │ Eden │ │S0│ │S1││  │  Large objects               │   │   │
│  │  │  └──────┘ └──┘ └──┘│  │                              │   │   │
│  │  └────────────────────┘  └──────────────────────────────┘   │   │
│  └──────────────────────────────────────────────────────────────┘   │
│                                                                     │
│  ┌──────────────────────┐                                          │
│  │      METASPACE        │  Class metadata, method bytecode,       │
│  │  (off-heap, native)  │  constant pools, JIT compiled code       │
│  └──────────────────────┘                                          │
│                                                                     │
│  Per-Thread (each thread owns):                                    │
│  ┌──────────────┐  ┌───────────────┐  ┌──────────────────────┐   │
│  │  JVM Stack   │  │  PC Register  │  │  Native Method Stack │   │
│  │  (stack      │  │  (current     │  │  (for JNI calls)     │   │
│  │   frames)    │  │   instruction)│  │                      │   │
│  └──────────────┘  └───────────────┘  └──────────────────────┘   │
│                                                                     │
│  ┌──────────────────────────────────────────────────────────────┐   │
│  │           Code Cache (JIT compiled native code)              │   │
│  └──────────────────────────────────────────────────────────────┘   │
└─────────────────────────────────────────────────────────────────────┘
```

### Key JVM Flags for Memory

```bash
-Xms512m                  # Initial heap size
-Xmx2g                    # Maximum heap size
-Xss512k                  # Stack size per thread
-XX:MetaspaceSize=128m    # Initial Metaspace size
-XX:MaxMetaspaceSize=256m # Maximum Metaspace size
-XX:ReservedCodeCacheSize=256m # JIT code cache
```

---

## 6.2 — Object Allocation: Where Objects Are Born

### The Fast Path: TLAB

Creating objects is extremely fast — faster than `malloc()` in C.

Each thread has a **Thread-Local Allocation Buffer (TLAB)**: a private chunk of Eden space.

```
Thread 1's TLAB (chunk of Eden):
┌──────────────────────────────────────────────────────┐
│ [obj1][obj2][obj3][────────── free space ──────────] │
│                   ▲                                  │
│                   next allocation pointer            │
└──────────────────────────────────────────────────────┘

new Object()
  → bump the pointer forward by sizeof(Object)
  → return old pointer
  → NO synchronization needed (thread-local!)
  → ~few nanoseconds
```

When the TLAB fills:
1. JVM requests a new TLAB from Eden
2. If Eden is full → trigger **Minor GC** (Young Generation collection)

### Large Object Allocation

Objects larger than ~512KB (configurable via `-XX:PretenureSizeThreshold`) bypass Young Generation and allocate directly in **Old Generation** (or in G1's **humongous regions**).

---

## 6.3 — Garbage Collection: The Fundamentals

### What GC Does

The GC finds all objects that are **unreachable** from any **GC root** and reclaims their memory.

### GC Roots

A GC root is anything that is always considered live:

```
GC Roots:
  ├── All local variables on all thread stacks
  ├── All static variables (class.field)
  ├── Active JNI references
  ├── Synchronization monitors (locked objects)
  └── JVM internal references (class loader objects, etc.)
```

### Reachability

```
GC Root → Object A → Object B → Object C  ← all reachable
GC Root → Object D                         ← reachable

Object E → Object F                        ← both unreachable (no path from root)
                                             → candidates for collection
```

### The Two GC Strategies

**Mark-and-Sweep:**
```
Phase 1 MARK: traverse from roots, mark all reachable objects
Phase 2 SWEEP: scan heap, reclaim all unmarked objects
Problem: heap becomes fragmented (holes between live objects)
```

**Mark-Compact:**
```
Phase 1 MARK: traverse, mark reachable
Phase 2 COMPACT: slide live objects to one end of heap
Phase 3 UPDATE: fix all references to moved objects
Benefit: no fragmentation, fast allocation (just bump pointer)
Cost: more expensive than sweep
```

**Copying:**
```
Two spaces: From-space, To-space
Phase 1 COPY: copy live objects from From to To (compacted automatically)
Phase 2 SWAP: To-space becomes new From-space
Benefit: fast allocation, automatic compaction
Cost: only 50% of space usable at once
```

---

## 6.4 — Generational Hypothesis

The foundation of all modern GC design:

> **Most objects die young.**

```
Object lifetime distribution in typical Java apps:

Number
of objects
    │
    │████
    │████████
    │████████████
    │████████████████
    └────────────────────────────────► Age
      0   1   2   3   4   5   6+

Most objects created in one request are dead by the time
the response is sent. Only a few survive to be "old".
```

This justifies splitting the heap into generations and collecting the young generation far more frequently (where most garbage is).

---

## 6.5 — Young Generation GC (Minor GC)

### The Structure

```
Young Generation (typically 1/3 of heap):
┌────────────────────────────────────────────────────┐
│   Eden (80%)   │  Survivor 0 (10%)  │  S1 (10%)   │
│                │                    │             │
│  New objects   │   Survived 1+ GC   │  Survivors  │
│  allocated     │   (from/to space)  │  (to space) │
└────────────────────────────────────────────────────┘
```

### Minor GC Lifecycle

```
Eden fills up → Minor GC triggered

Step 1: STOP THE WORLD
  All application threads pause

Step 2: MARK from GC roots
  Traverse all references from roots
  Also scan Old Gen → Young Gen references (card table)

Step 3: COPY survivors
  Live objects in Eden → copy to Survivor "To" space
  Live objects in Survivor "From" → copy to "To" space
  Increment age counter on each copied object

Step 4: PROMOTE
  Objects with age >= tenuring threshold (default 15)
  → copied to Old Generation

Step 5: SWAP survivors
  "To" space becomes new "From", old "From" is now empty

Step 6: RESUME threads
  Eden is now empty (all garbage reclaimed)
```

```
Before Minor GC:         After Minor GC:
Eden: [A][B][C][D][E]    Eden: [empty]
S0:   [X]age=2           S0:   [empty]     (was "From")
S1:   [empty]            S1:   [C]age=1    (was "To")
                               [X]age=3
Old:  [...]              Old:  [...][Y]age=15→promoted
```

### Why Minor GC is Fast

- **Only young gen is scanned** — typically small (hundreds of MB)
- **Copying collection** — only live objects touched, dead objects just abandoned
- **Card table** — tracks Old→Young references so full heap scan not needed
- Typical Minor GC: **1–10ms** (sub-millisecond with modern GCs)

---

## 6.6 — Old Generation GC (Major/Full GC)

Old Generation fills up when:
- Too many objects are promoted (tenured)
- Too many large objects allocated directly
- Memory leak (objects never become unreachable)

Old Generation GC is expensive:
- More objects to scan
- Uses Mark-Compact instead of Copying
- **Stop-The-World pause can be hundreds of milliseconds to seconds**

### Full GC

```
Full GC = Young GC + Old GC + Metaspace GC

Everything stops. Everything is collected.
Typically triggered by:
  - System.gc() call (never do this in production)
  - Old Gen too full for promotion
  - Metaspace full
  - Explicit GC from monitoring tools
```

---

## 6.7 — The G1 Garbage Collector

G1 (Garbage First) is the default GC since Java 9.

### Region-Based Layout

G1 abandons the fixed Young/Old split. Instead:

```
G1 Heap = Array of equal-sized regions (1–32MB each)

┌──┬──┬──┬──┬──┬──┬──┬──┬──┬──┬──┬──┬──┬──┬──┬──┐
│E │E │E │E │S │O │O │E │H │H │O │E │S │O │E │E │
└──┴──┴──┴──┴──┴──┴──┴──┴──┴──┴──┴──┴──┴──┴──┴──┘

E = Eden region
S = Survivor region
O = Old region
H = Humongous region (for large objects spanning multiple regions)
```

Each region can be reassigned to any generation. This allows:
- **Concurrent marking** of Old regions while app runs
- **Incremental collection** — collect only the most garbage-dense regions per GC cycle
- **Predictable pause times** — GC can stop after collecting N regions to meet a pause target

### G1 Collection Types

```
Young Collection (every few hundred ms):
  - Collect all Eden and Survivor regions
  - STW, fast (similar to Minor GC)
  - Promote to Old regions

Mixed Collection (when Old heap > 45%):
  - Collect all Young + some Old regions
  - Old regions selected by GC efficiency (most garbage first)
  - Still STW but shorter than full Old Gen GC

Full GC (fallback):
  - Single-threaded, STW
  - Only if G1 can't keep up → avoid at all costs
```

### G1 Concurrent Marking

```
Phase 1 (STW): Initial Mark
  Mark roots directly. Piggybacked on Young GC.

Phase 2 (Concurrent): Concurrent Mark
  Traverse object graph concurrently with application.
  App continues running. GC and app run in parallel.
  Uses SATB (Snapshot-At-The-Beginning) algorithm.

Phase 3 (STW): Remark
  Short pause to finish marking any changes made during phase 2.

Phase 4 (STW): Cleanup
  Accounting, identify completely empty regions (reclaim immediately).

Phase 5 (Concurrent): Cleanup cont.
  Reset and return empty regions to free list.
```

### Key G1 JVM Flags

```bash
-XX:+UseG1GC                    # Enable G1 (default Java 9+)
-XX:MaxGCPauseMillis=200        # Target pause time (best effort)
-XX:G1HeapRegionSize=16m        # Region size (1–32MB, power of 2)
-XX:InitiatingHeapOccupancyPercent=45  # Trigger concurrent marking
-XX:G1NewSizePercent=5          # Min Young Gen % of heap
-XX:G1MaxNewSizePercent=60      # Max Young Gen % of heap
```

---

## 6.8 — ZGC and Shenandoah

### ZGC (Java 15+ stable)

Goal: **sub-millisecond GC pauses** regardless of heap size (terabytes).

Key techniques:
- **Colored pointers:** extra bits in 64-bit pointer encode GC metadata (no separate mark bitmap)
- **Load barriers:** every object read checks if pointer needs updating
- **Concurrent relocation:** objects are moved while application runs (using forwarding tables)
- **No generations** (until Java 21+ ZGC with generational mode)

```
ZGC pause times: < 1ms even for 1TB heaps
Trade-off: slightly higher CPU overhead (load barriers), slightly lower throughput
```

### Shenandoah

Similar to ZGC — concurrent compaction. Open-source contribution from Red Hat.

```
┌───────────────────────────────────────────────────┐
│ GC        │ Pause Target  │ Throughput │ Use When │
├───────────────────────────────────────────────────┤
│ Serial    │ Single-thread │ Low        │ Small heap, embedded │
│ Parallel  │ Throughput    │ High       │ Batch processing │
│ G1        │ ~200ms        │ Medium     │ Most server apps │
│ ZGC       │ <1ms          │ Medium-low │ Latency-critical │
│ Shenandoah│ <1ms          │ Medium-low │ Latency-critical │
└───────────────────────────────────────────────────┘
```

---

## 6.9 — GC Logging and Analysis

### Enable GC Logging (Java 9+)

```bash
java -Xlog:gc*:file=gc.log:time,uptime,level,tags \
     -Xlog:gc+heap=debug \
     -Xlog:safepoint \
     MyApp
```

### Reading a GC Log

```
[2.456s][info][gc] GC(42) Pause Young (Normal) (G1 Evacuation Pause) 512M->128M(2048M) 12.345ms

[2.456s]        — timestamp since JVM start
GC(42)          — GC event number
Pause Young     — type: Young collection
(Normal)        — reason: normal (heap pressure)
512M->128M      — heap before → after
(2048M)         — total heap size
12.345ms        — pause duration
```

### Warning Signs

```
Frequent Full GC:
  [gc] GC(N) Pause Full (System.gc())   ← someone called System.gc()
  [gc] GC(N) Pause Full (Ergonomics)    ← G1 couldn't keep up

Long pause times:
  Pause Young ... 500ms                  ← very high, check heap sizing
  Pause Full  ... 5000ms                 ← severe — likely memory leak

Allocation failure:
  [gc] GC(N) Pause Young (Allocation Failure)  ← allocation faster than GC
```

---

## 6.10 — Memory Leaks in Java

A memory leak in Java = objects that are **reachable** (not garbage) but **no longer needed** by the application. GC cannot collect them.

### Common Causes

#### 1. Static collections accumulating data

```java
class Registry {
    // This list is never cleared:
    private static final List<Listener> listeners = new ArrayList<>();

    public static void register(Listener l) {
        listeners.add(l);  // grows forever
    }
}
```

#### 2. ThreadLocal not removed in thread pool

```java
// Each request sets a ThreadLocal value:
threadLocal.set(requestContext);
// process request
// BUT: no threadLocal.remove() in finally
// → thread returns to pool with old context
// → context object (and everything it references) never GC'd
// → leak grows with each request
```

#### 3. Unclosed resources (pre-try-with-resources)

```java
Connection conn = dataSource.getConnection();
PreparedStatement ps = conn.prepareStatement(sql);
ResultSet rs = ps.executeQuery();
// Exception thrown here — conn/ps/rs never closed
// → DB connection held, objects retained
```

#### 4. Inner class holding outer class reference

```java
class OuterService {
    byte[] largeBuffer = new byte[10_000_000]; // 10MB

    class InnerTask implements Runnable {
        // Holds implicit reference to OuterService.this
        public void run() { ... }
    }
}

// InnerTask submitted to long-lived thread pool →
// OuterService (and its 10MB buffer) kept alive indefinitely
```

#### 5. Caches without eviction

```java
Map<String, byte[]> cache = new HashMap<>();
// Items added, never removed
// If keys are based on user input → unbounded growth
```

#### 6. Overriding `equals`/`hashCode` inconsistently

```java
Set<MyObject> set = new HashSet<>();
MyObject o = new MyObject("key");
set.add(o);

o.setKey("differentKey"); // mutate after adding!
set.remove(o); // uses new hashCode → wrong bucket → object never removed
// set grows forever even with "remove" calls
```

### WeakReference, SoftReference, PhantomReference

```java
// Strong reference (normal):
Object obj = new Object();  // GC will NOT collect while obj is reachable

// Weak reference:
WeakReference<Object> weak = new WeakReference<>(obj);
obj = null;  // only a weak reference remains
// GC may collect it at next collection cycle
weak.get();  // returns null after GC

// Soft reference:
SoftReference<Object> soft = new SoftReference<>(obj);
obj = null;
// GC collects it ONLY when memory is running low
// Useful for memory-sensitive caches

// PhantomReference:
// Enqueued in ReferenceQueue AFTER object is finalized
// Used for cleanup actions (better than finalize())
```

`WeakHashMap` uses weak keys — entries are automatically removed when their key has no strong reference. Useful for caches keyed on objects that may become unreachable.

---

## 6.11 — Heap Dumps

A heap dump is a snapshot of everything in the heap — every object, its size, and all references between objects.

### Capturing a Heap Dump

```bash
# Method 1: jmap (live process)
jmap -dump:format=b,file=heap.hprof <pid>

# Method 2: jcmd (preferred)
jcmd <pid> GC.heap_dump /path/to/heap.hprof

# Method 3: On OOM (automatic)
java -XX:+HeapDumpOnOutOfMemoryError \
     -XX:HeapDumpPath=/logs/heap.hprof \
     MyApp

# Method 4: VisualVM (GUI)
# Attach to process → Heap Dump button
```

### Analyzing with Eclipse MAT (Memory Analyzer Tool)

Key views:

```
Dominator Tree:
  Shows which objects "retain" the most memory.
  Object A dominates Object B if every path to B goes through A.
  → Tells you what to fix to free the most memory.

Leak Suspects Report:
  MAT automatically finds classes that have unusually large
  retained heap — potential leak candidates.

Histogram:
  Shows count and total size of each class.
  Sudden spike in instances of one class → leak candidate.

Retained Heap vs Shallow Heap:
  Shallow heap: memory of the object itself (just its fields)
  Retained heap: memory of the object + everything it keeps alive
  → Fix the object with large retained heap
```

### Reading MAT Output

```
Problem Suspect 1:
  One instance of MyService occupies 512MB (85% of heap)
  Referencing:
    HashMap (400MB)
      └── 2,000,000 entries
          └── each: String key + byte[] value (200 bytes each)

  Root path to the leak:
    static field MyService.cache → HashMap → entries...

  Fix: Add eviction to the cache (LRU, TTL, or max size)
```

---

## 6.12 — Thread Dumps

A thread dump shows the state of every thread at a point in time — what it's doing, what lock it holds, what lock it's waiting for.

### Capturing a Thread Dump

```bash
# Method 1: jstack
jstack <pid> > threads.txt

# Method 2: jcmd
jcmd <pid> Thread.print > threads.txt

# Method 3: kill signal (Linux/macOS)
kill -3 <pid>  # prints to stdout/logs

# Method 4: VisualVM or JMC (GUI)
```

### Anatomy of a Thread Dump Entry

```
"http-nio-8080-exec-5" #42 daemon prio=5 os_prio=0 cpu=1250ms elapsed=3600s
   java.lang.Thread.State: WAITING (parking)
        at sun.misc.Unsafe.park(Native Method)
        - parking to wait for <0x00000007 80a2d3b0> (a java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject)
        at java.util.concurrent.locks.LockSupport.park(LockSupport.java:175)
        at java.util.concurrent.locks.AbstractQueuedSynchronizer$ConditionObject.await(...)
        at java.util.concurrent.LinkedBlockingQueue.take(...)
        at java.util.concurrent.ThreadPoolExecutor.getTask(...)
        at java.util.concurrent.ThreadPoolExecutor.runWorker(...)
        ...
```

**Reading this:**
- Thread name: `http-nio-8080-exec-5` — Tomcat worker thread
- State: `WAITING` — blocked on a queue
- At: `LinkedBlockingQueue.take()` — waiting for a task (this is normal for idle pool threads)

### Diagnosing From Thread Dumps

```
Pattern 1: Thread pool exhaustion
  All "http-nio-8080-exec-N" threads in BLOCKED state
  All waiting for the same lock / same DB call
  → Thread pool saturated

Pattern 2: Deadlock
  Thread A: "waiting to lock <0x123>" holds <0x456>
  Thread B: "waiting to lock <0x456>" holds <0x123>
  → Circular dependency → deadlock

Pattern 3: Slow operation
  Many threads all in the same stack frame
  e.g., all in "com.mysql.jdbc.ConnectionImpl.executeQuery"
  → DB is slow, threads piling up

Pattern 4: Healthy thread pool
  Most threads in "WAITING (parking)" at "LinkedBlockingQueue.take"
  → Normal idle behavior
```

---

## 6.13 — JIT Compilation In Depth

### The Tiered Compilation Pipeline

```
Bytecode
    │
    ▼ Method called first time
Tier 0: Interpreter
    │  (slow, but starts immediately)
    │
    │ invocation count > ~1000
    ▼
Tier 1-3: C1 Compiler (Client)
    │  Fast compilation, basic optimization
    │  Adds profiling instrumentation
    │  (-XX:+TieredCompilation tier 1-3)
    │
    │ invocation count > ~10000 (or OSR for loops)
    ▼
Tier 4: C2 Compiler (Server)
    │  Aggressive optimization based on profiling data
    │  Takes longer to compile
    │  Resulting code is much faster
    │
    ▼
Native machine code in Code Cache
    (runs directly on CPU, no interpretation)
```

### What C2 Optimizations Look Like

#### Inlining

```java
// Source:
int add(int a, int b) { return a + b; }
int result = add(x, y);

// After inlining (no method call overhead):
int result = x + y;
```

Inlining is the gateway to other optimizations. JIT inlines small, hot methods automatically (up to a threshold).

#### Escape Analysis

```java
// Source:
void process() {
    Point p = new Point(x, y);  // allocated on heap?
    return p.x + p.y;
}

// If JIT proves p doesn't "escape" this method:
// → Stack allocation instead of heap (no GC pressure)
// → Or scalar replacement (just use x and y directly, no object at all)
```

```
Object escapes when:
  - Returned from the method
  - Passed to another method that stores it
  - Stored in a static/instance field

Object does NOT escape when:
  - Only used locally within the method
  → JIT can allocate on stack or eliminate entirely
```

#### Loop Unrolling

```java
// Source:
for (int i = 0; i < 4; i++) arr[i] = 0;

// After unrolling (no loop overhead):
arr[0] = 0;
arr[1] = 0;
arr[2] = 0;
arr[3] = 0;
```

#### Dead Code Elimination

```java
if (false) { expensiveOperation(); } // eliminated entirely
```

#### Null Check Elimination

```java
// If JIT has profiling showing obj is never null, it removes the null check.
// If it IS null at runtime → deoptimize and go back to interpreter.
```

### On-Stack Replacement (OSR)

JIT doesn't wait for a method to return to replace interpreted code with compiled code. For hot loops, it performs **On-Stack Replacement**:

```
Interpreter executing a long loop...
    │
    │ loop iteration count crosses threshold
    ▼
JIT compiles the loop body
    │
    │ OSR: mid-execution, interpreter → compiled code
    ▼
Compiled code takes over from where interpreter left off
```

### Deoptimization

JIT makes **speculative optimizations** based on profiling. If assumptions break, it **deoptimizes** — throws away the compiled code and falls back to the interpreter.

```
C2 compiled foo() assuming argument is always String
    │
    │ Someone passes an Integer at runtime
    ▼
JIT: assumption violated → deoptimize foo()
    │
    ▼
Interpreter takes over
    │
    ▼
Reprofiling → C2 recompiles with broader assumption
```

Deoptimizations show up in `-XX:+PrintCompilation` output as `made not entrant` or `made zombie`.

### Code Cache

JIT compiled code lives in the **Code Cache** (off-heap, native memory).

```bash
-XX:ReservedCodeCacheSize=256m     # How much native memory for JIT code
-XX:+UseCodeCacheFlushing          # Allow flushing old code (enabled by default)
```

If Code Cache fills up, JIT stops compiling — app suddenly slows down (everything reverts to interpreted). Monitor with:

```bash
jcmd <pid> Compiler.codecache
```

---

## 6.14 — Java Flight Recorder (JFR)

JFR is a low-overhead profiling and diagnostics tool built into the JVM (free since Java 11). It records everything: GC events, thread states, CPU usage, lock contention, method profiling, I/O operations.

### Starting JFR

```bash
# Start on JVM launch:
java -XX:+FlightRecorder \
     -XX:StartFlightRecording=duration=60s,filename=recording.jfr \
     MyApp

# Start on running process:
jcmd <pid> JFR.start duration=60s filename=recording.jfr

# Stop and dump:
jcmd <pid> JFR.stop name=1
jcmd <pid> JFR.dump filename=recording.jfr
```

### Analyzing with JMC (Java Mission Control)

Open `recording.jfr` in JMC. Key views:

```
Method Profiling:
  Shows which methods consume the most CPU time.
  The "hot methods" JIT focuses on.
  → Find performance bottlenecks.

Garbage Collection:
  Timeline of all GC events.
  Pause durations, allocation rates, promotion rates.
  → Find if GC is causing latency spikes.

Lock Instances:
  Shows which locks are most contended.
  Which threads are blocked longest waiting for which locks.
  → Find synchronization bottlenecks.

Thread Activity:
  Per-thread timeline: running, sleeping, waiting, blocked.
  → Find threads that spend most time blocked.

Memory:
  Heap usage over time, allocation rate per class.
  → Find allocation hot spots (objects created most frequently).

I/O:
  File and socket read/write times.
  → Find slow I/O operations.
```

---

## 6.15 — `jcmd`: The Swiss Army Knife

`jcmd` is the preferred command-line tool for JVM diagnostics (replaces most of `jmap`/`jstack`/`jinfo`).

```bash
# List all JVM processes:
jcmd

# All available commands for a process:
jcmd <pid> help

# Thread dump:
jcmd <pid> Thread.print

# Heap dump:
jcmd <pid> GC.heap_dump /tmp/heap.hprof

# Heap statistics (no heap dump needed):
jcmd <pid> GC.heap_info

# Histogram of object instances:
jcmd <pid> GC.class_histogram | head -30

# GC run:
jcmd <pid> GC.run

# JVM flags in use:
jcmd <pid> VM.flags

# System properties:
jcmd <pid> VM.system_properties

# JVM version + classpath:
jcmd <pid> VM.version
jcmd <pid> VM.classpath

# JFR commands:
jcmd <pid> JFR.start
jcmd <pid> JFR.dump
jcmd <pid> JFR.stop

# Compiler stats:
jcmd <pid> Compiler.stats
jcmd <pid> Compiler.codecache
```

---

## 6.16 — GC Tuning Principles

### Principle 1: Measure Before Tuning

Never guess. Collect GC logs, JFR recordings, and heap histograms first.

### Principle 2: The GC Trilemma

```
          ┌─── Throughput ────┐
          │                   │
          │   Pick any two:   │
          │                   │
    Latency ───────────── Footprint

Throughput: Max fraction of time spent in application (not GC)
Latency:    Max GC pause duration
Footprint:  Amount of memory used

G1:         Latency + Throughput (at cost of more memory overhead)
Parallel:   Throughput + Footprint (at cost of longer pauses)
ZGC:        Latency + Footprint (at cost of slightly lower throughput)
```

### Principle 3: Young Gen Sizing

```
Too small Young Gen:
  → Frequent Minor GCs (many short pauses)
  → Objects promoted too early (fill Old Gen faster)

Too large Young Gen:
  → Fewer but longer Minor GCs
  → Less pressure on Old Gen

Rule: Young Gen should be large enough that most short-lived
objects die before promotion. Monitor "promotion rate".
```

### Principle 4: Don't Force Full GC

```java
// NEVER do this in production:
System.gc();  // Hints JVM to run Full GC — almost always wrong

// Disable explicit GC calls (e.g., from 3rd party code):
-XX:+DisableExplicitGC
```

### Common Tuning Flags

```bash
# G1 pause target (best effort):
-XX:MaxGCPauseMillis=200

# If you see lots of Full GC, increase heap:
-Xmx4g

# If Old Gen fills before concurrent marking can finish:
-XX:InitiatingHeapOccupancyPercent=35  # start marking earlier (default 45)

# If you see "to-space exhausted" in G1:
# → Either increase heap or decrease MaxGCPauseMillis
# (G1 couldn't evacuate fast enough)

# Large heap with low-latency requirement:
-XX:+UseZGC
```

---

## 6.17 — Object Finalization and Cleaners

### `finalize()` — Don't Use It

```java
@Override
protected void finalize() throws Throwable {
    // DO NOT USE THIS
    // Problems:
    // 1. No guaranteed timing — may never run
    // 2. Can resurrect objects (if you store 'this' somewhere)
    // 3. Causes finalizer threads, GC overhead
    // 4. Deprecated in Java 9, removed in Java 18
}
```

### `Cleaner` API (Java 9+)

```java
Cleaner cleaner = Cleaner.create();

class MyResource {
    private final Cleaner.Cleanable cleanable;

    MyResource() {
        cleanable = cleaner.register(this, () -> releaseNativeResource());
    }

    public void close() {
        cleanable.clean(); // explicit close
    }
}
// If close() is never called, Cleaner runs the action when MyResource is GC'd
// PhantomReference-based — safer than finalize()
```

---

## 6.18 — String Interning and the String Pool

### How String Interning Works

```java
String a = "hello";          // from string literal pool
String b = "hello";          // same object as a
String c = new String("hello");  // NEW object on heap

System.out.println(a == b);  // true  (same reference)
System.out.println(a == c);  // false (different objects)
System.out.println(a.equals(c)); // true (same content)

String d = c.intern();  // returns the pooled "hello"
System.out.println(a == d);  // true
```

### String Pool Location

- Pre-Java 7: **PermGen** (fixed size, caused `OutOfMemoryError: PermGen space`)
- Java 7+: **Heap** (garbage collected like normal objects)
- String literals are automatically interned
- `intern()` moves a runtime String to the pool

### String Deduplication (G1)

G1 can optionally deduplicate heap String objects (not pool — actual heap String instances with identical content):

```bash
-XX:+UseStringDeduplication  # G1 only
```

Reduces heap when many String objects contain the same content (e.g., repeated field names from JSON parsing).

---

## 6.19 — Metaspace and Class Loading

### What Lives in Metaspace

```
Metaspace (off-heap native memory):
  ├── Class metadata (fields, methods, bytecode)
  ├── Method tables (vtable, itable)
  ├── Constant pools
  ├── Annotations
  └── JIT compiled code (actually Code Cache, adjacent)
```

### Metaspace OOM

```
OutOfMemoryError: Metaspace

Caused by:
  1. Loading too many classes (frameworks, bytecode generation)
  2. ClassLoader leak (ClassLoader not GC'd, holds all its classes)
  3. -XX:MaxMetaspaceSize set too small
```

### ClassLoader Leak

```
ClassLoader CL1 loads classes A, B, C
    │
    │ CL1 becomes unreachable (e.g., web app undeployed)
    ▼
GC should collect CL1 → Metaspace freed

BUT: if any object loaded by CL1 is referenced from another classloader
     (e.g., static field in a shared class pointing to CL1's class)
     → CL1 is still reachable → all its classes kept in Metaspace forever
```

Classic in app servers (Tomcat): deploy/undeploy web app repeatedly → Metaspace grows → `OutOfMemoryError: Metaspace`.

---

## 6.20 — Safepoints

### What Is a Safepoint?

A **safepoint** is a point in program execution where the JVM can safely stop all threads (for GC, code deoptimization, etc.).

```
Thread executing bytecode:
──────────────────────────────────────────────────
  method call   method call   loop back edge
        ▲             ▲             ▲
        safepoint     safepoint     safepoint
```

At these points, the JVM can check if a safepoint has been requested. Between safepoints, the thread runs uninterrupted.

### Stop-The-World Mechanics

```
JVM requests safepoint (e.g., for GC):
    │
    ▼
Each thread: at next safepoint → suspends itself
    │
    │ (threads currently in native code are considered "at safepoint")
    ▼
All threads suspended
    │
    ▼
GC (or other VM operation) proceeds
    │
    ▼
JVM releases safepoint → all threads resume
```

### "Time-To-Safepoint" Latency

If a thread is in a long loop with no safepoint polls (tight JIT-compiled loop), it may take milliseconds to reach the next safepoint. This adds to GC pause time.

```bash
-XX:+PrintSafepointStatistics  # log safepoint events (Java 8)
-Xlog:safepoint                # Java 9+
```

---

## 6.21 — Allocation Rate and GC Pressure

### What Allocation Rate Is

The rate at which your application creates objects (MB/second).

High allocation rate → Eden fills frequently → frequent Minor GC → GC overhead.

### Measuring Allocation Rate

```bash
# GC log shows allocation before/after each GC:
[gc] GC(10) Pause Young 256M->64M(1024M) 8.123ms
[gc] GC(11) Pause Young 320M->64M(1024M) 7.456ms
# 320M - 64M = 256MB allocated between GC 10 and 11
# If time between GC events = 200ms: allocation rate = 256MB / 0.2s = 1.28 GB/s
```

### Reducing Allocation Rate

```
High-allocation pattern               Fix
──────────────────────────────────────────────────────
new StringBuilder in loop             Reuse or pre-size
String.format() in hot path           Pre-format or avoid
Boxing: int → Integer in collections  Use primitive arrays or IntStream
Large temporary arrays                Object pooling
Unnecessary object copies             Pass references, not copies
```

### Object Pooling

```java
// Bad: allocate on every call
byte[] buffer = new byte[8192];
// ... use ...
// → immediately garbage

// Better: pool and reuse
ArrayDeque<byte[]> pool = new ArrayDeque<>();

byte[] acquire() {
    byte[] b = pool.poll();
    return b != null ? b : new byte[8192];
}

void release(byte[] b) {
    Arrays.fill(b, (byte) 0);  // clear sensitive data
    pool.offer(b);
}
```

---

## 6.22 — JVM Startup and Warm-Up

### Why JVM Apps Are Slow to Start

```
JVM startup sequence:
  OS creates process                          ~5ms
  JVM native code initializes                ~50ms
  Bootstrap classloader loads core classes   ~100ms
  Application classloader loads your classes ~100–500ms
  Spring context initialization              ~500ms–5s
  First requests: interpreted                slow
  After 10,000+ invocations: JIT compiles    fast
```

Total "warm-up" time before peak performance: **30s–5 minutes** for large Spring apps.

### JVM Flags for Startup Optimization

```bash
# Pre-share class data (AppCDS):
java -XX:ArchiveClassesAtExit=app.jsa -jar app.jar  # first run: generate archive
java -XX:SharedArchiveFile=app.jsa -jar app.jar      # subsequent runs: load from archive
# Reduces startup time 20–50% by sharing class parsing across JVM instances

# Tier-only C1 compilation (faster startup, lower peak throughput):
-XX:TieredStopAtLevel=1

# AOT compilation (Ahead-of-Time, experimental):
# GraalVM native-image: compile entire app to native binary (no JVM needed at runtime)
# → ~10ms startup, ~50MB binary
# Trade-off: no JIT profiling/optimization, different behavior, harder to debug
```

---

## 6.23 — Experiments To Run

### Experiment 1: GC in action with verbose output

```bash
java -Xms64m -Xmx64m \
     -Xlog:gc*:stdout:time,uptime \
     -jar your-app.jar

# Or with a simple allocation loop:
java -Xms32m -Xmx32m -Xlog:gc*:stdout:time AllocDemo
```

```java
public class AllocDemo {
    public static void main(String[] args) throws Exception {
        List<byte[]> list = new ArrayList<>();
        for (int i = 0; i < 1000; i++) {
            list.add(new byte[1024 * 100]); // 100KB each
            if (i % 100 == 0) list.clear(); // clear to allow GC
            Thread.sleep(10);
        }
    }
}
```

Watch the GC log — Minor GCs and eventually Major/Full GC.

### Experiment 2: Create a memory leak

```java
public class LeakDemo {
    private static final Map<String, byte[]> cache = new HashMap<>();

    public static void main(String[] args) throws Exception {
        for (int i = 0; i < Integer.MAX_VALUE; i++) {
            cache.put("key" + i, new byte[1024]); // 1KB per entry, never evicted
            if (i % 10000 == 0)
                System.out.println("cache size: " + cache.size() +
                    " heap used: " + (Runtime.getRuntime().totalMemory() -
                                      Runtime.getRuntime().freeMemory()) / 1024 / 1024 + "MB");
        }
    }
}
```

Run with `-Xmx128m -XX:+HeapDumpOnOutOfMemoryError`. Analyze the heap dump.

### Experiment 3: Observe JIT compilation

```java
public class JitDemo {
    static int compute(int n) {
        int sum = 0;
        for (int i = 0; i < n; i++) sum += i;
        return sum;
    }

    public static void main(String[] args) {
        long start, elapsed;
        for (int i = 0; i < 20; i++) {
            start = System.nanoTime();
            for (int j = 0; j < 100_000; j++) compute(1000);
            elapsed = System.nanoTime() - start;
            System.out.printf("Iteration %d: %dms%n", i, elapsed / 1_000_000);
        }
    }
}
```

Run with `-XX:+PrintCompilation`. Watch JIT kick in and iterations get faster.

### Experiment 4: Heap histogram

```bash
jcmd <pid> GC.class_histogram | head -20
```

Output shows top memory consumers:
```
num     #instances         #bytes  class name
----------------------------------------------
   1:      1234567      198765432  [B          (byte arrays)
   2:       234567       37530720  java.lang.String
   3:        12345        9876543  com.example.MyLeakingClass
```

---

## 6.24 — Mental Model

```
Heap = Young Gen + Old Gen

Young Gen:
  Eden → (Minor GC) → Survivor → (age threshold) → Old Gen
  Fast, short pauses, frequent

Old Gen:
  Long-lived objects
  Slower GC, longer pauses, less frequent
  Memory leaks accumulate here

G1:
  Region-based, no fixed gen boundary
  Concurrent marking + incremental collection
  ~200ms pause target

ZGC:
  Colored pointers, concurrent relocation
  <1ms pauses regardless of heap size

JIT:
  Interpreter → C1 (fast compile) → C2 (optimized)
  Inlining + escape analysis + loop unrolling
  Deoptimizes if assumptions break

Memory leak:
  = reachable but unwanted objects
  = not GC'd even though logically "dead"
  = find with heap dump + MAT dominator tree
```

---

## 6.25 — Important Rules

1. **Most objects die young.** Design for short object lifetimes — minimizes GC pressure.
2. **A memory leak in Java is a reachability problem, not a language bug.** Find the unexpected root reference.
3. **Never call `System.gc()`** in production code.
4. **Enable `-XX:+HeapDumpOnOutOfMemoryError`** on every production JVM.
5. **GC log must be on in production.** The overhead is negligible; the diagnostic value is immense.
6. **Safepoint overhead is real.** Very tight JIT-compiled loops can delay GC pauses.
7. **`finalize()` is deprecated and unreliable.** Use `Cleaner` or `try-with-resources`.
8. **ThreadLocal in thread pools leaks Metaspace and Heap.** Always `remove()`.
9. **Code Cache exhaustion reverts JIT to interpreter.** Monitor and size accordingly.
10. **Escape analysis can eliminate heap allocations entirely.** Write short-lived, self-contained methods to help the JIT.
11. **G1 Full GC is a last resort.** If you see it repeatedly, the heap is undersized or there is a memory leak.
12. **Name your threads, use `-Xlog:gc*`, and enable JFR.** These cost almost nothing and save hours in production incidents.

---

## 6.26 — Failure Modes

| Failure | Symptom | Root Cause | Diagnosis | Fix |
|---------|---------|------------|-----------|-----|
| `OutOfMemoryError: Java heap space` | OOM crash | Heap too small or memory leak | Heap dump + MAT | Increase heap or fix leak |
| `OutOfMemoryError: Metaspace` | OOM crash | Too many classes or ClassLoader leak | `jcmd GC.class_histogram` | Fix ClassLoader leak or increase MaxMetaspace |
| `OutOfMemoryError: GC overhead limit exceeded` | OOM | GC spending >98% of time, recovering <2% heap | GC log | Increase heap, reduce allocation rate, fix leak |
| Frequent Full GC | Latency spikes every few minutes | Undersized heap, high promotion rate | GC log | Increase heap, tune Young Gen |
| Long GC pauses | Latency spikes visible to clients | Large heap, high live set | GC log, JFR | Switch to G1/ZGC, tune pause target |
| Memory leak (slow) | Heap grows over hours/days, eventual OOM | Reachable but unused objects | Heap dump at different times, compare histograms | Fix root reference |
| JIT deoptimization storm | App suddenly slows | Polymorphic call sites, speculation failure | `-XX:+PrintCompilation`, JFR | Profile and fix megamorphic calls |
| Code Cache full | App slows, no more JIT | Too many methods compiled | `jcmd Compiler.codecache` | Increase `ReservedCodeCacheSize` |

---

## 6.27 — Interview Questions

1. **What are the JVM runtime data areas? Which are shared across threads?**
2. **What is a GC root? Give five examples.**
3. **What is the generational hypothesis? Why does it matter for GC design?**
4. **Walk me through a Minor GC. What happens to Eden, S0, S1, and Old Gen?**
5. **What is the difference between shallow heap and retained heap?**
6. **What is the difference between a memory leak in Java vs C++?**
7. **What is a TLAB and why does it make object allocation so fast?**
8. **What is G1 GC? How is it different from the traditional young/old split?**
9. **What is ZGC? How does it achieve sub-millisecond pauses?**
10. **What is the JIT tiered compilation pipeline? What does C2 do that C1 doesn't?**
11. **What is escape analysis? What can the JIT do if an object doesn't escape?**
12. **What is JIT deoptimization? When does it happen?**
13. **What is a safepoint? Why does it matter for GC pause times?**
14. **What is a heap dump? How do you capture one? What tool do you use to analyze it?**
15. **How do you detect a memory leak in a Java application?**
16. **What is the dominator tree in MAT?**
17. **What are common causes of memory leaks in Java? Give three specific examples.**
18. **What is `WeakReference`? When would you use it?**
19. **What is the difference between `scheduleAtFixedRate` and `scheduleWithFixedDelay`?** (repeated from Ch5 — reinforcement)
20. **What is Java Flight Recorder? What can you diagnose with it?**
21. **What does `-XX:+HeapDumpOnOutOfMemoryError` do?**
22. **What is Metaspace? What was it called before Java 8? What causes Metaspace OOM?**
23. **Why should you never call `System.gc()` in production?**
24. **What is String interning? Where does the String pool live in Java 8+?**
25. **What is a ClassLoader leak? How does it manifest?**

---

## 6.28 — Trade-offs

| Choice | Benefit | Cost |
|--------|---------|------|
| Small heap | Less memory used | More frequent GC |
| Large heap | Less frequent GC | Longer Full GC pauses, more memory used |
| G1 GC | Low-latency + good throughput | More heap overhead, tuning complexity |
| ZGC | Sub-ms pauses | Slightly lower throughput, higher CPU overhead |
| Parallel GC | Maximum throughput | Long STW pauses |
| Object pooling | Reduced allocation rate | Pool management complexity, potential leaks |
| -Xms == -Xmx (fixed heap) | Avoids heap resize pauses | Holds all memory even when not needed |
| Escape analysis (enabled by default) | Stack allocation, no GC pressure | JIT compilation time |
| String deduplication (G1) | Reduces heap for string-heavy apps | GC overhead for scanning |

---

## What's Next

You now understand:
- Every JVM memory region and what lives in each
- The complete GC lifecycle: Eden → Survivor → Old Gen → collection
- G1 GC regions, concurrent marking, and mixed collections
- ZGC's colored pointers and concurrent relocation
- JIT tiered compilation, inlining, escape analysis, deoptimization
- How to capture and analyze heap dumps, thread dumps, and JFR recordings
- Every common memory leak pattern and how to diagnose it

**Chapter 7** — Networking + HTTP + Tomcat: we go all the way from raw TCP sockets up through HTTP/1.1, HTTP/2, TLS, Tomcat's accept loop, the Servlet API, and how Spring MVC's `DispatcherServlet` sits on top of it all.

---

*Experiments to complete before moving on:*
- [ ] Run the GC demo with `-Xlog:gc*` — read every line of the output
- [ ] Create the memory leak demo — watch heap grow, capture heap dump on OOM
- [ ] Observe JIT warm-up — first iterations slow, later iterations fast
- [ ] Run `jcmd <pid> GC.class_histogram` on any running JVM process
- [ ] Start JFR recording on your app, open in JMC, find the top allocating class
