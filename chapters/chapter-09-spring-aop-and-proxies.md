# Chapter 9 — Spring AOP + Proxies

> **Goal:** Understand exactly how Spring intercepts method calls without touching
> your code — from the raw Java proxy API, through CGLIB, to the Spring AOP model,
> `@Transactional`, `@Async`, `@Cacheable`, and every production failure that
> comes from misunderstanding the proxy model.

---

## 9.1 — The Problem: Cross-Cutting Concerns

Consider a typical service class:

```java
public class OrderService {

    public Order placeOrder(OrderRequest request) {
        // Want to log entry
        // Want to start a transaction
        // Want to check security
        // Want to measure execution time
        // --- ACTUAL BUSINESS LOGIC ---
        Order order = createOrder(request);
        inventoryService.reserve(order);
        paymentService.charge(order);
        // --- END BUSINESS LOGIC ---
        // Want to commit transaction
        // Want to log exit + duration
        return order;
    }
}
```

If you add logging, transactions, and security manually to every method:

```
100 service methods × 5 cross-cutting concerns = 500 places to maintain
Change the logging format → update 100 methods
```

**Cross-cutting concerns** are features that span many classes without being the core responsibility of any one class:
- Logging
- Transaction management
- Security (authorization checks)
- Caching
- Performance monitoring
- Retry logic
- Rate limiting

**AOP** (Aspect-Oriented Programming) is the solution: declare the concern once, apply it to many methods automatically.

---

## 9.2 — The Proxy Pattern

Before Spring AOP, understand the foundational pattern:

```java
// Target: the real object
public class OrderService {
    public Order placeOrder(OrderRequest request) {
        return createOrder(request);
    }
}

// Proxy: wraps the target, adds behavior
public class LoggingOrderServiceProxy extends OrderService {
    private final OrderService target;

    public LoggingOrderServiceProxy(OrderService target) {
        this.target = target;
    }

    @Override
    public Order placeOrder(OrderRequest request) {
        System.out.println("Entering placeOrder");
        long start = System.currentTimeMillis();
        try {
            Order result = target.placeOrder(request);  // delegate to real object
            System.out.println("placeOrder took " + (System.currentTimeMillis() - start) + "ms");
            return result;
        } catch (Exception e) {
            System.out.println("placeOrder failed: " + e.getMessage());
            throw e;
        }
    }
}
```

The caller holds a reference to the proxy. The proxy delegates to the target. The caller never knows.

```
Caller → Proxy → Target
         [logs]   [real logic]
```

The problem: writing a proxy class for every service × every concern is the same maintenance nightmare. The solution: **generate proxies dynamically at runtime**.

---

## 9.3 — JDK Dynamic Proxies

Java has built-in support for generating proxy classes at runtime — no source code, no compilation.

### The API

```java
Object proxy = Proxy.newProxyInstance(
    ClassLoader classLoader,
    Class<?>[] interfaces,      // proxy implements these interfaces
    InvocationHandler handler   // handles all method calls
);
```

The generated proxy implements all listed interfaces. Every method call is routed to `InvocationHandler.invoke()`.

### Building a JDK Dynamic Proxy

```java
import java.lang.reflect.*;

public class JdkProxyDemo {

    // Interface (required for JDK proxy)
    interface OrderService {
        Order placeOrder(OrderRequest req);
        Order getOrder(Long id);
    }

    // Real implementation
    static class OrderServiceImpl implements OrderService {
        public Order placeOrder(OrderRequest req) {
            System.out.println("  [real] placeOrder");
            return new Order();
        }
        public Order getOrder(Long id) {
            System.out.println("  [real] getOrder: " + id);
            return new Order();
        }
    }

    // InvocationHandler: intercepts ALL method calls
    static class LoggingInvocationHandler implements InvocationHandler {
        private final Object target;

        LoggingInvocationHandler(Object target) {
            this.target = target;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args)
            throws Throwable {

            System.out.println("[proxy] Before: " + method.getName());
            long start = System.nanoTime();

            Object result = method.invoke(target, args);  // call real method

            long elapsed = System.nanoTime() - start;
            System.out.println("[proxy] After: " + method.getName()
                + " (" + elapsed / 1_000_000 + "ms)");

            return result;
        }
    }

    public static void main(String[] args) {
        OrderService real  = new OrderServiceImpl();
        OrderService proxy = (OrderService) Proxy.newProxyInstance(
            real.getClass().getClassLoader(),
            new Class[]{ OrderService.class },
            new LoggingInvocationHandler(real)
        );

        proxy.placeOrder(new OrderRequest());
        // Output:
        // [proxy] Before: placeOrder
        //   [real] placeOrder
        // [proxy] After: placeOrder (0ms)
    }
}
```

### What the JVM Generates

At runtime, Java generates a class approximately like this:

```java
// Generated class (conceptually):
public final class $Proxy0 extends Proxy implements OrderService {

    private static Method m1; // placeOrder
    private static Method m2; // getOrder

    static {
        m1 = OrderService.class.getMethod("placeOrder", OrderRequest.class);
        m2 = OrderService.class.getMethod("getOrder", Long.class);
    }

    public $Proxy0(InvocationHandler h) { super(h); }

    @Override
    public Order placeOrder(OrderRequest req) {
        return (Order) h.invoke(this, m1, new Object[]{req});
    }

    @Override
    public Order getOrder(Long id) {
        return (Order) h.invoke(this, m2, new Object[]{id});
    }
}
```

Every method in the interface → forwarded to `InvocationHandler.invoke()`. The handler has full control: log, time, wrap in transaction, check authorization, call the real method, or not.

### JDK Proxy Limitation

