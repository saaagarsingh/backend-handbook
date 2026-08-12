# Chapter 5 — Executors + Async Programming

> **Goal:** Understand `ThreadPoolExecutor` from the inside out — how it manages
> worker threads, queues, and rejection. Then master `CompletableFuture`,
> `ForkJoinPool`, async composition, backpressure, cancellation, and every failure
> mode a production system can hit with thread pools and async code.

---

## 5.1 — Why Thread Pools Exist

### The Problem With Raw Threads

From Chapter 4: creating a thread costs ~1ms and ~1MB of stack. Every `new Thread().start()` pays that cost.

```java
// NAIVE: one thread per task
void handleRequest(Request req) {
    new Thread(() -> processRequest(req)).start();  // WRONG
}
```

Under load:
```
1,000 requests/second
    │
    ▼
1,000 new threads/second
    │
    ├── 1,000 MB stack memory per second
    ├── 1,000 × 1ms = 1 second just creating threads
    └── OS scheduler overwhelmed with 1,000+ threads
```

At ~10,000 threads, Linux typically runs out of kernel resources. The app crashes with `OutOfMemoryError` or just hangs.

### The Solution: Thread Pool

```
Requests arrive       Worker Threads (reused)
─────────────         ──────────────────────
req 1 ──►┐
req 2 ──►│  Task Queue       ┌─ Thread 1 ─ processes task ─► idle ─► next task
req 3 ──►├──►[q q q q q]──►─┤
req 4 ──►│                   ├─ Thread 2 ─ processes task ─► idle ─► next task
req 5 ──►┘                   │
                             └─ Thread 3 ─ processes task ─► idle ─► next task
```

- Threads are created **once** and reused for many tasks
- Tasks are queued when all threads are busy
- Upper bound on thread count → bounded memory + predictable behavior

---

## 5.2 — The `Executor` Hierarchy

```
Executor                           (just: void execute(Runnable))
    │
    ▼
ExecutorService                    (adds: submit(), shutdown(), invokeAll())
    │
    ├── ThreadPoolExecutor         (the actual implementation)
    │       │
    │       └── ScheduledThreadPoolExecutor  (adds: schedule(), scheduleAtFixedRate())
    │
    └── ForkJoinPool               (work-stealing pool for recursive tasks)

Executors (factory class)
    ├── newFixedThreadPool(n)
    ├── newCachedThreadPool()
    ├── newSingleThreadExecutor()
    ├── newScheduledThreadPool(n)
    └── newWorkStealingPool()
```

---

## 5.3 — `ThreadPoolExecutor` Internals

This is the most important class in `java.util.concurrent`.

### Constructor Parameters

```java
ThreadPoolExecutor executor = new ThreadPoolExecutor(
    int corePoolSize,        // min threads kept alive (even idle)
    int maximumPoolSize,     // max threads ever created
    long keepAliveTime,      // idle time before extra threads die
    TimeUnit unit,
    BlockingQueue<Runnable> workQueue,   // task buffer
    ThreadFactory threadFactory,         // how threads are created
    RejectedExecutionHandler handler     // what to do when full
);
```

### The State Machine

```
ThreadPoolExecutor internal state (ctl = AtomicInteger):

High 3 bits = pool state:
  RUNNING    (-1) → accepting tasks, processing queue
  SHUTDOWN   ( 0) → no new tasks, drains queue
  STOP       ( 1) → no new tasks, interrupts workers, discards queue
  TIDYING    ( 2) → all tasks done, calling terminated()
  TERMINATED ( 3) → terminated() done

Low 29 bits = workerCount (number of active worker threads)
```

### Task Submission: The Decision Tree

This is the exact logic when you call `execute(task)`:

```
execute(task)
    │
    ▼
workerCount < corePoolSize?
    YES ──► Create new thread (core thread), run task immediately
            (even if idle threads exist — fills core first)
    │
    NO
    ▼
workQueue.offer(task) succeeds? (queue not full)
    YES ──► Task queued. Existing thread will pick it up.
    │
    NO (queue is full)
    ▼
workerCount < maximumPoolSize?
    YES ──► Create new non-core thread, run task immediately
    │
    NO (at max threads AND queue full)
    ▼
RejectedExecutionHandler.rejectedExecution(task, this)
```

Visualized:

```
Requests: 1    2    3    4    5    6    7    8    9    10
                                                 ↑queue full
coreSize=3, maxSize=5, queueCapacity=3

req 1 → create core thread 1       (workers: 1, queue: 0)
req 2 → create core thread 2       (workers: 2, queue: 0)
req 3 → create core thread 3       (workers: 3, queue: 0)
req 4 → queue it                   (workers: 3, queue: 1)
req 5 → queue it                   (workers: 3, queue: 2)
req 6 → queue it                   (workers: 3, queue: 3) ← queue full
req 7 → create extra thread 4      (workers: 4, queue: 3)
req 8 → create extra thread 5      (workers: 5, queue: 3) ← at max
req 9 → REJECTED  ← queue full AND at max threads
```

**Common misconception:** extra threads are NOT created when the queue has space. The queue fills first. This surprises many developers — a `LinkedBlockingQueue(100)` means you need 101 tasks before a 4th thread is created if coreSize=3.

---

## 5.4 — Worker Thread Lifecycle

### What a Worker Thread Does

