# Chapter 4 — Threads + Concurrency

> **Goal:** Understand concurrency from first principles — OS threads, the Java Memory
> Model, every failure mode (race, visibility, ordering, deadlock), and every
> synchronization tool the JVM provides. This is the chapter most production bugs
> come from.

---

## 4.1 — What Is a Thread? (From the OS Up)

### The Problem Without Threads

Without threads, your program runs as a single sequence of instructions. If you block on I/O (database call, network read), the entire program freezes. You can't serve another request while waiting.

### OS-Level Reality

A **thread** is the OS's unit of CPU scheduling. Not the JVM's — the OS.

```
┌─────────────────────────────────────────────────────────────────┐
│                        OS Process (JVM)                         │
│                                                                 │
│  ┌───────────┐  ┌───────────┐  ┌───────────┐  ┌───────────┐   │
│  │  Thread 1 │  │  Thread 2 │  │  Thread 3 │  │  Thread 4 │   │
│  │           │  │           │  │           │  │           │   │
│  │ Stack     │  │ Stack     │  │ Stack     │  │ Stack     │   │
│  │ PC Reg    │  │ PC Reg    │  │ PC Reg    │  │ PC Reg    │   │
│  └───────────┘  └───────────┘  └───────────┘  └───────────┘   │
│                                                                 │
│  ┌─────────────────────────────────────────────────────────┐   │
│  │               SHARED HEAP (all threads share this)      │   │
│  └─────────────────────────────────────────────────────────┘   │
└─────────────────────────────────────────────────────────────────┘
```

Each thread owns:
- Its own **stack** (local variables, method call frames) — typically 512KB–1MB
- Its own **program counter** (what instruction to execute next)
- Its own **register state** (CPU registers saved/restored during context switch)

All threads in a process share:
- The **heap** (all objects)
- **Metaspace** (class metadata)
- Open file descriptors, network sockets

**This shared heap is the root cause of every concurrency bug.**

### Java Thread → OS Thread (1:1 mapping)

In modern Java (pre-virtual threads), every `new Thread()` creates a **real OS thread**:

```
new Thread(runnable).start()
    │
    ▼
JVM calls OS API:
  pthread_create() on Linux/macOS
  CreateThread()   on Windows
    │
    ▼
OS allocates:
  - Kernel thread control block
  - Thread stack (from OS memory)
  - Schedules on a CPU core
```

**This is expensive.** Creating a thread takes ~1ms and ~1MB of stack. This is why thread pools exist (Chapter 5).

### Context Switching

When the OS has 4 threads and 2 CPU cores:

```
CPU Core 0           CPU Core 1
──────────           ──────────
Thread 1 runs (10ms) Thread 2 runs (10ms)
    │ time slice ends      │
    ▼                      ▼
Thread 1 state saved  Thread 2 state saved
Thread 3 state loaded Thread 4 state loaded
Thread 3 runs (10ms)  Thread 4 runs (10ms)
    ...
```

During context switch, the OS saves the thread's registers and program counter, then restores another thread's. This takes ~1–10 microseconds — significant if it happens millions of times per second.

---

## 4.2 — Thread Lifecycle

```
           ┌──────────────────────────────────────────────────────┐
           │                   Thread States                      │
           │                                                      │
           │    new Thread()                                      │
           │         │                                            │
           │         ▼                                            │
           │      NEW                                             │
           │         │  .start()                                  │
           │         ▼                                            │
           │     RUNNABLE ◄──────────────────┐                   │
           │    /         \                  │                    │
           │  running   ready to run         │                    │
           │  on CPU    (waiting for CPU)    │                    │
           │      │                          │                    │
           │      │ lock unavailable         │                    │
           │      ▼                          │                    │
           │    BLOCKED ─────────────────────┘  lock acquired     │
           │      │                                               │
           │      │ Object.wait() / Thread.sleep()               │
           │      ▼           / LockSupport.park()               │
           │    WAITING ──────────────────────────────────────────┤
           │    TIMED_WAITING                                     │
           │      │  notify() / interrupt() / timeout            │
           │      └──────► RUNNABLE                              │
           │                                                      │
           │    run() returns / exception escapes                 │
           │         │                                            │
           │         ▼                                            │
           │     TERMINATED                                       │
           └──────────────────────────────────────────────────────┘
```

### Key State Transitions

| From | To | Trigger |
|------|----|---------|
| NEW | RUNNABLE | `.start()` |
| RUNNABLE | BLOCKED | Tries to enter `synchronized` block, lock held |
| BLOCKED | RUNNABLE | Lock released, thread acquires it |
| RUNNABLE | WAITING | `Object.wait()`, `Thread.join()`, `LockSupport.park()` |
| WAITING | RUNNABLE | `Object.notify()`, `Thread.interrupt()` |
| RUNNABLE | TIMED_WAITING | `Thread.sleep(ms)`, `Object.wait(ms)` |
| RUNNABLE | TERMINATED | `run()` returns or throws uncaught exception |

### `start()` vs `run()`

```java
Thread t = new Thread(() -> System.out.println(Thread.currentThread().getName()));

t.run();   // Runs on THIS thread — NOT a new thread. Just a method call.
t.start(); // Creates new OS thread, then calls run() on that new thread.
```

**This is a classic interview trap.**