**JDK proxies only work with interfaces.** The generated proxy extends `java.lang.reflect.Proxy` (which extends `Object`) and can only implement interfaces (Java has single inheritance). If your class doesn't implement an interface, JDK proxy cannot proxy it.

---

## 9.4 — CGLIB: Subclass-Based Proxies

CGLIB (Code Generation Library) generates a **subclass** of the target class at runtime. No interface required.

```
JDK Proxy:
  Target implements Interface
  Proxy implements Interface, delegates to Target via InvocationHandler

CGLIB Proxy:
  Target is any class
  Proxy EXTENDS Target (overrides all non-final methods)
  Proxy adds interceptor logic, then calls super.method()
```

### How CGLIB Works

```java
// CGLIB conceptually generates:
public class OrderService$$EnhancerByCGLIB extends OrderService {

    private MethodInterceptor interceptor;

    @Override
    public Order placeOrder(OrderRequest req) {
        // Run interceptor logic (before advice)
        MethodProxy proxy = ...; // CGLIB MethodProxy
        return (Order) interceptor.intercept(this, placeOrderMethod, new Object[]{req}, proxy);
    }
}
```

The interceptor's `proceed()` call invokes `super.placeOrder(req)` — the original code.

### CGLIB Limitations

1. **Cannot proxy `final` classes** — can't subclass them (Spring throws `IllegalArgumentException`)
2. **Cannot proxy `final` methods** — can't override them, so they're NOT intercepted (silent bug!)
3. **Requires no-arg constructor** (historically — Spring 4+ uses Objenesis to bypass this)
4. Generated subclass has same class hierarchy, but `instanceof` gives different results

```java
OrderService real  = new OrderService();
OrderService proxy = cglib.createProxy(real);

System.out.println(proxy instanceof OrderService); // true (subclass IS-A OrderService)
System.out.println(proxy.getClass());  // OrderService$$EnhancerBySpringCGLIB$$abc123
```

---

## 9.5 — JDK Proxy vs CGLIB: Spring's Decision

```
When Spring creates a proxy for a bean:

Does the bean's class implement at least one interface?
    YES → Use JDK Dynamic Proxy by default
          (proxy implements the same interfaces)
    NO  → Use CGLIB
          (proxy subclasses the bean's class)

Force CGLIB even with interface:
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    or spring.aop.proxy-target-class=true (Spring Boot default since 2.0)
```

Spring Boot sets `proxyTargetClass=true` by default since 2.x — CGLIB is used for everything. This avoids a subtle bug where injecting `@Service` by class (not interface) would fail with JDK proxy.

### The Injection Type Matters

```java
// With JDK proxy (default pre-Spring Boot 2):
@Autowired
private OrderServiceImpl orderService;  // FAILS — proxy is JDK, not OrderServiceImpl

@Autowired
private OrderService orderService;  // WORKS — proxy implements OrderService interface

// With CGLIB proxy (Spring Boot 2+ default):
@Autowired
private OrderServiceImpl orderService;  // WORKS — proxy IS-A OrderServiceImpl (subclass)
@Autowired
private OrderService orderService;  // ALSO WORKS
```

---

## 9.6 — AOP Terminology

```
┌─────────────────────────────────────────────────────────────────────┐
│  AOP Vocabulary                                                     │
│                                                                     │
│  Join Point    — A specific point in program execution where an     │
│                  aspect can be plugged in.                          │
│                  In Spring AOP: always a METHOD EXECUTION.          │
│                  (AspectJ supports field access, exception throw,   │
│                   constructor execution too — Spring doesn't)       │
│                                                                     │
│  Pointcut      — A predicate that matches join points.             │
│                  "Which methods should this aspect apply to?"       │
│                  e.g., "all methods in com.example.service"         │
│                  e.g., "all @Transactional methods"                 │
│                                                                     │
│  Advice        — The code that runs at matched join points.        │
│                  "WHAT to do at those methods"                      │
│                  Types: @Before, @After, @AfterReturning,           │
│                         @AfterThrowing, @Around                    │
│                                                                     │
│  Aspect        — The module combining pointcut + advice.            │
│                  @Aspect class in Spring                            │
│                                                                     │
│  Target        — The real object being proxied.                    │
│                  Your @Service class.                               │
│                                                                     │
│  Proxy         — The generated object wrapping the target.         │
│                  What callers actually hold a reference to.         │
│                                                                     │
│  Weaving       — The process of linking aspects to target objects. │
│                  Spring: runtime weaving (proxy creation at startup)│
│                  AspectJ: compile-time or load-time weaving         │
└─────────────────────────────────────────────────────────────────────┘
```

---

## 9.7 — Pointcut Expressions

Spring uses AspectJ pointcut expression language.

### Execution Pointcut (Most Common)

```java
// Syntax: execution([modifier] return-type [class].method(params) [throws])

// All public methods in any class:
execution(public * *(..))

// All methods in com.example.service package:
execution(* com.example.service.*.*(..))

// All methods in com.example.service and sub-packages:
execution(* com.example.service..*.*(..))

// Specific method in specific class:
execution(* com.example.service.OrderService.placeOrder(..))

// Methods with specific return type:
execution(Order com.example.service.*.*(..))

// Methods with specific first parameter:
execution(* com.example.service.*.*(OrderRequest, ..))
```

### Annotation-Based Pointcut (Preferred for Spring)

```java
// All methods annotated with @Transactional:
@annotation(org.springframework.transaction.annotation.Transactional)

// All methods in classes annotated with @Transactional:
@within(org.springframework.transaction.annotation.Transactional)

// All methods in @Service classes:
@within(org.springframework.stereotype.Service)
```

### Combining Pointcuts

```java
// AND:
execution(* com.example.service.*.*(..)) && @annotation(Loggable)

// OR:
execution(* com.example.service.*.*(..)) || execution(* com.example.web.*.*(..))

// NOT:
!execution(* com.example.service.*.get*(..))
```