```java
// Simplified worker loop (actual source in ThreadPoolExecutor):
void runWorker(Worker w) {
    Runnable task = w.firstTask;  // the task that caused thread creation
    while (task != null || (task = getTask()) != null) {
        task.run();
        task = null;
    }
    // no more tasks → thread dies (if above keepAlive and > coreSize)
}

Runnable getTask() {
    boolean timed = workerCount > corePoolSize;
    if (timed) {
        return workQueue.poll(keepAliveTime, unit); // times out → returns null → thread dies
    } else {
        return workQueue.take(); // blocks indefinitely → core thread stays alive
    }
}
```

```
Core thread:           workQueue.take() — blocks forever, never dies
Non-core thread:       workQueue.poll(keepAlive, unit) — dies if no task in time
```

This is why `corePoolSize` threads survive even when idle — they block on `take()`. Non-core (extra) threads time out and are garbage collected.

---

## 5.5 — `BlockingQueue` Variants

The queue choice profoundly affects pool behavior:

```
┌─────────────────────────────────────────────────────────────────┐
│ Queue Type              │ Capacity  │ Behavior                  │
├─────────────────────────────────────────────────────────────────┤
│ LinkedBlockingQueue     │ Unbounded │ Tasks queue forever        │
│   (Executors.newFixed)  │ (Integer  │ maximumPoolSize NEVER used │
│                         │  .MAX)    │ Risk: OOM if tasks pile up │
├─────────────────────────────────────────────────────────────────┤
│ LinkedBlockingQueue(n)  │ Bounded   │ Correct behavior           │
│                         │           │ Extra threads created      │
│                         │           │ then rejection kicks in    │
├─────────────────────────────────────────────────────────────────┤
│ SynchronousQueue        │ 0 (!)     │ No buffering               │
│   (Executors.newCached) │           │ Every task needs a thread  │
│                         │           │ Threads created up to max  │
│                         │           │ Max=Integer.MAX → unbounded│
├─────────────────────────────────────────────────────────────────┤
│ ArrayBlockingQueue(n)   │ Bounded   │ Fixed array (less GC)      │
│                         │           │ Strict FIFO                │
├─────────────────────────────────────────────────────────────────┤
│ PriorityBlockingQueue   │ Unbounded │ Priority-ordered tasks     │
└─────────────────────────────────────────────────────────────────┘
```

### The `Executors.newFixedThreadPool` Trap

```java
// What Executors.newFixedThreadPool(10) actually creates:
new ThreadPoolExecutor(
    10, 10,
    0L, TimeUnit.MILLISECONDS,
    new LinkedBlockingQueue<Runnable>()  // ← UNBOUNDED!
);
```

With an unbounded queue:
- `maximumPoolSize` is **irrelevant** (queue never "fills" to trigger extra threads)
- Under sustained overload, tasks pile up in memory → `OutOfMemoryError`
- No rejection policy ever fires
- You won't know you're overloaded until you OOM

**Always use a bounded queue in production.**

---

## 5.6 — Rejection Policies

When the pool is saturated (queue full + max threads), the `RejectedExecutionHandler` fires.

```java
// Built-in policies:

// 1. AbortPolicy (DEFAULT)
//    Throws RejectedExecutionException immediately
executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());

// 2. CallerRunsPolicy
//    Runs the task on the CALLING thread (slows down the caller = natural backpressure)
executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());

// 3. DiscardPolicy
//    Silently drops the task. No exception. Task is lost.
executor.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardPolicy());

// 4. DiscardOldestPolicy
//    Drops the OLDEST queued task, re-tries submitting the new one
executor.setRejectedExecutionHandler(new ThreadPoolExecutor.DiscardOldestPolicy());
```

### CallerRunsPolicy: Natural Backpressure

```
Normal flow:
  HTTP thread → submit(task) → worker thread executes → HTTP thread free for next request

Under saturation (CallerRunsPolicy):
  HTTP thread → submit(task) → pool full → HTTP thread executes the task itself
  → HTTP thread busy → Tomcat's accept queue backs up → client waits longer
  → Natural throttling without crashing
```

This is often the correct production choice: let the producer slow down rather than lose work.

---

## 5.7 — The Four Factory Pools and Their Problems

### `newFixedThreadPool(n)`

```java
ExecutorService pool = Executors.newFixedThreadPool(10);
```

- 10 core threads, 10 max threads, **unbounded** `LinkedBlockingQueue`
- **Problem:** queue grows unbounded under overload → OOM

### `newCachedThreadPool()`

```java
ExecutorService pool = Executors.newCachedThreadPool();
```

- 0 core threads, **Integer.MAX_VALUE** max threads, `SynchronousQueue`
- Creates a new thread for every task that can't immediately find an idle thread
- Idle threads die after 60s
- **Problem:** under burst load, creates thousands of threads → OOM / OS limit

### `newSingleThreadExecutor()`

```java
ExecutorService pool = Executors.newSingleThreadExecutor();
```

- 1 thread, unbounded queue
- Guarantees tasks execute sequentially in submission order
- **Problem:** unbounded queue still

### `newScheduledThreadPool(n)`

```java
ScheduledExecutorService pool = Executors.newScheduledThreadPool(4);

pool.schedule(task, 5, TimeUnit.SECONDS);           // once, after 5s
pool.scheduleAtFixedRate(task, 0, 1, SECONDS);      // every 1s (from start time)
pool.scheduleWithFixedDelay(task, 0, 1, SECONDS);   // 1s after previous finishes
```

**Difference between `AtFixedRate` and `WithFixedDelay`:**