### Daemon Threads

```java
Thread t = new Thread(runnable);
t.setDaemon(true);
t.start();
```

- Daemon threads are "background" threads.
- The JVM exits when all **non-daemon** threads finish — even if daemon threads are still running.
- GC threads, JIT compiler threads — all daemon.
- Your HTTP server threads — non-daemon. The JVM stays alive as long as they run.

---

## 4.3 — The Three Root Causes of Concurrency Bugs

Every concurrency bug comes from one or more of these three problems:

```
┌─────────────────────────────────────────────────────────────────┐
│                   THREE ROOT CAUSES                             │
│                                                                 │
│  1. ATOMICITY    An operation you think is one step is          │
│                  actually multiple steps, and threads can       │
│                  interleave between them.                       │
│                                                                 │
│  2. VISIBILITY   A thread writes a value, but another thread    │
│                  doesn't see the updated value (cached in       │
│                  CPU registers or L1/L2 cache).                 │
│                                                                 │
│  3. ORDERING     The CPU or JVM reorders instructions for       │
│                  optimization, breaking assumptions about       │
│                  which operations happen "before" others.       │
└─────────────────────────────────────────────────────────────────┘
```

---

## 4.4 — Atomicity: The Race Condition

### The Classic Example

```java
class Counter {
    int count = 0;

    void increment() {
        count++;  // Looks atomic. Is NOT.
    }
}
```

`count++` compiles to THREE bytecode instructions:

```
iload  count    ← read count from memory into CPU register
iconst_1        ← push 1
iadd            ← add them
istore count    ← write result back to memory
```

With two threads:

```
Thread 1                    Thread 2
────────                    ────────
iload  count  → reads 5
                            iload  count  → reads 5
iconst_1
iadd          → result: 6
istore count  → writes 6
                            iconst_1
                            iadd          → result: 6
                            istore count  → writes 6

Final count: 6  ← should be 7!  Data lost.
```

This is a **race condition**. The result depends on the exact interleaving of instructions between threads. Unpredictable. Non-deterministic. Happens rarely in testing, constantly in production under load.

### Experiment: Reproduce the Race

```java
public class RaceCondition {
    static int count = 0;

    public static void main(String[] args) throws InterruptedException {
        Thread t1 = new Thread(() -> {
            for (int i = 0; i < 100_000; i++) count++;
        });
        Thread t2 = new Thread(() -> {
            for (int i = 0; i < 100_000; i++) count++;
        });

        t1.start(); t2.start();
        t1.join();  t2.join();

        System.out.println(count); // Should be 200000. Rarely is.
    }
}
```

Run it 5 times. You'll get a different wrong answer each time.

---

## 4.5 — Visibility: The CPU Cache Problem

### Modern CPU Memory Hierarchy

```
CPU Core 0                        CPU Core 1
┌─────────────────────┐           ┌─────────────────────┐
│  Registers (~1ns)   │           │  Registers (~1ns)   │
│  L1 Cache  (~4ns)   │           │  L1 Cache  (~4ns)   │
│  L2 Cache  (~12ns)  │           │  L2 Cache  (~12ns)  │
└─────────────────────┘           └─────────────────────┘
         │                                  │
         └───────────┬──────────────────────┘
                     │
             L3 Cache (~40ns)
                     │
               Main RAM (~100ns)
```

A thread running on Core 0 writes `running = false` to its L1 cache. That write may not immediately propagate to main memory — or to Core 1's cache. Thread on Core 1 reads `running` from its own stale L1 cache and still sees `true`.

### The Visibility Bug

```java
class StopFlag {
    boolean running = true;

    void stop() {
        running = false;  // Written by Thread 1
    }

    void loop() {
        while (running) { }  // Read by Thread 2 — may NEVER see false!
        System.out.println("Stopped");
    }
}
```

Thread 2's loop may spin **forever** because its CPU cache never sees the update from Thread 1. This is not a bug in your logic — it's a hardware/memory model problem.

---

## 4.6 — Ordering: Instruction Reordering

Both the JVM and the CPU can reorder instructions as long as the behavior appears correct **from the single-thread perspective**.

```java
// What you write:
x = 1;
ready = true;

// What the CPU/JVM might actually do:
ready = true;   // reordered!
x = 1;
```

From Thread 1's perspective, this doesn't matter — it sees `x=1` and `ready=true` either way. But Thread 2 reading `ready` might see `ready=true` before `x=1` is set.

### The Double-Checked Locking Bug (Classic)

```java
// BROKEN (pre-Java 5 / without volatile)
class Singleton {
    private static Singleton instance;

    public static Singleton getInstance() {
        if (instance == null) {          // Check 1
            synchronized (Singleton.class) {
                if (instance == null) {  // Check 2
                    instance = new Singleton();  // DANGER
                }
            }
        }
        return instance;
    }
}
```

`instance = new Singleton()` compiles to three steps:
1. Allocate memory
2. Initialize the object
3. Assign the reference to `instance`

The JVM can reorder steps 2 and 3:
1. Allocate memory
3. Assign reference to `instance`  ← another thread sees non-null but uninitialized!
2. Initialize the object

Thread 2 passes Check 1, sees a non-null `instance`, and uses a partially constructed object.

**Fix:** `private static volatile Singleton instance;`