---

## 9.8 — Advice Types

### `@Before`

```java
@Aspect
@Component
public class SecurityAspect {

    @Before("execution(* com.example.service.*.*(..))")
    public void checkSecurity(JoinPoint joinPoint) {
        String methodName = joinPoint.getSignature().getName();
        Object[] args = joinPoint.getArgs();

        SecurityContext ctx = SecurityContextHolder.getContext();
        if (ctx.getAuthentication() == null) {
            throw new UnauthorizedException("Not authenticated");
        }
        log.debug("Security check passed for: {}", methodName);
        // Method proceeds if no exception thrown
    }
}
```

- Runs BEFORE the target method
- Can throw exception to prevent the method from running
- Cannot change the return value or method arguments

### `@AfterReturning`

```java
@Aspect
@Component
public class AuditAspect {

    @AfterReturning(
        pointcut = "execution(* com.example.service.OrderService.placeOrder(..))",
        returning = "result"  // bind return value
    )
    public void auditOrder(JoinPoint jp, Order result) {
        auditLog.record("Order created: " + result.getId());
        // Only runs on SUCCESSFUL return (no exception)
    }
}
```

- Runs AFTER successful completion
- Can access the return value
- Cannot change the return value (use `@Around` for that)
- Does NOT run if method throws exception

### `@AfterThrowing`

```java
@Aspect
@Component
public class ErrorAspect {

    @AfterThrowing(
        pointcut = "execution(* com.example.service.*.*(..))",
        throwing = "ex"  // bind the exception
    )
    public void handleException(JoinPoint jp, Exception ex) {
        log.error("Exception in {}.{}: {}",
            jp.getTarget().getClass().getSimpleName(),
            jp.getSignature().getName(),
            ex.getMessage());
        // Cannot suppress the exception (re-thrown automatically)
    }
}
```

- Runs ONLY when method throws a matching exception
- Cannot suppress the exception
- Can throw a different exception

### `@After` (Finally)

```java
@After("execution(* com.example.service.*.*(..))")
public void cleanup(JoinPoint jp) {
    // Runs REGARDLESS of success or exception (like finally {})
    // Cannot access return value or exception
    MDC.clear();
}
```

### `@Around` (Most Powerful)

```java
@Aspect
@Component
public class TimingAspect {

    @Around("execution(* com.example.service.*.*(..))")
    public Object measureTime(ProceedingJoinPoint pjp) throws Throwable {
        String method = pjp.getSignature().toShortString();
        long start = System.currentTimeMillis();

        try {
            Object result = pjp.proceed();  // call the real method
            // Can modify result here:
            // return transform(result);
            return result;

        } catch (Exception e) {
            // Can suppress or translate exception:
            log.error("Method failed: {}", method, e);
            throw e;  // re-throw or return a default value

        } finally {
            long elapsed = System.currentTimeMillis() - start;
            log.info("{} executed in {}ms", method, elapsed);
        }
    }
}
```

`@Around` can:
- Run code before AND after
- Access and modify arguments (`pjp.getArgs()`)
- Access and modify the return value
- Suppress or translate exceptions
- **Not call `pjp.proceed()`** — skip the real method entirely (useful for caching)
- Call `pjp.proceed(newArgs)` — change the arguments

---

## 9.9 — Full Aspect Example: Retry Logic

```java
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Retryable {
    int maxAttempts() default 3;
    Class<? extends Exception>[] on() default {Exception.class};
}

@Aspect
@Component
public class RetryAspect {

    @Around("@annotation(retryable)")  // binds the annotation instance
    public Object retry(ProceedingJoinPoint pjp, Retryable retryable) throws Throwable {
        int maxAttempts = retryable.maxAttempts();
        Class<? extends Exception>[] retryOn = retryable.on();

        Throwable lastException = null;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return pjp.proceed();  // try the method

            } catch (Throwable e) {
                lastException = e;

                boolean shouldRetry = Arrays.stream(retryOn)
                    .anyMatch(ex -> ex.isInstance(e));

                if (!shouldRetry || attempt == maxAttempts) {
                    throw e;
                }

                log.warn("Attempt {}/{} failed for {}: {}",
                    attempt, maxAttempts,
                    pjp.getSignature().getName(), e.getMessage());

                // Exponential backoff:
                Thread.sleep(100L * (1L << (attempt - 1)));
            }
        }
        throw lastException;
    }
}

// Usage:
@Retryable(maxAttempts = 3, on = {TransientDataAccessException.class})
public Order placeOrder(OrderRequest request) { ... }
```

---

## 9.10 — How Spring Creates AOP Proxies

This connects Chapter 8's bean lifecycle to AOP:

```
Bean creation pipeline (from Chapter 8):
    ...
    │
    ▼
Step 6d: BeanPostProcessor.postProcessAfterInitialization()

AnnotationAwareAspectJAutoProxyCreator runs:
    │
    ▼
For this bean: does any Advisor/Aspect match it?
    │
    ├── Collects all @Aspect beans
    ├── For each aspect: evaluates pointcut against this bean's methods
    │
    ├── No matching advisors? → Return the bean AS-IS (no proxy!)
    │
    └── Matching advisors found?
        │
        ├── Bean implements interface AND proxyTargetClass=false?
        │   → Create JDK dynamic proxy
        │
        └── No interface OR proxyTargetClass=true (Spring Boot default)?
            → Create CGLIB proxy (subclass)
        │
        ▼
    Proxy wraps the bean with all matching advisors
    Container stores the PROXY (not the original bean)
    All subsequent injections receive the proxy
```

**This is why `@Transactional` works** — the stored bean is actually a proxy. Every call from outside goes through the proxy → the advice runs → the real method executes.