```
scheduleAtFixedRate(task, 0, 1s):
  Start    1s     2s     3s     4s
  [task runs 200ms]
  ├────┤         ├────┤         ← starts every 1s regardless of task duration
  If task > 1s: next execution starts IMMEDIATELY after (no delay accumulation)

scheduleWithFixedDelay(task, 0, 1s):
  Start          1.2s         2.4s
  [task runs 200ms]─────1s────[task runs 200ms]─────1s────
  Wait 1s AFTER each task completes → better for tasks with variable duration
```

---

## 5.8 — Sizing a Thread Pool

### For CPU-Bound Tasks

```
Threads = Number of CPU cores
        = Runtime.getRuntime().availableProcessors()
```

Adding more threads doesn't help — CPU is the bottleneck. Extra threads just cause context switching overhead.

### For I/O-Bound Tasks

```
Threads = CPU cores × (1 + Wait time / CPU time)

Example:
  Your task: 10ms CPU work + 90ms waiting for DB
  Wait ratio = 90/10 = 9
  Threads = 4 cores × (1 + 9) = 40 threads

  → 40 threads keep 4 cores busy while others wait for I/O
```

### In Practice (Spring Boot)

Tomcat default: `server.tomcat.threads.max=200`

For a typical REST API calling a database:
```
CPU: 5ms
DB wait: 50ms
Wait ratio: 50/5 = 10
Cores: 4
Optimal: 4 × 11 = 44 threads

But Tomcat uses 200 — allows for bursts and multiple slow queries
```

### Little's Law

```
N = λ × W

N = number of concurrent requests in the system
λ = arrival rate (requests/second)
W = average latency (seconds)

Example:
  500 req/s arrival rate
  200ms average latency
  N = 500 × 0.2 = 100 concurrent requests

  → Need ≥100 threads to sustain this without queuing
```

---

## 5.9 — `Future` and `Callable`

### `Runnable` vs `Callable`

```java
Runnable r = () -> System.out.println("fire and forget");
// No return value, can't throw checked exceptions

Callable<String> c = () -> {
    return fetchFromDatabase();  // returns a value, can throw
};
```

### `Future<T>`

```java
ExecutorService pool = Executors.newFixedThreadPool(4);

Future<String> future = pool.submit(() -> fetchFromDatabase());

// Do other work...

String result = future.get();  // BLOCKS until done
String result = future.get(5, TimeUnit.SECONDS);  // blocks with timeout
```

### `Future` Limitations

```
┌────────────────────────────────────────────────────────────┐
│  Future<T> problems:                                       │
│                                                            │
│  1. get() BLOCKS — defeats the purpose of async           │
│  2. Can't chain: "when this finishes, do that"            │
│  3. Can't combine: "when ALL of these finish..."          │
│  4. Can't combine: "when ANY of these finish..."          │
│  5. No way to push a result — only pull (get())           │
│  6. No exception handling pipeline                        │
└────────────────────────────────────────────────────────────┘
```

`CompletableFuture` solves all of these.

---

## 5.10 — `CompletableFuture`: The Complete Guide

### Creation

```java
// Run async, no return value:
CompletableFuture<Void> cf1 = CompletableFuture.runAsync(() -> doWork());

// Run async, returns a value:
CompletableFuture<String> cf2 = CompletableFuture.supplyAsync(() -> fetchData());

// Both use ForkJoinPool.commonPool() by default.
// Provide your own executor to control thread pool:
CompletableFuture<String> cf3 = CompletableFuture.supplyAsync(
    () -> fetchData(),
    myExecutorService   // ← always do this in production
);

// Already completed (useful for testing):
CompletableFuture<String> cf4 = CompletableFuture.completedFuture("already done");
```

### Transformation Pipeline

```java
CompletableFuture<Integer> result =
    CompletableFuture
        .supplyAsync(() -> fetchUserId())          // String
        .thenApply(id -> fetchUser(id))            // User
        .thenApply(user -> user.getAge())          // Integer
        .thenApply(age -> age * 2);                // Integer
```

```
supplyAsync ──► thenApply ──► thenApply ──► thenApply
   [fetch]      [→User]       [→age]        [→age*2]
```

Each stage runs on the completing thread (or ForkJoinPool). Use `thenApplyAsync(fn, executor)` to run each stage on a specific thread pool.

### Chaining Async Operations (flatMap equivalent)

```java
// thenApply: T → U  (synchronous transformation)
cf.thenApply(user -> user.getName());

// thenCompose: T → CompletableFuture<U>  (async chain, avoids CF<CF<U>>)
CompletableFuture<String> result =
    fetchUserId()
        .thenCompose(id -> fetchUser(id))     // returns CF<User>, not CF<CF<User>>
        .thenCompose(user -> fetchOrders(user));
```

`thenCompose` is the async equivalent of `flatMap` — it "flattens" the nested future.

### Combining Futures

```java
CompletableFuture<String> userFuture   = fetchUser(id);
CompletableFuture<String> orderFuture  = fetchOrders(id);

// Wait for BOTH, combine results:
CompletableFuture<String> combined =
    userFuture.thenCombine(orderFuture, (user, orders) -> user + ": " + orders);

// Wait for BOTH, no return value:
userFuture.thenAcceptBoth(orderFuture, (user, orders) -> log(user, orders));

// Wait for ALL:
CompletableFuture<Void> allDone =
    CompletableFuture.allOf(cf1, cf2, cf3);

allDone.thenRun(() -> System.out.println("All done!"));

// Wait for ANY (first to complete wins):
CompletableFuture<Object> firstDone =
    CompletableFuture.anyOf(cf1, cf2, cf3);
```

### Exception Handling

