# Lab 02 — Heap OOM: Watch the GC Struggle, Then Die

## What You're Exploring

The heap is where all objects live. It's shared across all threads.
The GC reclaims memory from objects no longer referenced.
But if you hold strong references to everything — GC can't help.

This lab has **three acts**:
1. GC heroically keeps up (watch it work)
2. GC loses the battle (watch it thrash)
3. OOM (heap exhausted — game over)

---

## Part A — Predict Before You Code

```
PREDICTION 1:
If you keep adding objects to a List<byte[]> and never remove them,
what happens? When does the GC run? Does it help?
Your answer: If I'm adding to a global variable then that's stored in the heap (well all the variables are part of the heap even the function local ones right, they are created in the heap, their reference is passed and once the function ends and they are no longer referenced GC collects it. So It'll keep adding to List its size will keep increasing the at some point the heap memory space which is also finite(not the whole of machine's memory is for JVM only a some part of it so it'll overflow))

Local variable (the reference)  → lives on the STACK (inside the stack frame)
The object it points to         → lives on the HEAP

byte[] bigArray = new byte[1_000_000];
   ↑                    ↑
stack (reference)     heap (actual bytes)

PREDICTION 2:
If you set -Xmx64m and try to allocate 100MB, what exception do you get?
Where in the stack trace does it appear?
Your answer: I should get the OOM Error because heap has a limited size and the variable is bigger than that, in the stack trace I think it'll be detected earlier when memory would be assigned.

PREDICTION 3:
Is OutOfMemoryError catchable? What happens to the JVM after you catch it?
Your answer: since it is an error we can catch but I'm not sure if that tells GC too collect everything (cause we would loose all the data) so I don' think after we catch it the application resumes

same logic as StackOverflowError. If you catch OutOfMemoryError AND release some references (let GC collect them), there's memory available again and execution continues.
```

---

## Part B — Run It and Watch GC

```bash
javac HeapExhauster.java

# Run with small heap AND verbose GC output
java -Xms32m -Xmx64m -verbose:gc HeapExhauster
```

**Observe the GC log:**
- How often is GC running?
- Is the GC able to reclaim memory?
- What changes in the log just before OOM?
- How long between OOM and the last GC event?

---

## Part C — Capture the Heap Dump

When OOM happens, the JVM can dump the entire heap to a file for analysis.

```bash
java -Xms32m -Xmx64m \
     -XX:+HeapDumpOnOutOfMemoryError \
     -XX:HeapDumpPath=./heap-dump.hprof \
     HeapExhauster
```

After the crash:
```bash
ls -lh heap-dump.hprof
```

You've created a heap dump. In production this is how you diagnose memory leaks.

---

## Part D — BREAK IT: Silent Memory Leak

Modify `HeapExhauster.java` to simulate a real memory leak:
- A method creates objects but "accidentally" keeps old references in a static collection
- The method is called in a loop
- The caller thinks memory is freed after each call

This is the most common form of Java memory leak in production.

**Pattern to implement:**
```java
static List<byte[]> leakyCache = new ArrayList<>();

static void processRequest(int requestId) {
    // YOUR TASK: simulate work that "accidentally" retains data
    // The bug: data should be temporary but gets added to leakyCache
}
```

Run with GC logging. Watch the GC work harder and harder until it gives up.

---

## Part E — FIX IT: Break the Reference Chain

Fix the memory leak. The fix is ONE line — but you need to understand WHY it fixes it.

After fixing, rerun with GC logging. Compare the GC pattern before and after the fix.

```
Before fix: GC pattern looks like _______________
After fix:  GC pattern looks like _______________
```

---

## Part F — Heap vs Stack Memory

Look at this code:

```java
void method() {
    byte[] bigArray = new byte[1_000_000]; // 1MB
    // bigArray goes out of scope here
}
```

**Predict:** Where does `bigArray` live? Heap or stack?
**Predict:** What happens to it after `method()` returns?
**Predict:** Does the memory get freed immediately? Or does it wait for GC?

---

## Interview Questions

1. What is the Java heap? Who manages it?
It is a memory location where it stores the actual objects while the references are stored in the stack, ideally when the stack is popped out it should clear the references so that memory is GC collected otherwise that much memory lives forever and GC can't reclaim it. 
2. What is the difference between `-Xms` and `-Xmx`?
for my understanding and preparation knowing all these commands is not that mandatory but yeah it would help to know them when debugging this JVM level errors, it is related to allocation fixed heap memory to JVM
3. What is a memory leak in Java? Can it happen even though Java has GC?
memory leak in Java or any language is the object occupying memory that is no longer in a actual use but is referenced from somewhere and is reachable still so GC can't reclaim it
4. What is a heap dump and when would you use one in production?
When the OOM occurs JVM is out of heap there usually is a reason behind it something leaked extensive amount of memory in heap and it never got collected. heap dump healps diagnose those and understand the memory leak

Add one detail: a heap dump is a snapshot of everything in the heap at that moment — every object, its size, and what's referencing it. Tools like VisualVM or Eclipse MAT read .hprof files and show you the biggest retained objects — that's how you find the leak.

5. If GC is running every few milliseconds, what does that tell you about the application?
My answer: If GC is running every few millisecond first of all it is also occupying some memory resources and an internal thread (my guess) plus it also tells that JVM is highly optimistic about its heap and continuously checks if something could be collected

Correction: Your answer is off. It tells you the application is allocating memory extremely fast and the GC can barely keep up. The GC isn't "checking optimistically" — it's being forced to run constantly because the heap is near full. In production this is called GC pressure and it causes latency spikes because GC pauses stop your threads.


6. `OutOfMemoryError: Java heap space` vs `OutOfMemoryError: GC overhead limit exceeded` —
 what's the difference?
 Java heap space means the JVM heap space is full no more objects could be collected, GC overhead limit exceeded means GC's allocated memory space got full (or I'm not sure)

 The JVM threw this because GC was spending more than 98% of CPU time doing GC but recovering less than 2% of heap. The JVM essentially says: "I'm working constantly and accomplishing nothing — I give up." You saw this pattern in your log — GC ran 54 times and reclaimed 0 bytes.


Exactly right. Lock it in:

GC overhead limit exceeded =
  GC thread consuming >98% CPU
  recovering <2% heap per cycle
  your application threads starved of CPU
  JVM gives up → throws OOM

The heap isn't "full" yet when this triggers — it's that the JVM is spending all its time trying to free memory and failing. Your app threads can't make progress. The JVM decides it's better to crash than to limp along uselessly.

Now answer the follow-up I asked:

If GC is running every few ms and your API has 99th percentile latency of 500ms, what's likely causing it?

One sentence answer.

8:29 PM
9s
•
Claude Sonnet 4.6 • 3.3 credits