---

## 9.11 — The Self-Invocation Problem (The Most Important AOP Trap)

This is the most common AOP misunderstanding in production Spring code.

### The Setup

```java
@Service
public class OrderService {

    public void placeOrder(OrderRequest request) {
        // ...business logic...
        processPayment(request);  // calls SELF
    }

    @Transactional
    public void processPayment(OrderRequest request) {
        // Expects a transaction. Does it get one?
    }
}
```

### What Actually Happens

```
Caller → Proxy.placeOrder()
              │
              ▼
         (no @Transactional on placeOrder → no transaction advice)
              │
              ▼
         Real OrderService.placeOrder()    ← executing inside real object
              │
              │  this.processPayment()     ← calls SELF (this reference)
              ▼
         Real OrderService.processPayment()
              │
              └── NO TRANSACTION! Called directly on 'this', not via proxy.
```

```
What callers see:                   What's really happening:
┌───────────────────────────────────────────────────────┐
│ caller → [Proxy]  → [Real OrderService]               │
│           ↑ advice runs    ↑ this.processPayment()    │
│           here             bypasses the proxy!        │
└───────────────────────────────────────────────────────┘
```

The proxy only intercepts calls that enter FROM OUTSIDE the object. Internal `this.method()` calls go directly to the real object, bypassing the proxy entirely.

### Fixes

**Fix 1: Move the method to a different bean (best)**

```java
@Service
public class OrderService {
    @Autowired
    private PaymentService paymentService;  // separate bean!

    public void placeOrder(OrderRequest request) {
        paymentService.processPayment(request);  // goes through proxy ✓
    }
}

@Service
public class PaymentService {
    @Transactional
    public void processPayment(OrderRequest request) { ... }
}
```

**Fix 2: Inject self (ugly but works)**

```java
@Service
public class OrderService {
    @Autowired
    @Lazy  // prevents circular dependency
    private OrderService self;  // inject OWN proxy

    public void placeOrder(OrderRequest request) {
        self.processPayment(request);  // goes through proxy ✓
    }

    @Transactional
    public void processPayment(OrderRequest request) { ... }
}
```

**Fix 3: AopContext (framework-coupled)**

```java
@EnableAspectJAutoProxy(exposeProxy = true)  // must enable

public void placeOrder(OrderRequest request) {
    OrderService proxy = (OrderService) AopContext.currentProxy();
    proxy.processPayment(request);  // via proxy ✓
}
```

**Fix 4: Use AspectJ weaving (not proxy-based — works everywhere)**

Compile-time or load-time weaving with full AspectJ. `@Transactional` works even on private methods and self-calls. But: more complex setup.

---

## 9.12 — `@Transactional` Deep Dive

`@Transactional` is the most important Spring AOP annotation. Understanding exactly what the proxy does is critical.

### What the `@Transactional` Proxy Does

```java
// What you write:
@Transactional
public void transferFunds(Long fromId, Long toId, BigDecimal amount) {
    accountRepository.debit(fromId, amount);
    accountRepository.credit(toId, amount);
}

// What the proxy actually executes:
public void transferFunds(Long fromId, Long toId, BigDecimal amount) {

    // 1. Get or create transaction:
    TransactionStatus status = transactionManager.getTransaction(transactionDefinition);
    // This: gets a Connection from HikariCP pool
    //       sets Connection.setAutoCommit(false)
    //       binds Connection to current thread (ThreadLocal)

    try {
        // 2. Call the real method:
        target.transferFunds(fromId, toId, amount);

        // 3. Commit:
        transactionManager.commit(status);
        // This: calls Connection.commit()
        //       returns Connection to pool
        //       removes from ThreadLocal

    } catch (RuntimeException | Error e) {
        // 4. Rollback on unchecked exception:
        transactionManager.rollback(status);
        // This: calls Connection.rollback()
        //       returns Connection to pool
        throw e;
    }
    // Note: checked exceptions do NOT trigger rollback by default!
}
```

### Transaction Connection Binding (ThreadLocal)

```
Thread 1: @Transactional method starts
    │
    │ TransactionSynchronizationManager.bindResource(dataSource, connectionHolder)
    │ (stores Connection in ThreadLocal<Map>)
    ▼
Thread 1: Repository method called
    │
    │ JdbcTemplate.getConnection() → checks ThreadLocal → finds bound Connection
    │ (uses the SAME connection as the transaction)
    ▼
Thread 1: Another repository method called
    │
    │ Same Connection → same transaction → atomicity guaranteed
    ▼
Thread 1: @Transactional method returns
    │
    │ commit() → release Connection
    │ TransactionSynchronizationManager.unbindResource()
```

This is why all repository calls within one `@Transactional` method participate in the same transaction — they all get the same `Connection` from the `ThreadLocal`.

### `@Transactional` Attributes

```java
@Transactional(
    propagation  = Propagation.REQUIRED,   // default
    isolation    = Isolation.DEFAULT,       // use DB default
    timeout      = 30,                      // seconds (-1 = no timeout)
    readOnly     = false,                   // hint to DB for optimization
    rollbackFor  = {Exception.class},       // also rollback on checked exceptions
    noRollbackFor = {NotFoundException.class} // don't rollback for this
)
```

### Propagation Behaviors (Full Reference)