```java
// exceptionally: provide fallback value on failure
CompletableFuture<String> safe = fetchData()
    .exceptionally(ex -> {
        log.error("Failed", ex);
        return "default";
    });

// handle: runs on both success AND failure
CompletableFuture<String> handled = fetchData()
    .handle((result, ex) -> {
        if (ex != null) return "default";
        return result.toUpperCase();
    });

// whenComplete: runs on both, but doesn't transform
CompletableFuture<String> withLogging = fetchData()
    .whenComplete((result, ex) -> {
        if (ex != null) log.error("Failed", ex);
        else log.info("Success: {}", result);
        // does NOT affect the result
    });
```

### Exception Propagation

```
CF1.supplyAsync(() → throw new RuntimeException())
    │
    ▼
CF2.thenApply(x → x.toUpperCase())    ← SKIPPED (CF1 failed)
    │
    ▼
CF3.thenApply(x → x + "!")            ← SKIPPED
    │
    ▼
CF4.exceptionally(ex → "default")     ← CATCHES the original exception
    │
    ▼
CF5.thenApply(x → x.trim())           ← runs with "default"
```

**Exceptions propagate through the pipeline until caught by `exceptionally` or `handle`.**

### The Threading Model

```java
CompletableFuture
    .supplyAsync(() -> step1())          // ForkJoinPool.commonPool thread
    .thenApply(x -> step2(x))           // same thread that completed step1
    .thenApplyAsync(x -> step3(x))      // ForkJoinPool.commonPool thread
    .thenApplyAsync(x -> step4(x), myPool)  // myPool thread
```

```
Without Async suffix: runs on the completing thread (may block its pool!)
With Async suffix:    runs on ForkJoinPool or supplied executor
```

**Production rule:** For any operation that blocks (DB call, HTTP call), always use `thenApplyAsync(fn, executor)` with a dedicated executor. Otherwise you block ForkJoinPool threads — which are shared across the JVM.

---

## 5.11 — `CompletableFuture` vs `Future` Comparison

```
┌─────────────────────────────────────────────────────────────────┐
│ Feature                  Future     CompletableFuture           │
├─────────────────────────────────────────────────────────────────┤
│ Get result               get()      get() / join()              │
│ Non-blocking callback    ✗          thenApply, thenAccept...    │
│ Chain async operations   ✗          thenCompose                 │
│ Combine multiple         ✗          thenCombine, allOf, anyOf   │
│ Exception handling       try/catch  exceptionally, handle       │
│ Manual completion        ✗          complete(value)             │
│ Manual failure           ✗          completeExceptionally(ex)   │
│ Timeout                  get(n,u)   orTimeout() (Java 9+)       │
│ Cancel                   cancel()   cancel() (limited)          │
└─────────────────────────────────────────────────────────────────┘
```

---

## 5.12 — `ForkJoinPool` and Work Stealing

### The Problem With Standard Pools for Recursive Tasks

Computing Fibonacci(40) recursively creates millions of sub-tasks. With a standard pool:

```
Thread 1: fib(40) → submits fib(39) and fib(38) → then WAITS
Thread 2: executes fib(39) → submits fib(38) and fib(37) → WAITS
...
All threads blocked waiting for sub-tasks → deadlock or starvation
```

### Work Stealing

Each ForkJoinPool thread has its own **deque** (double-ended queue).

```
Thread 1 deque: [task-A] [task-B] [task-C]
Thread 2 deque: []   ← idle
Thread 3 deque: [task-X]

Thread 2 is idle → steals from the BACK of Thread 1's deque:
Thread 1 deque: [task-A] [task-B]
Thread 2 deque: [task-C] ← stolen
```

```
  Worker 1                Worker 2                Worker 3
  ┌────────┐              ┌────────┐              ┌────────┐
  │[A][B][C]│             │       │              │[X]     │
  └────────┘              └────────┘              └────────┘
  pushes own tasks        idle → steals C         works on X
  to its OWN deque        from Worker 1's TAIL
  pops from HEAD
```

Own thread: pops from HEAD (LIFO — hot task locality)
Stealing thread: steals from TAIL (FIFO — oldest tasks, less contention)

This minimizes contention between theft and own work.

### `ForkJoinTask` API

```java
class FibTask extends RecursiveTask<Long> {
    final int n;
    FibTask(int n) { this.n = n; }

    @Override
    protected Long compute() {
        if (n <= 1) return (long) n;

        FibTask f1 = new FibTask(n - 1);
        FibTask f2 = new FibTask(n - 2);

        f1.fork();       // submit f1 to pool asynchronously
        long r2 = f2.compute();  // compute f2 directly (optimization)
        long r1 = f1.join();     // wait for f1

        return r1 + r2;
    }
}

ForkJoinPool pool = new ForkJoinPool();
long result = pool.invoke(new FibTask(40));
```

### ForkJoinPool.commonPool()

```java
ForkJoinPool.commonPool()
```

This is the **shared pool used by**:
- `CompletableFuture.supplyAsync()` (without explicit executor)
- Parallel streams
- `ForkJoinPool.commonPool().submit()`

**One pool serves everything.** A slow task in one part of your app can starve another part.

Size: `Runtime.getRuntime().availableProcessors() - 1` (leaves 1 core for main thread)

**Production rule: Never submit blocking I/O tasks to `commonPool`.**

---

## 5.13 — Thread Pool Exhaustion: The Most Dangerous Failure Mode

### What It Looks Like