---

## 4.7 — The Java Memory Model (JMM)

The JMM is the formal specification of what guarantees Java makes about memory visibility and ordering. It defines **happens-before** relationships.

### Happens-Before Rules

If action A **happens-before** action B, then all memory writes done by A (and everything A saw) are visible to B.

```
┌─────────────────────────────────────────────────────────────────┐
│                  HAPPENS-BEFORE RULES                           │
│                                                                 │
│  1. Program Order Rule                                          │
│     Within a single thread, each action happens-before         │
│     the next action in program order.                           │
│                                                                 │
│  2. Monitor Lock Rule                                           │
│     An unlock of a monitor happens-before every                 │
│     subsequent lock of that same monitor.                       │
│                                                                 │
│  3. Volatile Variable Rule                                      │
│     A write to a volatile field happens-before every            │
│     subsequent read of that field.                              │
│                                                                 │
│  4. Thread Start Rule                                           │
│     Thread.start() on a thread happens-before any action        │
│     in the started thread.                                      │
│                                                                 │
│  5. Thread Join Rule                                            │
│     All actions in a thread happen-before Thread.join()         │
│     returns in another thread.                                  │
│                                                                 │
│  6. Transitivity                                                │
│     If A hb B and B hb C, then A hb C.                        │
└─────────────────────────────────────────────────────────────────┘
```

**If there is no happens-before relationship between a write and a read, the read may see a stale value, a partial write, or any value.**

---

## 4.8 — `synchronized`: Intrinsic Locks and Monitors

### What `synchronized` Does

```java
synchronized (lockObject) {
    // critical section
}
```

This does THREE things:
1. **Mutual exclusion** — only one thread can hold the lock at a time (atomicity)
2. **Memory barrier on entry** — thread reads fresh values from main memory (visibility)
3. **Memory barrier on exit** — thread flushes all writes to main memory (visibility)

Together, these solve all three root causes: atomicity + visibility + ordering.

### The Object Monitor

Every Java object has a built-in **monitor** (also called intrinsic lock). It's embedded in the object header.

```
Object header (heap):
┌───────────────────────────────────────────────────────────┐
│  Mark Word (64-bit)                                       │
│  Contains one of:                                         │
│    - identity hashCode (when unlocked)                    │
│    - thread ID (when biased-locked)                       │
│    - pointer to monitor (when contended lock)             │
│  Klass pointer                                            │
└───────────────────────────────────────────────────────────┘
```

### Monitor Structure

```
Monitor (inflated):
┌──────────────────────────────────┐
│  Owner: Thread 1 (or null)       │
│  Entry Set: [Thread 2, Thread 3] │  ← waiting to acquire lock
│  Wait Set:  [Thread 4]           │  ← called Object.wait()
│  Recursion count: 1              │  ← re-entrant counter
└──────────────────────────────────┘
```

### Lock Escalation

JVM optimizes lock acquisition in three tiers:

```
Biased Lock
  │  No contention — JVM biases to one thread.
  │  Acquisition = just check thread ID. Extremely fast.
  │
  │  Another thread tries to acquire:
  ▼
Thin Lock (CAS-based spin lock)
  │  Low contention — spin for a few cycles hoping to acquire.
  │  No OS involvement.
  │
  │  Spin fails after threshold:
  ▼
Fat Lock (OS mutex)
  │  High contention — OS parks the thread.
  │  Thread goes to BLOCKED state.
  │  OS schedules it back when lock is released.
```

### Re-entrancy

```java
class Example {
    synchronized void methodA() {
        methodB(); // calling another synchronized method
    }

    synchronized void methodB() { ... }
}
```

Both `methodA` and `methodB` are synchronized on `this`. When Thread 1 is in `methodA`, it already holds the lock on `this`. Can it enter `methodB`?

**Yes.** Intrinsic locks are **re-entrant**. The lock tracks a count. Acquiring an already-held lock increments the count. Releasing decrements. The lock is only truly released when the count reaches 0.

Without re-entrancy, this common pattern would deadlock.

---

## 4.9 — `volatile`: The Visibility-Only Fix

```java
class StopFlag {
    volatile boolean running = true;

    void stop()   { running = false; }
    void loop()   { while (running) { } }
}
```

`volatile` provides:
- **Visibility guarantee:** every read sees the most recently written value — bypasses CPU caches
- **Ordering guarantee:** writes before a volatile write happen-before reads after a volatile read
- **NOT atomicity:** `volatile int count; count++` is still a race condition

```
volatile write:
  all pending writes flushed to main memory
  ← memory fence

volatile read:
  cache invalidated, value read from main memory
  ← memory fence
```

### When to Use `volatile` vs `synchronized`

| Use `volatile` when | Use `synchronized` when |
|--------------------|------------------------|
| One thread writes, others only read | Multiple threads write |
| Simple flags (`running`, `initialized`) | Compound check-then-act operations |
| Single-variable state | Multi-variable state that must be consistent |

```java
// Safe with volatile (only one writer):
volatile boolean initialized = false;
// Thread 1 writes, Thread 2 reads — fine

// NOT safe with volatile (two writers):
volatile int count = 0;
count++;  // still a race — read-modify-write is 3 operations
```

---

## 4.10 — CAS: Compare-And-Swap