```
REQUIRED (default):
  If transaction exists → JOIN it (same Connection, same commit/rollback)
  If no transaction → CREATE a new one
  → 90% of cases

REQUIRES_NEW:
  ALWAYS create a new independent transaction
  Suspends any existing transaction
  Inner commits/rolls back independently of outer
  Use case: audit logging (must persist even if outer rolls back)

NESTED:
  If transaction exists → create a SAVEPOINT (nested rollback possible)
  If no transaction → create new (like REQUIRED)
  Inner rollback → rollback to savepoint, outer can still commit
  Outer rollback → rolls back inner too
  Use case: partial failure tolerance

SUPPORTS:
  If transaction exists → join it
  If no transaction → run non-transactionally
  Use case: read methods that work both ways

NOT_SUPPORTED:
  ALWAYS run non-transactionally
  Suspends existing transaction if present

MANDATORY:
  Must run within an existing transaction
  Throws IllegalTransactionStateException if no transaction
  Use case: methods that must always be called transactionally

NEVER:
  Must NOT run within a transaction
  Throws IllegalTransactionStateException if transaction exists
```

### Propagation Illustrated: REQUIRED vs REQUIRES_NEW

```
REQUIRED — One transaction:

Outer @Transactional(REQUIRED)
    │ tx starts
    ├── repo1.save() ─────────────────┐
    │                                 │ same connection
    ├── inner.doWork() ──►            │ same tx
    │     @Transactional(REQUIRED)    │
    │     joins existing tx ──────────┤
    │                                 │
    └── repo2.save() ─────────────────┘
    commit (all or nothing)


REQUIRES_NEW — Two independent transactions:

Outer @Transactional(REQUIRES_NEW)
    │ tx1 starts (Connection A)
    ├── repo1.save() using Connection A
    │
    ├── auditService.log() ──►
    │     @Transactional(REQUIRES_NEW)
    │     tx1 SUSPENDED
    │     tx2 starts (Connection B)
    │     auditLog.insert() using Connection B
    │     tx2 COMMITTED immediately ← audit persisted regardless
    │     tx1 RESUMED
    │
    ├── repo2.save() using Connection A
    └── tx1 committed or rolled back
        (audit already committed — separate)
```

### Rollback Rules: The Checked Exception Trap

```java
@Transactional
public void processOrder(Order order) throws OrderException {
    orderRepository.save(order);
    if (order.isInvalid()) {
        throw new OrderException("Invalid order");  // checked exception!
    }
}
```

**By default, `@Transactional` only rolls back for `RuntimeException` and `Error`.** Checked exceptions (`OrderException extends Exception`) do NOT trigger a rollback. The transaction **commits** even though an exception was thrown.

```java
// Fix:
@Transactional(rollbackFor = Exception.class)  // rollback for ALL exceptions
public void processOrder(Order order) throws OrderException { ... }

// Or make OrderException a RuntimeException:
public class OrderException extends RuntimeException { ... }
```

### `readOnly = true`

```java
@Transactional(readOnly = true)
public List<Order> getOrders(Long userId) {
    return orderRepository.findByUserId(userId);
}
```

Effects:
- **Hibernate:** skips dirty checking (no need to detect changes → faster)
- **Database:** some DBs route to read replicas automatically
- **JDBC:** `Connection.setReadOnly(true)` — hint to driver
- **No writes allowed** — doesn't prevent writes at API level but signals intent

---

## 9.13 — `@Async` Proxy

```java
@Service
public class NotificationService {

    @Async  // Run on a separate thread
    public void sendEmail(String to, String message) {
        // This executes on Spring's task executor thread pool
        emailClient.send(to, message);
    }

    @Async
    public CompletableFuture<String> fetchRemoteData(String url) {
        String result = httpClient.get(url);
        return CompletableFuture.completedFuture(result);
    }
}
```

### How `@Async` Works

```
Caller thread                    Async thread pool
────────────                     ─────────────────
proxy.sendEmail(to, msg)
    │
    ▼
@Async proxy intercepts:
    │
    ├── Wrap method call as Callable
    ├── Submit to TaskExecutor (thread pool)
    │     ─────────────────────────────► Thread executes sendEmail
    └── Return immediately (void or CompletableFuture)

Caller continues while email sends asynchronously
```

`@Async` requires `@EnableAsync` on a configuration class.

The default executor is `SimpleAsyncTaskExecutor` — **creates a new thread per task, no pooling!** Always configure a proper `ThreadPoolTaskExecutor`:

```java
@Configuration
@EnableAsync
public class AsyncConfig implements AsyncConfigurer {

    @Override
    public Executor getAsyncExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(20);
        executor.setQueueCapacity(100);
        executor.setThreadNamePrefix("async-");
        executor.setRejectedExecutionHandler(new CallerRunsPolicy());
        executor.initialize();
        return executor;
    }

    @Override
    public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
        return (ex, method, params) ->
            log.error("Async exception in {}: {}", method.getName(), ex.getMessage(), ex);
    }
}
```

### `@Async` Traps

```
Trap 1: Self-invocation (same as @Transactional)
  this.sendEmail() → bypasses proxy → runs synchronously

Trap 2: void return — exceptions are SWALLOWED by default
  Must configure AsyncUncaughtExceptionHandler

Trap 3: CompletableFuture exceptions
  Must handle in the CompletableFuture pipeline (.exceptionally())

Trap 4: SecurityContext not propagated by default
  Spring Security's SecurityContext is ThreadLocal
  New thread has no SecurityContext
  Fix: SecurityContextHolder.MODE_INHERITABLETHREADLOCAL or DelegatingSecurityContextExecutor

Trap 5: Transaction NOT propagated to async threads
  @Transactional @Async method: transaction is on the ASYNC thread
  Not the caller's transaction (different Connection)
```

---

## 9.14 — `@Cacheable` Proxy

