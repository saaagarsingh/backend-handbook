# Lab 06 — JIT Warm-up: Cold Code Is Slow Code

## What You're Exploring

The JVM starts interpreting bytecode (slow).
Hot methods (called many times) are JIT-compiled to native machine code (fast).
This warm-up takes real time — usually 10,000+ invocations for C2.

**This is why Java benchmarks are wrong if written naively.**
**This is why production JVM apps are slow at startup and fast under load.**

---

## Part A — Predict

```
PREDICTION 1:
If you measure the time for calls 1–100 vs calls 9900–10000,
which will be faster and by how much?
Your answer: _______________________________________________

PREDICTION 2:
If you run with -Xint (interpreter only, JIT disabled),
how will the performance change across the entire run?
Your answer: _______________________________________________

PREDICTION 3:
What does "-XX:+PrintCompilation" output tell you?
At what call count does your method appear in that output?
Your answer: _______________________________________________
```

---

## Part B — Run It: Measure Warm-up

```bash
javac JITWarmup.java
java JITWarmup
```

Observe the timing per batch of 1000 calls.

You should see something like:
```
Batch   1 (calls     1-1000):   ~45,000 ns/call   ← cold, interpreted
Batch   2 (calls  1001-2000):   ~12,000 ns/call   ← warming up
...
Batch  10 (calls  9001-10000):  ~   800 ns/call   ← hot, JIT compiled
Batch  20 (calls 19001-20000):  ~   200 ns/call   ← C2 kicked in
```

---

## Part C — Watch JIT Compilation Happen

```bash
java -XX:+PrintCompilation JITWarmup 2>&1 | head -50
```

Find your `compute` method in the output. Note the call count.

The output format is:
```
<timestamp> <compilation-id> <flags> <tier> <class>::<method> (<size> bytes)
```

Flags:
- `%` = OSR (on-stack replacement — method was compiled while running)
- `!` = has exception handlers
- `n` = native wrapper

---

## Part D — Disable JIT

```bash
java -Xint JITWarmup
```

**Observe:**
- Does performance improve over time?
- What is the stable nanoseconds/call rate?
- Compare to JIT-enabled numbers

---

## Part E — Force Only C1 (no C2)

```bash
java -XX:TieredStopAtLevel=1 JITWarmup
```

**Observe:**
- Faster warm-up?
- Better or worse peak performance?

This is what GraalVM native image does permanently — AOT compile at C2 level, no warm-up cost.

---

## Interview Questions

1. What is the JIT compiler? What problem does it solve?
2. What are C1 and C2? When does each kick in?
3. Why does this matter for a production Java microservice that restarts frequently?
4. What is "warm-up" in the context of a load balancer and new instances?
5. What is GraalVM Native Image? What does it trade away to eliminate warm-up?
6. If you're writing a Java microbenchmark, why is this lab critically important?