The hardware foundation for lock-free programming.

### What CAS Does

```
CAS(memory_location, expected_value, new_value)
  If memory_location == expected_value:
    memory_location = new_value
    return true
  Else:
    return false
```

This is a **single atomic CPU instruction** (`CMPXCHG` on x86). The CPU guarantees nobody can see a partial CAS.

### CAS Loop (Optimistic Lock)

```java
// What AtomicInteger.incrementAndGet() does internally:
int current, next;
do {
    current = get();            // read current value
    next = current + 1;         // compute desired value
} while (!compareAndSet(current, next));
// "If the value is still what I read, update it. Otherwise retry."
```

```
Thread 1                    Thread 2
────────                    ────────
current = read(5)
                            current = read(5)
                            next = 6
                            CAS(5, 6) → SUCCESS → value=6
next = 6
CAS(5, 6) → FAIL (value is 6, not 5)
current = read(6)           ← retry
next = 7
CAS(6, 7) → SUCCESS → value=7

Result: 7 ✓  No data loss!
```

### The ABA Problem

```
Thread 1 reads value A.
Thread 2 changes A → B → A.
Thread 1's CAS(A, new) succeeds — but the intermediate B change is lost.
```

For simple counters: doesn't matter.
For pointers in data structures (like lock-free queues): can corrupt state.
Fix: `AtomicStampedReference` — adds a version stamp to detect ABA.

---

## 4.11 — Atomic Classes

All in `java.util.concurrent.atomic`:

```java
AtomicInteger counter = new AtomicInteger(0);
counter.incrementAndGet();          // atomic ++
counter.compareAndSet(5, 10);       // CAS
counter.getAndAdd(5);               // atomic +=5

AtomicLong    // same for long
AtomicBoolean // same for boolean
AtomicReference<T> // for object references
AtomicReferenceArray<T>
AtomicStampedReference<T> // for ABA prevention

LongAdder  // better than AtomicLong for high-contention counters
           // uses multiple cells, reduces CAS contention
```

### AtomicInteger vs LongAdder

```
AtomicInteger:
  All threads CAS on the same memory location
  Under high contention → many CAS retries → slow

  Thread 1 ──┐
  Thread 2 ──┤──► [counter] ← frequent CAS failures
  Thread 3 ──┘

LongAdder:
  Each thread has its own "cell"
  sum() adds all cells together

  Thread 1 → [cell 0: +1000]
  Thread 2 → [cell 1: +1000]  ← parallel, no contention
  Thread 3 → [cell 2: +1000]
  sum() → 3000
```

**Use `LongAdder` for pure increment/decrement under high contention.**
**Use `AtomicInteger` when you need CAS operations or exact reads between increments.**

---

## 4.12 — `ReentrantLock`: Explicit Locking

```java
import java.util.concurrent.locks.*;

ReentrantLock lock = new ReentrantLock();

lock.lock();
try {
    // critical section
} finally {
    lock.unlock();  // MUST be in finally to avoid lock leak
}
```

### What `ReentrantLock` Adds Over `synchronized`

```
┌───────────────────────────────────────────────────────────────┐
│  Feature                  synchronized   ReentrantLock        │
├───────────────────────────────────────────────────────────────┤
│  Re-entrant               ✓              ✓                    │
│  Auto-release on exit     ✓              ✗ (must call unlock) │
│  Try-lock (non-blocking)  ✗              ✓ tryLock()          │
│  Timed lock               ✗              ✓ tryLock(time,unit) │
│  Interruptible lock wait  ✗              ✓ lockInterruptibly() │
│  Fairness mode            ✗              ✓ new RLock(true)    │
│  Multiple conditions      ✗              ✓ newCondition()     │
│  Lock monitoring          ✗              ✓ getQueueLength()   │
└───────────────────────────────────────────────────────────────┘
```

### Fairness

```java
ReentrantLock fairLock = new ReentrantLock(true); // fair mode
```

Fair mode: threads acquire the lock in the order they requested it (FIFO queue).
Non-fair mode: any waiting thread can "barge" ahead — faster throughput, possible starvation.

### Condition Variables

```java
ReentrantLock lock = new ReentrantLock();
Condition notEmpty = lock.newCondition();
Condition notFull  = lock.newCondition();

// Producer:
lock.lock();
try {
    while (buffer.isFull()) notFull.await();  // releases lock, waits
    buffer.add(item);
    notEmpty.signal();  // wake up one consumer
} finally { lock.unlock(); }

// Consumer:
lock.lock();
try {
    while (buffer.isEmpty()) notEmpty.await();
    T item = buffer.remove();
    notFull.signal();  // wake up one producer
} finally { lock.unlock(); }
```

With `synchronized`, you can only `wait()`/`notify()` on one condition per object. `ReentrantLock` lets you have multiple conditions — much cleaner for producer-consumer.

---

## 4.13 — ReadWriteLock and StampedLock

### ReadWriteLock

```java
ReadWriteLock rwLock = new ReentrantReadWriteLock();
Lock readLock  = rwLock.readLock();
Lock writeLock = rwLock.writeLock();
```