```java
@Service
public class ProductService {

    @Cacheable(
        cacheNames = "products",
        key = "#id",
        condition = "#id > 0",
        unless = "#result == null"
    )
    public Product getProduct(Long id) {
        return productRepository.findById(id).orElse(null);
        // Only called if cache MISS
    }

    @CachePut(cacheNames = "products", key = "#result.id")
    public Product updateProduct(Product product) {
        Product saved = productRepository.save(product);
        return saved; // cache updated with new value
    }

    @CacheEvict(cacheNames = "products", key = "#id")
    public void deleteProduct(Long id) {
        productRepository.deleteById(id);
        // Cache entry removed after method completes
    }

    @CacheEvict(cacheNames = "products", allEntries = true)
    @Scheduled(fixedDelay = 3600000) // every hour
    public void clearProductCache() { }
}
```

### How `@Cacheable` Works (Proxy)

```
proxy.getProduct(42L)
    │
    ▼
CachingInterceptor:
    │
    ├── Generate cache key: "42"
    ├── Look up in cache ("products", key="42")
    │
    ├── Cache HIT? → return cached value immediately
    │               (real method NOT called)
    │
    └── Cache MISS? → call target.getProduct(42L)
                      cache the result ("products", "42" → Product)
                      return result
```

### Cache Key Generation

```java
// Default: all parameters combined
@Cacheable("products")
Product getProduct(Long id)  // key = id

@Cacheable("products")
List<Product> search(String category, int page, int size)
// key = SimpleKey(category, page, size) — all params

// Custom SpEL key:
@Cacheable(value = "products", key = "#category + ':' + #page")
List<Product> search(String category, int page, int size)

// Custom KeyGenerator bean:
@Cacheable(value = "products", keyGenerator = "myKeyGenerator")
```

### Cache Storage Options

```java
// application.yml
spring:
  cache:
    type: redis      # Redis (distributed)
    # or: caffeine  # Caffeine (in-memory, local)
    # or: simple    # ConcurrentHashMap (default, in-memory)
    # or: jcache    # JSR-107 cache providers
    # or: none      # disable caching
```

### `@Cacheable` Traps

```
Trap 1: Self-invocation
  this.getProduct() → bypasses proxy → no caching

Trap 2: Caching null values
  Method returns null → not cached (by default)
  Set unless = "#result != null" to explicitly handle

Trap 3: Mutable cached objects
  If cached object is mutable, callers can mutate the cached reference
  → cache corruption
  Fix: cache only immutable objects or return copies

Trap 4: Cache stampede (thundering herd)
  Cache expires → many requests arrive simultaneously → all miss
  → all hit the database → N × DB load at once
  Fix: probabilistic early expiration or request coalescing

Trap 5: @CachePut and @Cacheable on same method
  Makes no sense: @CachePut always executes and updates,
  @Cacheable skips execution on hit
```

---

## 9.15 — Advice Ordering

When multiple aspects match the same method, their order matters.

```java
@Aspect
@Order(1)  // Lower number = OUTER layer (runs first before, last after)
@Component
public class SecurityAspect { }

@Aspect
@Order(2)
@Component
public class TransactionAspect { }

@Aspect
@Order(3)  // Higher number = INNER layer (runs last before, first after)
@Component
public class LoggingAspect { }
```

```
Call enters:

Security (before) ──► Transaction (before) ──► Logging (before) ──► Real Method
                                                                          │
                                                                     (executes)
                                                                          │
Security (after) ◄── Transaction (after) ◄── Logging (after) ◄──────────┘

BEFORE advice: runs outer → inner (Order 1 first)
AFTER advice:  runs inner → outer (Order 3 first)
```

If Order is not specified, order is **undefined** (though Spring uses a consistent internal ordering for its own advisors: Security → Transaction → other).

---

## 9.16 — Spring AOP vs AspectJ

```
┌────────────────────────────────────────────────────────────────────┐
│                    Spring AOP vs AspectJ                           │
├─────────────────────┬──────────────────────────────────────────────┤
│ Feature             │ Spring AOP          │ AspectJ                │
├─────────────────────┼──────────────────────────────────────────────┤
│ Join point types    │ Method execution    │ Method, field, constructor, exception │
│ Weaving             │ Runtime (proxy)     │ Compile-time / load-time / runtime     │
│ Works on private    │ No                  │ Yes (compile-time)     │
│ Self-invocation     │ No (proxy-based)    │ Yes (bytecode modified) │
│ Performance         │ Proxy overhead      │ Zero overhead (woven into bytecode) │
│ Setup complexity    │ Zero (auto)         │ Build plugin / agent needed │
│ AspectJ language    │ Subset (annotation) │ Full                   │
└─────────────────────┴──────────────────────────────────────────────┘
```

Spring uses AspectJ's pointcut expression language and annotation format (`@Aspect`, `@Before`, `@Around`, etc.) but implements the weaving itself using proxies. You write AspectJ-style code but get proxy-based behavior.

For full AspectJ weaving, add `spring-aspects` and configure the AspectJ weaving agent or compiler plugin.

---

## 9.17 — Building a Proxy From Scratch (JDK)

```java
public class ProxyFactory {

    public static <T> T createLoggingProxy(T target, Class<T> iface) {
        return iface.cast(Proxy.newProxyInstance(
            target.getClass().getClassLoader(),
            new Class[]{ iface },
            new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method method, Object[] args)
                    throws Throwable {
                    System.out.println("[LOG] " + method.getName() + " called");
                    Object result = method.invoke(target, args);
                    System.out.println("[LOG] " + method.getName() + " returned: " + result);
                    return result;
                }
            }
        ));
    }

    public static <T> T createTimingProxy(T target, Class<T> iface) {
        return iface.cast(Proxy.newProxyInstance(
            target.getClass().getClassLoader(),
            new Class[]{ iface },
            (proxy, method, args) -> {
                long start = System.nanoTime();
                Object result = method.invoke(target, args);
                long ns = System.nanoTime() - start;
                System.out.printf("[TIMER] %s: %.2fms%n", method.getName(), ns / 1e6);
                return result;
            }
        ));
    }

    // Compose proxies (chain):
    public static <T> T createChainedProxy(T target, Class<T> iface) {
        T timed   = createTimingProxy(target, iface);
        T logged  = createLoggingProxy(timed, iface);  // outermost
        return logged;
    }
}

// Usage:
OrderService real   = new OrderServiceImpl();
OrderService proxy  = ProxyFactory.createChainedProxy(real, OrderService.class);
proxy.placeOrder(request);
// Output:
// [LOG] placeOrder called
// [TIMER] placeOrder: 12.34ms
// [LOG] placeOrder returned: Order{id=1}
```