```
Normal operation:
  Pool: 10 threads
  Each request: 50ms DB call
  At 200 req/s: 200 × 0.05 = 10 concurrent → fits in pool ✓

Database starts responding slowly (200ms instead of 50ms):
  200 req/s × 0.2s = 40 concurrent → pool of 10 is SATURATED

  10 threads busy, tasks piling in queue
  Queue fills (if bounded) → RejectedExecutionException
  Or queue unbounded → millions of tasks in memory → OOM
```

### The Cascading Failure

```
DB slow
  │
  ▼
Thread pool saturated
  │
  ▼
New requests rejected or queue fills
  │
  ▼
HTTP 503s to clients
  │
  ▼
Clients retry → more load
  │
  ▼
Retry storm makes it worse
  │
  ▼
Complete service outage
```

### Detection

```bash
# Get thread dump:
jcmd <pid> Thread.print

# Look for: all threads in state "WAITING" on DB call
# Count how many threads are "pool-N-thread-M"
# If all of them are blocked on the same operation → pool exhausted

# Or via metrics (what you want in production):
# - thread pool queue depth > 0 → pool busy
# - rejection count > 0 → pool saturated
# - p99 latency spike → threads waiting for pool slot
```

### Prevention

1. **Timeouts on every blocking call** (DB timeout, HTTP client timeout)
2. **Bounded queues** so rejection happens fast instead of OOM
3. **Separate thread pools** for different operations (DB pool, HTTP client pool, job pool)
4. **Circuit breaker** (Chapter 12)
5. **Monitor queue depth** as a leading indicator

---

## 5.14 — Blocking vs Non-Blocking I/O and Their Thread Pool Implications

### Blocking I/O (Traditional)

```
Thread calls: socket.read()  or  preparedStatement.executeQuery()
    │
    ▼
Thread blocks in OS kernel
    │ (waiting for data to arrive or DB to respond)
    ▼
OS wakes thread when data ready
    │
    ▼
Thread continues
```

**One thread is tied up per concurrent I/O operation.** This is why you need large thread pools for I/O-bound applications.

### Non-Blocking I/O (NIO / Reactor pattern)

```
One thread registers interest in many sockets with OS:
  selector.register(socket1, READ)
  selector.register(socket2, READ)
  selector.register(socket3, WRITE)

selector.select()  // blocks until ANY socket is ready

For each ready socket → dispatch to handler
```

```
Single Thread (event loop)
    │
    ├── socket 1 readable? → read data, call handler
    ├── socket 2 writable? → write response
    ├── socket 3 connected? → send HTTP request
    └── ... all multiplexed on one thread
```

**Trade-off:**
- Blocking: simple programming model, N threads for N concurrent I/O ops
- Non-blocking: complex model, O(1) threads for millions of connections — but handlers must never block

Spring WebFlux / Reactor / Netty use non-blocking I/O. Traditional Spring MVC uses blocking I/O on Tomcat.

---

## 5.15 — Cancellation and Timeout

### `CompletableFuture` Timeout (Java 9+)

```java
CompletableFuture<String> result = fetchData()
    .orTimeout(5, TimeUnit.SECONDS)          // completes exceptionally if timeout
    .completeOnTimeout("default", 5, SECONDS); // completes with default if timeout
```

### Manual Cancellation

```java
CompletableFuture<String> cf = CompletableFuture.supplyAsync(() -> slowOperation());

// Cancel it:
cf.cancel(true);  // true = interrupt the running thread
// Note: CompletableFuture.cancel() does NOT reliably interrupt the running task
// because the task doesn't know it's inside a CF
```

**`CompletableFuture.cancel()` is unreliable for tasks that don't check their interrupt flag.**

### Reliable Cancellation Pattern

```java
ExecutorService pool = Executors.newFixedThreadPool(4);

Future<?> future = pool.submit(() -> {
    while (!Thread.currentThread().isInterrupted()) {
        doChunkOfWork();
    }
});

// Cancel properly:
future.cancel(true);  // sets interrupt flag on the running thread
// The task checks isInterrupted() and exits cleanly
```

---

## 5.16 — Queue Depth and Backpressure

### What Backpressure Means

```
Producer produces faster than consumer processes:

Without backpressure:
  Producer → queue (grows unbounded) → Consumer
  Queue fills memory → OOM

With backpressure (bounded queue + CallerRunsPolicy):
  Producer → full queue → Producer SLOWS DOWN (runs task itself)
  Natural throttling: producer can only go as fast as consumer

  OR:

With explicit backpressure:
  Producer → full queue → RejectedExecutionException
  Producer catches it → sleeps → retries
  → Explicit rate control
```

### `LinkedTransferQueue` for Zero-Latency Handoff

```java
// If a consumer thread is waiting, task is handed off directly (no queue entry)
// Only queued if no consumer is immediately available
ExecutorService pool = new ThreadPoolExecutor(4, 4, 0, SECONDS,
    new LinkedTransferQueue<>());
```

---

## 5.17 — `ExecutorService` Shutdown

```java
// Graceful shutdown:
pool.shutdown();          // stop accepting new tasks, drain queue, then stop
pool.awaitTermination(30, TimeUnit.SECONDS);  // wait up to 30s for current tasks

// Forceful shutdown:
pool.shutdownNow();       // stop accepting, interrupt running threads, return queued tasks
List<Runnable> unfinished = pool.shutdownNow();
```

```
shutdown() call
    │
    ▼
Pool state → SHUTDOWN
    │
    ├── No new tasks accepted
    ├── Running tasks continue
    ├── Queued tasks continue
    │
    ▼
All tasks finish
    │
    ▼
Pool state → TERMINATED
```

**Always shut down executor services explicitly**, especially in tests — they hold non-daemon threads that prevent JVM exit.