```
Multiple readers can hold the read lock simultaneously:
  Thread 1: readLock.lock()  ✓
  Thread 2: readLock.lock()  ✓
  Thread 3: readLock.lock()  ✓
  → All proceed concurrently

Writer blocks everyone:
  Thread 4: writeLock.lock()
  → Waits for ALL readers to finish
  → Once acquired, blocks all readers + other writers
```

**Use when:** reads are far more frequent than writes (e.g., in-memory cache, configuration).

### StampedLock (Java 8+)

More aggressive: **optimistic reads** — don't lock at all for reads, just validate afterward.

```java
StampedLock lock = new StampedLock();

// Optimistic read (no lock acquired):
long stamp = lock.tryOptimisticRead();
double currentX = x;
double currentY = y;
if (!lock.validate(stamp)) {
    // A write happened — fall back to real read lock
    stamp = lock.readLock();
    try {
        currentX = x;
        currentY = y;
    } finally {
        lock.unlockRead(stamp);
    }
}
```

Throughput: `StampedLock (optimistic) > ReentrantReadWriteLock > ReentrantLock > synchronized`
Complexity: same order, reversed. Use the simplest one that works.

---

## 4.14 — Synchronization Utilities

### CountDownLatch

"Wait until N things have happened."

```java
CountDownLatch latch = new CountDownLatch(3);

// 3 worker threads:
new Thread(() -> { doWork(); latch.countDown(); }).start();
new Thread(() -> { doWork(); latch.countDown(); }).start();
new Thread(() -> { doWork(); latch.countDown(); }).start();

latch.await(); // main thread blocks here until count reaches 0
System.out.println("All workers done");
```

```
latch = 3
  ├── Thread 1 finishes → latch = 2
  ├── Thread 2 finishes → latch = 1
  └── Thread 3 finishes → latch = 0 → main thread unblocks
```

**One-time use.** Cannot be reset. Use for startup gates or parallel task completion.

### CyclicBarrier

"Wait until ALL threads reach this point, then all proceed together."

```java
CyclicBarrier barrier = new CyclicBarrier(3, () -> System.out.println("All at barrier!"));

// Each of 3 threads:
doPhase1Work();
barrier.await(); // waits for all 3 to reach here
doPhase2Work();
barrier.await(); // reusable! waits again
```

```
Thread 1: ────────────●───────────────●────
Thread 2: ──────●─────●───────●───────●────
Thread 3: ●─────────────●─────────────●────
                        ▲             ▲
                   all 3 here    all 3 here
                   → proceed     → proceed
```

**Reusable (cyclic).** Use for iterative parallel algorithms where all workers must sync at each step.

### Semaphore

Controls access to N permits (not just 1 like a mutex).

```java
Semaphore semaphore = new Semaphore(3); // 3 permits

// Each thread:
semaphore.acquire(); // blocks if 0 permits available
try {
    // use shared resource (e.g., database connection)
} finally {
    semaphore.release(); // return the permit
}
```

```
Semaphore(3):  [●][●][●]  ← 3 permits available

Thread 1 acquire → [●][●][ ]
Thread 2 acquire → [●][ ][ ]
Thread 3 acquire → [ ][ ][ ]
Thread 4 acquire → BLOCKS (0 permits)

Thread 1 release → [●][ ][ ] → Thread 4 unblocks
```

Use for: connection pools, rate limiting, bounded resource access.

### Phaser (Java 7+)

Dynamic number of parties, multiple phases. Combines CountDownLatch + CyclicBarrier with ability to add/remove participants.

```java
Phaser phaser = new Phaser(3);

// Each thread:
doWork();
phaser.arriveAndAwaitAdvance(); // like CyclicBarrier.await()

doMoreWork();
phaser.arriveAndDeregister();   // remove self from future phases
```

---

## 4.15 — `Object.wait()` / `notify()` / `notifyAll()`

Low-level condition waiting built into every object. You've probably seen this in legacy code.

```java
synchronized (sharedObject) {
    while (!condition) {        // ALWAYS use while, not if!
        sharedObject.wait();    // releases lock, suspends thread
    }
    // condition is now true, proceed
}

// Another thread:
synchronized (sharedObject) {
    condition = true;
    sharedObject.notifyAll();   // wake up all waiting threads
}
```

### Why `while` and Not `if`?

```
Thread wakes up from wait()
    │
    │ "Spurious wakeup" (OS can wake threads for no reason)
    │  OR another thread grabbed the lock and changed condition back
    │
    ▼
Check condition again with while loop
    │
    ├── still false → wait() again
    └── true → proceed
```

**Spurious wakeups are real.** The JVM spec explicitly allows a thread to wake from `wait()` for no reason. Always re-check the condition.

### `notify()` vs `notifyAll()`

```
notify()    → wakes ONE random thread from the wait set
notifyAll() → wakes ALL threads from the wait set
```

Using `notify()` when multiple threads wait on different conditions can wake the wrong thread, which immediately goes back to sleep — **missed signal**. Use `notifyAll()` unless you're certain all waiters are equivalent.

---

## 4.16 — Thread Interruption

```java
Thread t = new Thread(() -> {
    while (!Thread.currentThread().isInterrupted()) {
        doWork();
    }
});
t.start();

// From another thread:
t.interrupt(); // sets the interrupt flag
```

### How Interruption Works