This is conceptually what `AnnotationAwareAspectJAutoProxyCreator` does for every `@Aspect` bean.

---

## 9.18 — Detecting the Proxy

```java
@Autowired
private OrderService orderService;

// Check if it's a proxy:
System.out.println(AopUtils.isAopProxy(orderService));           // true
System.out.println(AopUtils.isJdkDynamicProxy(orderService));    // false (CGLIB default)
System.out.println(AopUtils.isCglibProxy(orderService));         // true
System.out.println(orderService.getClass().getName());
// com.example.service.OrderService$$EnhancerBySpringCGLIB$$abc12345

// Get the real target:
Object target = AopProxyUtils.ultimateTargetClass(orderService);
System.out.println(target.getName());  // com.example.service.OrderServiceImpl
```

---

## 9.19 — `@Transactional` Checklist

Use this to verify `@Transactional` will actually work:

```
✓ Method is PUBLIC (private methods not intercepted by proxy)
✓ Called from OUTSIDE the bean (not this.method() — self-invocation)
✓ @EnableTransactionManagement is present (auto-configured in Spring Boot)
✓ A PlatformTransactionManager bean exists (auto-configured for DataSource)
✓ rollbackFor includes any checked exceptions you want to roll back
✓ Propagation is correct for nested transaction scenarios
✓ Not declared on an interface method (the annotated class must be Spring-managed)
✓ The bean is managed by Spring (not created with new)
```

---

## 9.20 — Experiments To Run

### Experiment 1: Build and run JDK proxy

```java
public interface Calculator {
    int add(int a, int b);
}

Calculator real  = (a, b) -> a + b;
Calculator proxy = (Calculator) Proxy.newProxyInstance(
    Calculator.class.getClassLoader(),
    new Class[]{ Calculator.class },
    (p, method, args) -> {
        System.out.println("Before: " + method.getName() + Arrays.toString(args));
        Object result = method.invoke(real, args);
        System.out.println("After: result=" + result);
        return result;
    }
);

proxy.add(3, 4);
System.out.println(proxy.getClass().getName()); // $Proxy0
```

### Experiment 2: Prove self-invocation breaks @Transactional

```java
@Service
public class TestService {
    @Autowired JdbcTemplate jdbcTemplate;

    public void outer() {
        inner(); // self-invocation!
    }

    @Transactional
    public void inner() {
        jdbcTemplate.update("INSERT INTO test VALUES (1)");
        throw new RuntimeException("should rollback");
    }
}

// Call outer() — data IS committed (no transaction!)
// Call inner() directly from test — data IS rolled back (transaction works)
```

### Experiment 3: Observe CGLIB proxy class name

```java
@Autowired
private OrderService orderService;

System.out.println(orderService.getClass());
// class com.example.OrderService$$EnhancerBySpringCGLIB$$...

System.out.println(AopUtils.isCglibProxy(orderService)); // true
```

### Experiment 4: Aspect ordering

Create two `@Around` aspects with `@Order(1)` and `@Order(2)`. Both print before/after. Observe: `@Order(1)` wraps `@Order(2)` which wraps the real method — like onion layers.

### Experiment 5: @Transactional propagation

```java
@Transactional(propagation = Propagation.REQUIRES_NEW)
public void auditLog(String message) {
    auditRepo.save(message);
    // This commits independently
}

@Transactional
public void placeOrder(Order order) {
    orderRepo.save(order);
    auditService.auditLog("Order placed"); // REQUIRES_NEW → separate commit
    throw new RuntimeException("Order failed"); // rolls back orderRepo.save
    // But auditLog is already committed!
}
```

---

## 9.21 — Mental Model

```
Every Spring bean with @Transactional / @Async / @Cacheable / @Aspect applied
is actually a PROXY stored in the container:

Container stores:  Proxy ──wraps──► Real Bean

Call from outside: caller → Proxy.method() → intercepts → Real.method()
Call from inside:  this.method() → Real.method() (BYPASSES proxy)

JDK Proxy:   proxy implements same interfaces as target
             proxy = Proxy.newProxyInstance(interfaces, InvocationHandler)

CGLIB Proxy: proxy extends (subclasses) the target
             proxy = CGLIB.createEnhancedSubclass(target)
             final methods NOT intercepted
             final classes CANNOT be proxied

Spring Boot: CGLIB by default (proxyTargetClass=true)
             Always inject by class, not necessarily interface
```

---

## 9.22 — Important Rules

1. **`@Transactional` on private methods is silently ignored.** Proxy can't intercept.
2. **`this.method()` bypasses the proxy.** Self-invocation breaks all AOP.
3. **CGLIB cannot proxy `final` classes or intercept `final` methods.**
4. **`@Transactional` rolls back only on `RuntimeException` and `Error` by default.** Use `rollbackFor = Exception.class` for checked exceptions.
5. **`@Async` default executor creates a new thread per task.** Always configure `ThreadPoolTaskExecutor`.
6. **`@Async` exceptions on `void` methods are swallowed** unless `AsyncUncaughtExceptionHandler` is configured.
7. **`@Cacheable` does not cache by default if the method returns null.** Configure `unless` accordingly.
8. **Spring AOP only intercepts method execution.** Field access, constructors, and static methods are NOT interceptable.
9. **Advice ordering: `@Order(1)` is the outermost wrapper.** Its `@Before` runs first; its `@After` runs last.
10. **`pjp.proceed()` must be called in `@Around` advice** to invoke the real method. Not calling it skips the method.
11. **Spring Security's `SecurityContext` is ThreadLocal and is NOT propagated to `@Async` threads** by default.
12. **`@Transactional` requires a `PlatformTransactionManager` bean.** Spring Boot auto-configures one for `DataSource`.