---

## 5.18 — Build Your Own Thread Pool (The Exercise)

Building a simplified thread pool makes the internals intuitive.

```java
public class SimpleThreadPool {

    private final BlockingQueue<Runnable> queue;
    private final List<Thread> workers = new ArrayList<>();
    private volatile boolean running = true;

    public SimpleThreadPool(int numThreads, int queueCapacity) {
        this.queue = new LinkedBlockingQueue<>(queueCapacity);

        for (int i = 0; i < numThreads; i++) {
            Thread worker = new Thread(() -> {
                while (running || !queue.isEmpty()) {
                    try {
                        Runnable task = queue.poll(100, TimeUnit.MILLISECONDS);
                        if (task != null) task.run();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }, "pool-thread-" + i);
            worker.start();
            workers.add(worker);
        }
    }

    public boolean submit(Runnable task) {
        return queue.offer(task);  // returns false if queue full
    }

    public void shutdown() throws InterruptedException {
        running = false;
        for (Thread w : workers) w.join();
    }
}
```

**What's missing vs `ThreadPoolExecutor`:**
- Dynamic thread creation (core/max)
- Rejection policies
- Thread factory
- Lifecycle state machine
- Statistics (`getCompletedTaskCount`, `getActiveCount`)
- `Callable` / `Future` support
- Proper interrupt handling during shutdown

---

## 5.19 — `ScheduledThreadPoolExecutor` Internals

```java
ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
```

Internally uses a `DelayedWorkQueue` — a heap ordered by next execution time.

```
DelayedWorkQueue (min-heap by scheduledTime):
         [task A: t=100ms]
        /                  \
[task B: t=200ms]     [task C: t=300ms]
```

Worker thread: `queue.take()` — blocks until the soonest task is due, then executes it.

### Fixed Rate vs Fixed Delay (Revisited in Detail)

```java
// scheduleAtFixedRate(task, initialDelay, period, unit)
// PERIOD measured from START of previous execution

time:  0    1    2    3    4    5    6    7    8    9   10
       [task:500ms]        ← task takes 500ms, period=1s
       ├──────────┤
                  [late!]  ← was supposed to start at 1s, starts at 0.5s after finish
```

If a task with `scheduleAtFixedRate` takes LONGER than the period:
- The next execution starts **immediately** after the current one finishes
- Executions do not overlap
- You may fall increasingly behind the schedule

```java
// scheduleWithFixedDelay(task, initialDelay, delay, unit)
// DELAY measured from END of previous execution

time:  0    1    2    3    4    5
       [task:500ms]  ← finishes at 0.5s
                  1s delay
                          [task:500ms]  ← starts at 1.5s
```

---

## 5.20 — Common Async Patterns in Production

### Pattern 1: Parallel Fan-Out and Join

```java
// Call 3 services in parallel, combine results:
CompletableFuture<User>   userFuture   = supplyAsync(() -> userService.get(id), pool);
CompletableFuture<Order>  orderFuture  = supplyAsync(() -> orderService.get(id), pool);
CompletableFuture<Address> addrFuture  = supplyAsync(() -> addrService.get(id), pool);

CompletableFuture.allOf(userFuture, orderFuture, addrFuture)
    .thenRun(() -> {
        User u    = userFuture.join();
        Order o   = orderFuture.join();
        Address a = addrFuture.join();
        buildResponse(u, o, a);
    });
```

Without parallelism: 3 serial calls × 100ms = 300ms
With parallelism: max(100ms, 100ms, 100ms) = 100ms

### Pattern 2: Timeout with Fallback

```java
CompletableFuture<String> result = supplyAsync(() -> callSlowService(), pool)
    .completeOnTimeout("cached-fallback", 200, TimeUnit.MILLISECONDS)
    .exceptionally(ex -> "error-fallback");
```

### Pattern 3: Retry with Exponential Backoff

```java
CompletableFuture<String> withRetry(Supplier<String> task, int maxRetries) {
    return supplyAsync(task, pool)
        .exceptionally(ex -> {
            if (maxRetries > 0) {
                sleepQuietly(100 * (4 - maxRetries)); // exponential
                return withRetry(task, maxRetries - 1).join(); // careful: blocking
            }
            throw new CompletionException(ex);
        });
}
```

### Pattern 4: Bounded Parallelism

```java
// Process 1000 items but only 10 at a time:
Semaphore semaphore = new Semaphore(10);

List<CompletableFuture<Void>> futures = items.stream()
    .map(item -> CompletableFuture.runAsync(() -> {
        semaphore.acquireUninterruptibly();
        try {
            process(item);
        } finally {
            semaphore.release();
        }
    }, pool))
    .collect(toList());

CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
```

---

## 5.21 — `ExecutorCompletionService`

Process results as they complete (not in submission order):

```java
ExecutorCompletionService<String> ecs =
    new ExecutorCompletionService<>(pool);

for (Callable<String> task : tasks) {
    ecs.submit(task);
}

// Results arrive in completion order, not submission order:
for (int i = 0; i < tasks.size(); i++) {
    Future<String> completed = ecs.take(); // blocks until next completes
    String result = completed.get();
    processResult(result);
}
```

Use when: you want to process the fastest response first (e.g., first of N redundant calls wins).

---

## 5.22 — Thread Naming and Monitoring

### Thread Factory

