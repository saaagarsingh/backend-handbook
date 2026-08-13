# Lab 08 — Bytecode Reverse Engineering: Read javap Like a Senior Engineer

## What You're Exploring

You already ran `javap -c Main` in Chapter 1.
Now you'll read bytecode for non-trivial code and reconstruct the original Java.

**Why?**
- Debugging production issues from bytecode (when source isn't available)
- Understanding what Java features ACTUALLY compile to
- Understanding performance implications (e.g., does string concat allocate objects?)
- Reading lambda bytecode to understand what the compiler generates

---

## Part A — Reconstruct Java from Bytecode

Below are 5 bytecode snippets. For each one, write the Java source code that produced it.

Do NOT compile and check first. Make your best attempt at reconstruction.

---

### Snippet 1 — A simple conditional

```
0: iload_1
1: ifle          11
4: iload_1
5: iload_2
6: iadd
7: istore_3
8: goto          15
11: iload_1
12: iload_2
13: isub
14: istore_3
15: iload_3
16: ireturn
```

**Method signature:** `static int mystery1(int a, int b)`

```
YOUR RECONSTRUCTION:
static int mystery1(int a, int b) {
    // write your Java here
}
```

---

### Snippet 2 — Object creation

```
0: new           #2   // class StringBuilder
3: dup
4: invokespecial #3   // Method StringBuilder."<init>":()V
7: astore_1
8: aload_1
9: ldc           #4   // String "Hello, "
11: invokevirtual #5  // Method StringBuilder.append:(Ljava/lang/String;)Ljava/lang/StringBuilder;
14: aload_0
15: invokevirtual #6  // Method StringBuilder.append:(Ljava/lang/String;)Ljava/lang/StringBuilder;
18: invokevirtual #7  // Method StringBuilder.toString:()Ljava/lang/String;
21: areturn
```

**Method signature:** `static String mystery2(String name)`

```
YOUR RECONSTRUCTION: _______________________________________________
```

---

### Snippet 3 — A loop

```
0: iconst_0
1: istore_1
2: iconst_0
3: istore_2
4: iload_2
5: iload_0
6: if_icmpge     19
9: iload_1
10: iload_2
11: iadd
12: istore_1
13: iinc          2, 1
16: goto          4
19: iload_1
20: ireturn
```

**Method signature:** `static int mystery3(int n)`

```
YOUR RECONSTRUCTION: _______________________________________________
```

---

### Snippet 4 — Exception handling

```
0:  aload_0
1:  invokevirtual #2  // Method Integer.parseInt:(Ljava/lang/String;)I
4:  ireturn
5:  astore_1
6:  iconst_m1
7:  ireturn

Exception table:
   from    to  target type
     0     4     5   Class java/lang/NumberFormatException
```

**Method signature:** `static int mystery4(String s)`

```
YOUR RECONSTRUCTION: _______________________________________________
```

---

### Snippet 5 — A lambda (interesting!)

```java
// This is what your SOURCE looks like:
List<String> names = List.of("Alice", "Bob", "Charlie");
names.stream()
     .filter(s -> s.length() > 4)
     .map(String::toUpperCase)
     .forEach(System.out::println);
```

**YOUR TASK:**
Compile this (add it to a class), then run:
```bash
javap -c -p BytecodeReverseEngineer
```

**Observe:**
- How many methods are in the compiled class?
- The lambda `s -> s.length() > 4` — what method does the compiler generate for it?
- What is `invokedynamic`?

This is where Java gets interesting: the compiler generates synthetic methods for lambdas.

---

## Part B — javap Full Deep-Dive

Compile `BytecodeReverseEngineer.java` and run:

```bash
# Basic bytecode
javap -c BytecodeReverseEngineer

# With constants and line numbers  
javap -verbose BytecodeReverseEngineer

# Include private methods (see lambda synthetics)
javap -c -p BytecodeReverseEngineer

# Show line number table (maps bytecode → source lines)
javap -l BytecodeReverseEngineer
```

Look at the **constant pool** in `-verbose` output.
This is where all string literals, class references, and method signatures live.

---

## Part C — String Concatenation Surprise

What does `"Hello " + name + "!"` compile to?

Write the code and decompile it. Then answer:
- Before Java 9: it used `StringBuilder`. How many objects were created?
- After Java 9: it uses `invokedynamic StringConcatFactory`. Why is this faster?

---

## Interview Questions

1. What is the operand stack? How does `iadd` work?
2. What is `invokespecial` vs `invokevirtual` vs `invokestatic` vs `invokedynamic`?
3. What does `dup` do? When is it needed?
4. What is the exception table in bytecode?
5. Why does `s -> s.length() > 4` compile to a separate method? What annotation does it get?