---

## 9.23 — Failure Modes

| Failure | Root Cause | Symptom | Fix |
|---------|------------|---------|-----|
| `@Transactional` silently ignored | Private method or self-invocation | Data inconsistency | Move to public method; use separate bean |
| `@Transactional` doesn't rollback | Checked exception, wrong rollbackFor | Data partially saved | Add `rollbackFor = Exception.class` |
| `final` class/method not proxied | CGLIB limitation | AOP advice never runs | Remove `final`; or use AspectJ weaving |
| `@Cacheable` returns stale data | Cache not evicted on update | Users see old data | Add `@CacheEvict` on update/delete |
| `@Async` exception swallowed | No `AsyncUncaughtExceptionHandler` | Silent failure | Configure handler |
| `@Async` SecurityContext missing | ThreadLocal not shared | `AccessDeniedException` in async method | Configure `DelegatingSecurityContextExecutor` |
| `BeanNotOfRequiredTypeException` | JDK proxy but injecting by class | Application fails to start | Use Spring Boot 2+ (CGLIB default) or inject by interface |
| Aspect not firing | Aspect class not a Spring bean | No exception, no effect | Add `@Component` to aspect |
| Wrong advice order | `@Order` not set | Commit before security check | Set explicit `@Order` on all aspects |
| Cache stampede on expiry | All requests miss at same time | DB spike at regular intervals | Staggered TTL, probabilistic refresh |

---

## 9.24 — Interview Questions

1. **What is the Proxy pattern? How does Spring use it?**
2. **What is the difference between JDK dynamic proxy and CGLIB proxy?**
3. **When does Spring use JDK proxy vs CGLIB? What is Spring Boot's default?**
4. **What is a join point? What join points does Spring AOP support?**
5. **What is a pointcut? Write a pointcut expression that matches all `@Service` methods.**
6. **What are the five advice types? What does each do?**
7. **What is the difference between `@After` and `@AfterReturning`?**
8. **What can `@Around` do that `@Before` and `@AfterReturning` cannot?**
9. **What is self-invocation? Why does it break AOP? How do you fix it?**
10. **Why doesn't `@Transactional` work on private methods?**
11. **What does `@Transactional` actually do? Walk through the proxy code.**
12. **How does Spring bind the JDBC Connection to the current thread in `@Transactional`?**
13. **What is the default rollback behavior for `@Transactional`? How do you change it?**
14. **Explain the six propagation types. When would you use `REQUIRES_NEW`?**
15. **What is `readOnly=true` on `@Transactional`? What are its effects?**
16. **How does `@Async` work? What is the default executor? Why is it dangerous?**
17. **What is the Spring Security `SecurityContext` propagation issue with `@Async`?**
18. **How does `@Cacheable` work? What is a cache stampede?**
19. **What is the difference between `@Cacheable`, `@CachePut`, and `@CacheEvict`?**
20. **What is the difference between Spring AOP and AspectJ? When would you use AspectJ?**
21. **How does `@Order` affect advice execution order?**
22. **How does the `AnnotationAwareAspectJAutoProxyCreator` fit into the bean lifecycle?**
23. **What happens if `pjp.proceed()` is never called in `@Around` advice?**

---

## 9.25 — Trade-offs

| Choice | Benefit | Cost |
|--------|---------|------|
| Spring AOP (proxy) | Zero setup, auto-configured | Only method calls, self-invocation blind spot |
| AspectJ (full) | All join points, self-invocation works, no overhead | Build plugin, agent, complexity |
| `@Around` advice | Full control of call | More complex, easy to forget `proceed()` |
| `@Before`/`@AfterReturning` | Simple, clear intent | Less power than `@Around` |
| `readOnly=true` transactions | DB optimization, Hibernate dirty-check skip | Must ensure no writes |
| `REQUIRES_NEW` propagation | Independent commit/rollback | Extra Connection from pool per call |
| CGLIB proxy (default) | Works without interface | Cannot proxy `final` classes |
| JDK proxy | Cleaner (interface-based) | Must inject by interface, not class |

---

## What's Next

You now understand:
- How JDK dynamic proxies work from the raw Java API
- How CGLIB generates subclass-based proxies
- Every AOP concept — join point, pointcut, advice, aspect, weaving
- The self-invocation problem and all three fixes
- Exactly what the `@Transactional` proxy does (get connection → bind to ThreadLocal → commit/rollback)
- All six propagation types, rollback rules, `readOnly`
- `@Async` and `@Cacheable` proxy mechanics and traps

**Chapter 10** — Spring Boot Internals: `SpringApplication.run()`, auto-configuration, conditional beans, starters, embedded Tomcat startup, `ApplicationContext` hierarchy, Actuator, configuration properties binding, and the startup lifecycle from first line to first HTTP response.

---

*Experiments to complete before moving on:*
- [ ] Build JDK proxy for `Calculator` — print proxy class name (`$Proxy0`)
- [ ] Prove self-invocation breaks `@Transactional` — data saves when it should rollback
- [ ] Print `orderService.getClass()` — see CGLIB class name
- [ ] Create two `@Order` aspects — trace the before/after execution order
- [ ] Test `REQUIRES_NEW` propagation — audit log persists even when outer tx rolls back