```
t.interrupt() sets the interrupt flag on thread t.

If t is:
  - Running:   flag is set, t must check isInterrupted() manually
  - Blocked in Object.wait() / Thread.sleep() / lock.lockInterruptibly():
               InterruptedException is thrown, flag is CLEARED
```

**Interruption is cooperative, not forceful.** You can't kill a thread from outside — you signal it, and it must check and respond.

### Never Swallow InterruptedException

```java
// WRONG:
try {
    Thread.sleep(1000);
} catch (InterruptedException e) {
    // silently ignore — lost interrupt signal forever
}

// CORRECT (option 1 — re-interrupt):
try {
    Thread.sleep(1000);
} catch (InterruptedException e) {
    Thread.currentThread().interrupt(); // restore flag
    // handle or propagate
}

// CORRECT (option 2 — propagate):
void doSomething() throws InterruptedException {
    Thread.sleep(1000);
}
```

---

## 4.17 — Thread Join and Sleep

### `join()`

```java
Thread t = new Thread(() -> heavyComputation());
t.start();

// ... do other work ...

t.join(); // current thread blocks until t finishes
System.out.println("t is done");
```

`join()` establishes a happens-before: everything t did is visible after `join()` returns.

### `sleep()`

```java
Thread.sleep(1000); // current thread suspends for ~1000ms
```

- Does NOT release any locks the thread holds.
- Can be interrupted → throws `InterruptedException`.
- `sleep(0)` is a yield hint to the scheduler.

### `yield()`

```java
Thread.yield(); // hint to scheduler: "I'm willing to give up CPU"
```

No guarantees. Scheduler may ignore it. Rarely used in production code.

---

## 4.18 — Deadlock

A deadlock occurs when two or more threads each hold a lock and wait for a lock held by the other.

### The Classic Deadlock

```java
Object lockA = new Object();
Object lockB = new Object();

Thread t1 = new Thread(() -> {
    synchronized (lockA) {
        System.out.println("T1: got A, waiting for B");
        synchronized (lockB) { System.out.println("T1: got B"); }
    }
});

Thread t2 = new Thread(() -> {
    synchronized (lockB) {
        System.out.println("T2: got B, waiting for A");
        synchronized (lockA) { System.out.println("T2: got A"); }
    }
});

t1.start(); t2.start();
// May deadlock: T1 holds A waiting for B, T2 holds B waiting for A
```

```
Thread 1          Thread 2
────────          ────────
lock(A) ✓
                  lock(B) ✓
lock(B) → BLOCKED (B held by T2)
                  lock(A) → BLOCKED (A held by T1)

Both blocked forever → DEADLOCK
```

### Deadlock Detection

```bash
# Take a thread dump while the program is running:
kill -3 <pid>           # on Linux/macOS
jcmd <pid> Thread.print # using jcmd
jstack <pid>            # using jstack
```

A deadlock shows up as:
```
Found one Java-level deadlock:
=============================
"Thread-1":
  waiting to lock monitor 0x... (object 0x..., a java.lang.Object),
  which is held by "Thread-0"
"Thread-0":
  waiting to lock monitor 0x... (object 0x..., a java.lang.Object),
  which is held by "Thread-1"
```

### Deadlock Prevention

```
Rule 1: Lock Ordering
  Always acquire locks in a consistent global order.
  If all threads lock A before B, deadlock is impossible.

Rule 2: Lock Timeout
  Use tryLock(time, unit) — if you can't get the lock in time, back off.

Rule 3: Lock-Free Algorithms
  Use CAS-based data structures (no locks to deadlock on).

Rule 4: Single Lock
  Restructure to need only one lock at a time.
```

---

## 4.19 — Livelock, Starvation, Contention

### Livelock

Threads are not blocked, but they keep responding to each other's actions and make no progress.

```
Thread 1: "You go first"  →  Thread 2: "No, you go first"
Thread 1: "You go first"  →  Thread 2: "No, you go first"
... forever
```

Example: Two threads both back off when they detect conflict, then retry at the same time, conflict again, back off again.

Fix: Add **randomized backoff** — sleep a random duration before retry.

### Starvation

A thread is perpetually denied CPU time or lock access.

```
High-priority threads continuously acquire lock →
Low-priority thread waits forever

OR

Fair lock not used → some threads always "barge" ahead of others
```

Fix: Use fair locks (`new ReentrantLock(true)`), or ensure bounded wait times.

### Lock Contention

Many threads competing for the same lock — they serialize rather than run in parallel.

```
Thread 1 → lock → critical section → unlock
Thread 2 →   ↑ waiting...
Thread 3 →   ↑ waiting...
Thread 4 →   ↑ waiting...

Throughput degrades to single-threaded!
```

Fixes:
- Reduce lock scope (hold for shortest possible time)
- Use lock striping (like ConcurrentHashMap)
- Use CAS instead of locks
- Partition data so threads work on different pieces

---

## 4.20 — ThreadLocal

```java
ThreadLocal<SimpleDateFormat> formatter =
    ThreadLocal.withInitial(() -> new SimpleDateFormat("yyyy-MM-dd"));

// Each thread gets its OWN SimpleDateFormat instance:
String result = formatter.get().format(new Date());
```

```
Thread 1 → formatter.get() → Thread1's own SimpleDateFormat instance
Thread 2 → formatter.get() → Thread2's own SimpleDateFormat instance
Thread 3 → formatter.get() → Thread3's own SimpleDateFormat instance
```