```java
ThreadFactory factory = new ThreadFactory() {
    AtomicInteger count = new AtomicInteger(0);

    @Override
    public Thread newThread(Runnable r) {
        Thread t = new Thread(r, "payment-pool-" + count.incrementAndGet());
        t.setDaemon(false);
        t.setUncaughtExceptionHandler((thread, ex) ->
            log.error("Uncaught exception in {}", thread.getName(), ex));
        return t;
    }
};

ThreadPoolExecutor pool = new ThreadPoolExecutor(
    4, 8, 60, SECONDS,
    new LinkedBlockingQueue<>(100),
    factory,
    new ThreadPoolExecutor.CallerRunsPolicy()
);
```

**Name your threads.** When you get a thread dump at 3am, `payment-pool-3 BLOCKED at com.db.query` is infinitely more useful than `pool-1-thread-3`.

### Monitoring `ThreadPoolExecutor`

```java
// Real-time metrics:
pool.getPoolSize()           // current thread count
pool.getActiveCount()        // threads currently executing
pool.getQueue().size()       // pending tasks in queue
pool.getCompletedTaskCount() // total completed
pool.getLargestPoolSize()    // peak thread count ever
pool.getTaskCount()          // total submitted
```

---

## 5.23 — Experiments To Run

### Experiment 1: Observe thread pool task routing

```java
ThreadPoolExecutor pool = new ThreadPoolExecutor(
    2, 4,
    10, TimeUnit.SECONDS,
    new ArrayBlockingQueue<>(2),
    Executors.defaultThreadFactory(),
    new ThreadPoolExecutor.CallerRunsPolicy()
);

for (int i = 1; i <= 8; i++) {
    final int taskNum = i;
    boolean accepted = true;
    try {
        pool.execute(() -> {
            System.out.printf("Task %d on %s%n", taskNum,
                Thread.currentThread().getName());
            try { Thread.sleep(500); } catch (Exception e) {}
        });
    } catch (RejectedExecutionException e) {
        System.out.println("Task " + taskNum + " REJECTED");
    }
}
// Watch: tasks 1-2 go to core threads, 3-4 queue, 5-6 create extra threads, 7-8 rejected
```

### Experiment 2: CompletableFuture pipeline with timing

```java
CompletableFuture.supplyAsync(() -> {
    System.out.println("step1 on: " + Thread.currentThread().getName());
    return 1;
}).thenApplyAsync(n -> {
    System.out.println("step2 on: " + Thread.currentThread().getName());
    return n + 1;
}).thenApply(n -> {
    System.out.println("step3 on: " + Thread.currentThread().getName());
    return n + 1;
}).thenAccept(n -> System.out.println("result: " + n));

Thread.sleep(1000);
// Observe which threads handle each stage
```

### Experiment 3: Thread pool exhaustion

```java
ExecutorService pool = Executors.newFixedThreadPool(3);
CountDownLatch latch = new CountDownLatch(1);

// Exhaust the pool:
for (int i = 0; i < 3; i++) {
    pool.submit(() -> {
        System.out.println(Thread.currentThread().getName() + " waiting...");
        latch.await(); // all 3 threads blocked
        return null;
    });
}

// This task can never execute — pool is exhausted:
Future<?> stuck = pool.submit(() -> System.out.println("I will never run"));

System.out.println("Pool exhausted. Queue size: " +
    ((ThreadPoolExecutor) pool).getQueue().size());

latch.countDown(); // release
pool.shutdown();
```

### Experiment 4: Parallel fan-out speedup

```java
// Simulate 3 service calls each taking 100ms

// Sequential:
long start = System.currentTimeMillis();
String a = simulateCall("A", 100);
String b = simulateCall("B", 100);
String c = simulateCall("C", 100);
System.out.println("Sequential: " + (System.currentTimeMillis() - start) + "ms");

// Parallel:
start = System.currentTimeMillis();
ExecutorService pool = Executors.newFixedThreadPool(3);
CompletableFuture<String> fa = supplyAsync(() -> simulateCall("A", 100), pool);
CompletableFuture<String> fb = supplyAsync(() -> simulateCall("B", 100), pool);
CompletableFuture<String> fc = supplyAsync(() -> simulateCall("C", 100), pool);
CompletableFuture.allOf(fa, fb, fc).join();
System.out.println("Parallel: " + (System.currentTimeMillis() - start) + "ms");
// ~100ms vs ~300ms
```

---

## 5.24 — Mental Model

```
ThreadPoolExecutor
    │
    ├── corePoolSize threads: always alive, blocked on queue.take()
    ├── extra threads: created when queue full, die on keepAlive timeout
    ├── queue: buffer between producers and workers
    └── rejection policy: what happens when queue + max threads exceeded

Task routing:
  submit(task)
    → workers < core?   YES → new core thread
    → queue has space?  YES → enqueue
    → workers < max?    YES → new extra thread
    → else              → REJECTION

CompletableFuture
    │
    ├── supplyAsync()  → runs on thread pool
    ├── thenApply()    → runs on completing thread
    ├── thenApplyAsync() → runs on thread pool
    ├── thenCompose()  → flatMap (no nested CF)
    ├── allOf()        → wait for all
    ├── anyOf()        → wait for first
    └── exceptionally() → error fallback
```

---

## 5.25 — Important Rules