**Use for:** Per-thread context — request ID, user identity, database connection, date formatters (which are not thread-safe).

### Memory Leak Warning

```
Thread → ThreadLocalMap → Entry(WeakRef(ThreadLocal), value)
```

If you use `ThreadLocal` in a thread pool (threads are reused), old values persist across requests. **Always call `threadLocal.remove()` when done**, especially in servlet containers.

---

## 4.21 — The `happens-before` Cheat Sheet

```
Write W happens-before Read R if ANY of these are true:

W and R are in the same thread (program order)

W is an unlock of monitor M, R is a subsequent lock of M

W is a write to volatile V, R is a subsequent read of V

W is in thread A before A.start(), R is anywhere in thread A

W is anywhere in thread B, R is after B.join() returns

(Transitivity applies)
```

If no happens-before between W and R → the read can see any value — including stale, partial, or even a never-written value (from JVM perspective).

---

## 4.22 — Immutability as a Concurrency Strategy

The safest concurrency strategy: **don't share mutable state**.

```java
// Mutable — needs synchronization:
class MutablePoint {
    int x, y;
}

// Immutable — no synchronization needed:
final class ImmutablePoint {
    final int x, y;
    ImmutablePoint(int x, int y) { this.x = x; this.y = y; }
}
```

Immutable objects can be shared freely between threads:
- `String`, `Integer`, `Long`, `LocalDate`, `BigDecimal` — all immutable, all safe
- Records with primitive/immutable fields — immutable, safe

**The best lock is no lock at all.**

---

## 4.23 — Putting It Together: Diagnosing a Production Concurrency Bug

### Scenario

Your Spring service has a counter that tracks active requests. Under high load, it sometimes shows negative values.

```java
@Service
class RequestTracker {
    int activeRequests = 0;  // Bug here

    void requestStarted() { activeRequests++; }
    void requestFinished() { activeRequests--; }
    int getActive() { return activeRequests; }
}
```

### Diagnosis Process

```
Step 1: Observe the symptom
  Negative active request count under load

Step 2: Form a hypothesis
  Race condition on activeRequests++/--

Step 3: Prove it
  Add logging: requestStarted() called 1000 times
  requestFinished() called 1000 times
  Final count: -47  ← confirms race

Step 4: Find the root cause
  activeRequests++ compiles to read-modify-write (3 ops)
  Two threads can interleave → lost updates

Step 5: Fix options
  Option A: synchronized method → correct, highest contention
  Option B: AtomicInteger → correct, CAS-based, better throughput
  Option C: LongAdder → best for pure counting under heavy contention
```

### Fix

```java
@Service
class RequestTracker {
    AtomicInteger activeRequests = new AtomicInteger(0);

    void requestStarted()  { activeRequests.incrementAndGet(); }
    void requestFinished() { activeRequests.decrementAndGet(); }
    int  getActive()       { return activeRequests.get(); }
}
```

---

## 4.24 — Experiments To Run

### Experiment 1: Reproduce a race condition

```java
public class RaceCondition {
    static int count = 0;
    public static void main(String[] args) throws InterruptedException {
        Runnable task = () -> { for (int i = 0; i < 100_000; i++) count++; };
        Thread t1 = new Thread(task);
        Thread t2 = new Thread(task);
        t1.start(); t2.start();
        t1.join(); t2.join();
        System.out.println("count = " + count + " (expected 200000)");
    }
}
```

Run 5 times — every run gives a different wrong answer.

### Experiment 2: Fix with AtomicInteger

Replace `static int count` with `static AtomicInteger count = new AtomicInteger(0)` and `count++` with `count.incrementAndGet()`. Re-run — always 200000.

### Experiment 3: Reproduce a visibility bug

```java
public class VisibilityBug {
    static boolean running = true; // not volatile!

    public static void main(String[] args) throws InterruptedException {
        Thread worker = new Thread(() -> {
            int count = 0;
            while (running) count++;
            System.out.println("Stopped after " + count);
        });
        worker.start();
        Thread.sleep(100);
        running = false; // may NEVER be seen by worker!
        System.out.println("Set running=false");
        worker.join(1000);
        if (worker.isAlive()) System.out.println("Worker still running! (visibility bug)");
    }
}
```

Add `volatile` to `running` — now it always stops.

### Experiment 4: Create and detect a deadlock

Run the classic deadlock example from 4.18. After it hangs, run:
```bash
jcmd <pid> Thread.print
```
Find the "Found one Java-level deadlock" section.

### Experiment 5: Demonstrate CAS retry

```java
AtomicInteger val = new AtomicInteger(0);
// Manually do what incrementAndGet does:
int current, next;
int attempts = 0;
do {
    current = val.get();
    next = current + 1;
    attempts++;
} while (!val.compareAndSet(current, next));
System.out.println("Took " + attempts + " CAS attempt(s)");
```

---

## 4.25 — Mental Model

```
Thread = independent sequence of execution
       = OS-level entity with its own stack + PC register
       = shares the heap with all other threads

Heap is shared → race conditions → need synchronization

Three problems:
  Atomicity → synchronized / AtomicXxx / CAS
  Visibility → volatile / synchronized / happens-before
  Ordering   → volatile / synchronized / happens-before

synchronized = mutual exclusion + memory barrier (solves all three)
volatile     = visibility + ordering (does NOT solve atomicity)
CAS          = atomic compare-and-swap (hardware instruction)

Lock escalation:
  Biased lock → Thin lock (spin) → Fat lock (OS park)

Deadlock = circular lock dependency
         = detect with thread dump
         = prevent with consistent lock ordering

JMM = formal model for which reads see which writes
    = defined by happens-before relationships
    = if no hb → reads can see stale values
```

---

## 4.26 — Important Rules

1. **`count++` is NOT atomic.** It is read-modify-write = 3 operations.
2. **`volatile` solves visibility and ordering, NOT atomicity.**
3. **`synchronized` solves all three: atomicity + visibility + ordering.**
4. **Always use `while` not `if` around `wait()`.** Spurious wakeups are real.
5. **Never swallow `InterruptedException`.** Re-interrupt the thread.
6. **Always acquire locks in a consistent global order** to prevent deadlocks.
7. **`synchronized` is re-entrant.** A thread can re-enter a block it already holds.
8. **`notify()` vs `notifyAll()`:** when in doubt, use `notifyAll()`.
9. **`ThreadLocal` in thread pools leaks.** Always call `remove()` when done.
10. **Immutable objects need no synchronization.** Default to immutability.
11. **`lock()` must always be paired with `unlock()` in a `finally` block.**
12. **`LongAdder` beats `AtomicLong` under high contention** for pure counters.

---

## 4.27 — Failure Modes

| Failure | Symptom | Root Cause |
|---------|---------|------------|
| Race condition | Non-deterministic wrong results | Non-atomic compound operations |
| Visibility bug | Thread loops forever or sees stale data | Missing `volatile` or sync |
| Deadlock | Application hangs completely | Circular lock dependency |
| Livelock | CPU high, no progress | Threads back off and retry simultaneously |
| Starvation | Some threads never execute | Unfair lock, priority inversion |
| Spurious wakeup handling | Thread proceeds with false condition | Used `if` instead of `while` on wait() |
| ThreadLocal leak | Old request data bleeds into new requests | Missing remove() in thread pool |
| ConcurrentModificationException | Exception during iteration | Modifying collection while iterating |
| Lock leak | Application eventually hangs | `unlock()` not in `finally` block |
| ABA problem | Silent data corruption in CAS loop | Reference changed A→B→A |

---

## 4.28 — Interview Questions

1. **What is a race condition? Write code that demonstrates one.**
2. **What are the three root causes of concurrency bugs?**
3. **What does `synchronized` actually do? What three problems does it solve?**
4. **What is the difference between `synchronized` and `volatile`?**
5. **Why is `count++` not atomic even though it looks like one operation?**
6. **What is the Java Memory Model? What is happens-before?**
7. **What is a memory barrier / memory fence?**
8. **How does CAS work? What is the ABA problem?**
9. **What is the difference between `AtomicInteger` and `LongAdder`? When do you use each?**
10. **What is a deadlock? How do you detect it in production? How do you prevent it?**
11. **What is the difference between deadlock, livelock, and starvation?**
12. **What is `ReentrantLock`? What does it add over `synchronized`?**
13. **When would you use `ReadWriteLock`? What are its trade-offs?**
14. **What is a `CountDownLatch`? How is it different from a `CyclicBarrier`?**
15. **What is `ThreadLocal`? What is the memory leak risk?**
16. **Why must `wait()` always be in a `while` loop?**
17. **What is the difference between `notify()` and `notifyAll()`?**
18. **Can a thread interrupt itself? What happens when a sleeping thread is interrupted?**
19. **What is lock escalation in the JVM? What is a biased lock?**
20. **Why is immutability a concurrency strategy? Give examples of immutable JDK classes.**

---

## 4.29 — Trade-offs

| Approach | Throughput | Correctness risk | Complexity |
|----------|------------|-----------------|------------|
| `synchronized` | Low (coarse) | Low | Low |
| `ReentrantLock` | Medium | Medium (must unlock) | Medium |
| `volatile` | High | High (only visibility) | Low |
| CAS / Atomic | High | Low | Medium |
| `LongAdder` | Very high | Low | Low |
| Lock-free data structures | Very high | Very high (subtle) | Very high |
| Immutability | Highest | None | Low |

---

## What's Next

You now understand:
- Every concurrency failure mode at the machine level
- The Java Memory Model and happens-before
- Every synchronization primitive from `synchronized` to `StampedLock`
- How CAS works under the hood
- How to detect and prevent deadlocks

**Chapter 5** builds directly on this: **Executors + Async Programming** — `ThreadPoolExecutor` internals, how Tomcat handles 10,000 requests, `CompletableFuture`, thread pool exhaustion, backpressure, and building your own thread pool.

---

*Experiments to complete before moving on:*
- [ ] Reproduce race condition — run 5 times, get 5 different wrong answers
- [ ] Fix with `AtomicInteger` — always correct
- [ ] Reproduce visibility bug — spin loop never stops without `volatile`
- [ ] Create a deadlock — detect it with `jstack` or `jcmd Thread.print`
- [ ] Try `jcmd <pid> Thread.print` on a healthy running app — understand thread states