1. **Never use `Executors.newFixedThreadPool` in production without understanding its unbounded queue.**
2. **Always use bounded queues + explicit rejection policies in production pools.**
3. **Name your threads.** It makes thread dumps readable.
4. **Always call `unlock()` in `finally`. Always call `pool.shutdown()` when done.**
5. **`thenApply` runs on the completing thread — don't block in it.** Use `thenApplyAsync` with an explicit executor for I/O.
6. **`CompletableFuture.cancel()` does not reliably interrupt the underlying task.**
7. **Never submit blocking tasks to `ForkJoinPool.commonPool()`.** It's shared across the JVM.
8. **`scheduleAtFixedRate` doesn't overlap — if task > period, executions queue up.**
9. **Thread pool exhaustion cascades into full service outage.** Monitor queue depth as a leading indicator.
10. **Little's Law: concurrency = throughput × latency.** Use it to size pools.
11. **Always shut down `ExecutorService` in tests** — non-daemon threads prevent JVM exit.
12. **`ForkJoinPool` work-stealing uses LIFO for own tasks, FIFO for stolen tasks** — minimizes contention.

---

## 5.26 — Failure Modes

| Failure | Symptom | Root Cause | Fix |
|---------|---------|------------|-----|
| Thread pool exhaustion | All threads WAITING, requests timeout | Pool too small or tasks too slow | Timeouts, bounded queue, circuit breaker |
| Unbounded queue OOM | Heap grows until OOM | `LinkedBlockingQueue()` without capacity | Use bounded queue |
| Thread creation storm | OOM / OS thread limit | `newCachedThreadPool` under burst | Use bounded pool |
| `RejectedExecutionException` | Tasks dropped | Correct behavior of bounded pool | Handle or use CallerRunsPolicy |
| Deadlock in pool | All threads waiting on each other | Task A waits for Task B, both in same pool | Separate pools or increase pool size |
| CF exception swallowed | Silent failure | No `exceptionally` or `handle` on CF | Always add error handler |
| Blocked `commonPool` | Parallel streams / CFs slow down | Blocking I/O in commonPool task | Dedicated executor for I/O |
| Task leak after shutdown | JVM won't exit | `shutdown()` not called | Call in `finally` or use try-with-resources |
| Stale `ThreadLocal` in pool | Data from previous request bleeds in | Not calling `remove()` | Remove in `finally` |

---

## 5.27 — Interview Questions

1. **What is a thread pool? Why not just create a new thread per task?**
2. **Walk me through `ThreadPoolExecutor`'s task routing decision tree.**
3. **What is the difference between `corePoolSize` and `maximumPoolSize`? When are extra threads created?**
4. **What is wrong with `Executors.newFixedThreadPool`'s default queue?**
5. **What are the four rejection policies? Which one provides natural backpressure?**
6. **How do you properly size a thread pool for I/O-bound tasks? What formula do you use?**
7. **What is Little's Law? How does it apply to thread pool sizing?**
8. **What is the difference between `submit()` and `execute()`?**
9. **What is the difference between `Runnable` and `Callable`?**
10. **What are the limitations of `Future<T>`? What does `CompletableFuture` add?**
11. **What is the difference between `thenApply` and `thenCompose`?**
12. **What is the difference between `thenApply` and `thenApplyAsync`?**
13. **How does exception propagation work in a `CompletableFuture` pipeline?**
14. **What is `ForkJoinPool`? What is work stealing? Why LIFO for own tasks?**
15. **What is `ForkJoinPool.commonPool()` and why should you be careful with it?**
16. **What is thread pool exhaustion? How does it cascade?**
17. **What is the difference between `scheduleAtFixedRate` and `scheduleWithFixedDelay`?**
18. **What does `shutdownNow()` do vs `shutdown()`?**
19. **How do you detect thread pool exhaustion in production?**
20. **What is backpressure? How does `CallerRunsPolicy` implement it?**
21. **What happens if a task submitted to a `CompletableFuture` throws an unchecked exception?**
22. **How do you implement a parallel fan-out-and-join pattern?**
23. **Why should you name your thread pool threads?**
24. **What is `ExecutorCompletionService`? When is it useful?**

---

## 5.28 — Trade-offs

| Design Choice | Benefit | Cost |
|---------------|---------|------|
| Fixed pool + bounded queue | Predictable, backpressure | May reject valid tasks under burst |
| Cached pool (`newCached`) | Handles bursts well | Can create unbounded threads → OOM |
| Large pool | Handles more concurrent I/O | More memory, more context switching |
| Small pool | Less memory, less contention | May not saturate available CPU/DB connections |
| CallerRunsPolicy | Natural backpressure, no task loss | Slows down HTTP thread → affects latency |
| AbortPolicy | Fast failure, visible error | Tasks dropped → need retry logic |
| thenApply (synchronous) | Less overhead | Can block completing thread |
| thenApplyAsync (async) | Never blocks thread | More context switches |
| commonPool | Zero configuration | Shared, can be starved by other code |

---

## What's Next

You now understand:
- `ThreadPoolExecutor` internals — every parameter, the task routing decision tree
- Why `Executors.newFixedThreadPool` is a production trap
- How to size a thread pool with Little's Law and wait-ratio formula
- `CompletableFuture` — every composition method, exception propagation, threading model
- `ForkJoinPool` work-stealing algorithm
- Thread pool exhaustion and how it cascades

**Chapter 6** — JVM Internals + Performance: garbage collection (G1, ZGC), JIT compilation in depth, heap dumps, thread dumps, Java Flight Recorder, memory leaks, and profiling real applications.

---

*Experiments to complete before moving on:*
- [ ] Observe the exact task routing: core thread → queue → extra thread → rejection
- [ ] Measure parallel fan-out: 3 × 100ms sequential vs parallel
- [ ] Create thread pool exhaustion — see queue depth metric grow
- [ ] Build `SimpleThreadPool` and compare to `ThreadPoolExecutor`
- [ ] Name threads in a pool and read a thread dump — see the difference
