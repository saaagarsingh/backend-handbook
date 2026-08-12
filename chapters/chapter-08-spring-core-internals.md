# Chapter 8 — Spring Core Internals

> **Goal:** Understand what Spring's IoC container actually is, how it finds your
> classes, creates objects, wires dependencies, manages lifecycle, and applies
> extensions — deeply enough to build a miniature version yourself and explain
> every annotation from first principles rather than from memory.

---

## 8.1 — The Problem Spring Solves

### Without Spring: Hard-Coded Wiring

```java
// Pre-Spring: you manually wire everything
public class OrderService {
    private final PaymentService paymentService;
    private final InventoryService inventoryService;
    private final NotificationService notificationService;

    public OrderService() {
        // Hard-coded dependencies — tight coupling
        PaymentGateway gateway = new StripePaymentGateway("sk_live_...");
        this.paymentService = new PaymentService(gateway);

        DataSource ds = new HikariDataSource(config);
        this.inventoryService = new InventoryService(ds);

        SmtpClient smtp = new SmtpClient("smtp.gmail.com", 587);
        this.notificationService = new EmailNotificationService(smtp);
    }
}
```

Problems:
1. `OrderService` **knows how** to create its dependencies — violates Single Responsibility
2. To test `OrderService`, you must instantiate all real dependencies (DB, SMTP, Stripe)
3. Swap `StripePaymentGateway` for `PayPalGateway`? Find every `new Stripe...` call
4. Configuration (credentials, hosts) mixed into business logic

### Inversion of Control (IoC)

The core idea: **don't call us, we'll call you.**

```java
// With IoC: dependencies injected FROM OUTSIDE
public class OrderService {
    private final PaymentService paymentService;
    private final InventoryService inventoryService;
    private final NotificationService notificationService;

    // Constructor injection — Spring provides these
    public OrderService(PaymentService paymentService,
                        InventoryService inventoryService,
                        NotificationService notificationService) {
        this.paymentService = paymentService;
        this.inventoryService = inventoryService;
        this.notificationService = notificationService;
    }
}
```

Now:
- `OrderService` doesn't know HOW its dependencies are created
- Testing: inject mocks directly
- Production: Spring assembles the real graph
- Config changes: only in one place (Spring config)

**The "container" holds and manages all objects. Objects don't create each other. The container creates them and wires them.**

---

## 8.2 — `BeanFactory` vs `ApplicationContext`

### `BeanFactory` — The Minimal Container

```
BeanFactory (interface)
    │
    ├── getBean(name): Object
    ├── getBean(type): T
    ├── containsBean(name): boolean
    ├── isSingleton(name): boolean
    └── getType(name): Class<?>
```

`BeanFactory` is the core: create beans, resolve dependencies. Nothing else. Does lazy initialization by default (bean created on first `getBean()` call).

### `ApplicationContext` — The Full Container

```
ApplicationContext extends BeanFactory
    │
    │ ADDS:
    ├── MessageSource       (i18n: messages in multiple languages)
    ├── ApplicationEventPublisher (publish/subscribe events)
    ├── ResourceLoader      (load classpath/file/URL resources)
    ├── EnvironmentCapable  (access @Value, profiles, properties)
    ├── BeanFactoryPostProcessor support
    ├── BeanPostProcessor support (automatic detection)
    ├── Eager singleton initialization (all beans created at startup)
    └── @PostConstruct / @PreDestroy support
```

```
Implementations:
  AnnotationConfigApplicationContext   ← for Java @Configuration classes
  AnnotationConfigWebApplicationContext ← for Spring MVC web apps
  ClassPathXmlApplicationContext       ← legacy XML config
  GenericWebApplicationContext         ← Spring Boot's web context
  AnnotationConfigServletWebServerApplicationContext ← Spring Boot + embedded Tomcat
```

`ApplicationContext` is what you always use. `BeanFactory` is only for extremely constrained environments.

---

## 8.3 — Bean Definition: The Blueprint

Before Spring creates an object, it builds a **`BeanDefinition`** — a description of how to create and configure the bean.

### What a BeanDefinition Contains

```
BeanDefinition for "orderService":
┌──────────────────────────────────────────────────────────────┐
│ beanClass:           com.example.OrderService                │
│ scope:               singleton                               │
│ lazyInit:            false                                   │
│ primaryFlag:         false                                   │
│ dependsOn:           []                                      │
│ constructorArgs:     [PaymentService, InventoryService, ...]  │
│ propertyValues:      []                                      │
│ initMethodName:      "init"   (or @PostConstruct)            │
│ destroyMethodName:   "cleanup" (or @PreDestroy)              │
│ factoryMethodName:   null     (or @Bean method name)         │
│ factoryBeanName:     null     (or @Configuration class)      │
│ autowireMode:        CONSTRUCTOR / BY_TYPE / NO              │
│ role:                APPLICATION / INFRASTRUCTURE / SUPPORT  │
└──────────────────────────────────────────────────────────────┘
```

`BeanDefinition` is what you manipulate with `BeanFactoryPostProcessor`. The objects themselves don't exist yet — these are just recipes.

---

## 8.4 — The ApplicationContext Refresh Lifecycle

When you call `new AnnotationConfigApplicationContext(AppConfig.class)` or when Spring Boot starts, `AbstractApplicationContext.refresh()` executes 12 steps:

```
refresh() {
    synchronized (startupShutdownLock) {

      Step 1:  prepareRefresh()
               Set start time, mark as active, init property sources

      Step 2:  obtainFreshBeanFactory()
               Create DefaultListableBeanFactory
               Load BeanDefinitions (scan @Component, read @Configuration)

      Step 3:  prepareBeanFactory(beanFactory)
               Register standard post-processors
               Add ClassLoader, SpEL support, resource editor registrar

      Step 4:  postProcessBeanFactory(beanFactory)
               Allow subclasses to add BeanDefinitions
               (Hook for web contexts to register web-specific beans)

      Step 5:  invokeBeanFactoryPostProcessors(beanFactory)
               Run all BeanFactoryPostProcessors
               ConfigurationClassPostProcessor runs here:
                 → Processes @Configuration, @ComponentScan, @Import
                 → Registers remaining BeanDefinitions

      Step 6:  registerBeanPostProcessors(beanFactory)
               Find all BeanPostProcessor beans
               Register them in order (PriorityOrdered → Ordered → rest)
               (They'll intercept bean creation later)

      Step 7:  initMessageSource()
               Set up internationalization support

      Step 8:  initApplicationEventMulticaster()
               Set up event publishing infrastructure

      Step 9:  onRefresh()
               Start embedded server (Tomcat/Netty) in Spring Boot

      Step 10: registerListeners()
               Find @EventListener beans, register them

      Step 11: finishBeanFactoryInitialization(beanFactory)
               *** INSTANTIATE ALL SINGLETON BEANS ***
               This is where most of "startup time" goes

      Step 12: finishRefresh()
               Publish ContextRefreshedEvent
               Start lifecycle beans (Lifecycle.start())
    }
}
```

**Step 11 is where beans come to life.** Everything before that is scaffolding.

---

## 8.5 — Component Scanning

### How Spring Finds Your Classes

```java
@SpringBootApplication  // contains @ComponentScan
public class Application {
    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}
```

`@ComponentScan` triggers a classpath scan:

```
1. Start from base package (package of the class with @ComponentScan)
   e.g., com.example

2. Use ClassPathBeanDefinitionScanner to recursively scan:
   com.example
   com.example.service
   com.example.repository
   com.example.controller
   ...

3. For each .class file found:
   Load the class (Class.forName or ASM bytecode reading — faster)
   Check for stereotype annotations:
     @Component
     @Service        (meta-annotated with @Component)
     @Repository     (meta-annotated with @Component)
     @Controller     (meta-annotated with @Component)
     @RestController (meta-annotated with @Controller)
     @Configuration  (meta-annotated with @Component)

4. For matching classes:
   Create a BeanDefinition
   Determine bean name:
     @Component("myName") → "myName"
     @Component           → camelCase of class name: "OrderService" → "orderService"
   Register in BeanDefinitionRegistry
```

### Meta-Annotations: How `@Service` = `@Component`

```java
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Component  // ← @Service IS a @Component
public @interface Service {
    @AliasFor(annotation = Component.class)
    String value() default "";
}
```

Spring reads the **meta-annotation** chain. `@Service` → has `@Component` meta-annotation → treated as `@Component`. This is how Spring's annotation processing works for all stereotype annotations.

### Component Filters

```java
@ComponentScan(
    basePackages = "com.example",
    includeFilters = @ComponentScan.Filter(
        type = FilterType.ANNOTATION,
        classes = MyCustomAnnotation.class
    ),
    excludeFilters = @ComponentScan.Filter(
        type = FilterType.REGEX,
        pattern = ".*Repository"
    )
)
```

---

## 8.6 — Bean Creation: Step-by-Step

Once BeanDefinitions are loaded, Step 11 of `refresh()` creates all singleton beans. For each BeanDefinition:

```
createBean("orderService", BeanDefinition, args)
    │
    ▼
Step 1: resolveBeforeInstantiation()
        Give BeanPostProcessors a chance to return a proxy BEFORE
        the real bean is even created.
        (InstantiationAwareBeanPostProcessor.postProcessBeforeInstantiation)
        If returns non-null: skip Steps 2-7, go directly to Step 8.
    │
    ▼
Step 2: instantiateBean() (or autowireConstructor())
        Create the object using:
          - Default constructor (if no args)
          - @Autowired constructor
          - @Bean factory method
          - Constructor injection (resolved dependencies)
        Result: raw object (fields not set, no post-processing)
    │
    ▼
Step 3: applyMergedBeanDefinitionPostProcessors()
        BeanPostProcessors scan the bean for annotations:
        AutowiredAnnotationBeanPostProcessor: find @Autowired fields/methods
        CommonAnnotationBeanPostProcessor: find @PostConstruct/@PreDestroy
    │
    ▼
Step 4: (Circular dependency handling)
        Expose a reference to the partially-created bean in
        singletonFactories (early reference cache)
    │
    ▼
Step 5: populateBean()
        Inject dependencies:
        a) InstantiationAwareBeanPostProcessor.postProcessAfterInstantiation()
        b) AutowiredAnnotationBeanPostProcessor injects @Autowired fields/methods
        c) CommonAnnotationBeanPostProcessor injects @Resource fields
    │
    ▼
Step 6: initializeBean()
        a) invokeAwareMethods():
             If bean implements BeanNameAware: setBeanName(name)
             If bean implements BeanFactoryAware: setBeanFactory(bf)
             If bean implements ApplicationContextAware: setApplicationContext(ac)
        b) BeanPostProcessor.postProcessBeforeInitialization() — ALL processors
             (CommonAnnotationBPP runs @PostConstruct here)
        c) invokeInitMethods():
             If bean implements InitializingBean: afterPropertiesSet()
             If @Bean(initMethod="...") or init-method: call it
        d) BeanPostProcessor.postProcessAfterInitialization() — ALL processors
             (AOP proxy creation happens here — Chapter 9)
    │
    ▼
Step 7: Register destruction callbacks
        If bean implements DisposableBean or has @PreDestroy
        or destroy-method: register for cleanup on context close

    ▼
Step 8: Return fully initialized bean
        Place in singleton cache (singletonObjects)
        Remove from early reference cache
```

This single pipeline is the heart of Spring. Understanding it makes every Spring feature predictable.

---

## 8.7 — Dependency Injection: The Three Ways

### Constructor Injection (Recommended)

```java
@Service
public class OrderService {

    private final PaymentService paymentService;
    private final InventoryService inventoryService;

    // Spring 4.3+: single constructor is auto-detected, @Autowired not required
    public OrderService(PaymentService paymentService,
                        InventoryService inventoryService) {
        this.paymentService = paymentService;
        this.inventoryService = inventoryService;
    }
}
```

**Why constructor injection is best:**
- Dependencies are `final` — immutable, guaranteed not null after construction
- Makes dependencies explicit — visible in constructor signature
- Makes testing easy — just `new OrderService(mockPayment, mockInventory)`
- Fails fast — circular deps detected at startup, not at runtime
- Works with Lombok `@RequiredArgsConstructor` (generates constructor for `final` fields)

### Field Injection (Convenient but Problematic)

```java
@Service
public class OrderService {

    @Autowired
    private PaymentService paymentService;   // Spring injects via reflection

    @Autowired
    private InventoryService inventoryService;
}
```

**Problems with field injection:**
- Dependencies are not `final` — can be null / mutated
- Impossible to test without Spring (no way to set `private` fields without reflection)
- Hides dependencies — caller doesn't see them
- Enables circular dependencies that would otherwise be caught
- **Never recommended for production code**

### Setter Injection

```java
@Service
public class OrderService {

    private PaymentService paymentService;

    @Autowired
    public void setPaymentService(PaymentService paymentService) {
        this.paymentService = paymentService;
    }
}
```

Use setter injection only for **optional** dependencies or when circular dependencies are genuinely unavoidable (rare). Prefer `@Autowired(required=false)` on the setter.

---

## 8.8 — Dependency Resolution: How Spring Finds the Right Bean

### By Type (Default)

```java
@Autowired
private PaymentService paymentService;
```

Spring looks for a bean of type `PaymentService` in the container:
- Exactly one found → inject it
- Zero found → `NoSuchBeanDefinitionException` (or `null` if `required=false`)
- More than one found → `NoUniqueBeanDefinitionException` → must disambiguate

### Disambiguation: `@Qualifier`

```java
// Two implementations:
@Service("stripe")
public class StripePaymentService implements PaymentService { ... }

@Service("paypal")
public class PayPalPaymentService implements PaymentService { ... }

// Injection site:
@Autowired
@Qualifier("stripe")
private PaymentService paymentService;
```

### `@Primary`

```java
@Service
@Primary  // Use this one when no @Qualifier specified
public class StripePaymentService implements PaymentService { ... }

@Service
public class PayPalPaymentService implements PaymentService { ... }

// This gets StripePaymentService (primary):
@Autowired
private PaymentService paymentService;
```

### Injecting All Implementations

```java
// Get ALL PaymentService implementations:
@Autowired
private List<PaymentService> allPaymentServices;

// Get them as a map (bean name → bean):
@Autowired
private Map<String, PaymentService> paymentServices;
// map: {"stripe" → StripePaymentService, "paypal" → PayPalPaymentService}
```

### `@Autowired` vs `@Resource` vs `@Inject`

```
@Autowired (Spring)   → by TYPE first, then by name (via @Qualifier)
@Resource (JSR-250)   → by NAME first (field/parameter name), then by type
@Inject (JSR-330)     → by TYPE (like @Autowired, but no required=false)
```

For Spring projects, `@Autowired` is standard. `@Resource` is useful when you want name-based injection without `@Qualifier`.

---

## 8.9 — Bean Scopes

### Singleton (Default)

```java
@Service  // implicitly @Scope("singleton")
public class OrderService { }
```

```
Container creates ONE instance per ApplicationContext.
ALL requests for this bean return the SAME object.

ApplicationContext
  └── singletonObjects (ConcurrentHashMap)
        └── "orderService" → THE orderService instance
```

Singleton beans are created eagerly at startup (unless `@Lazy`).

**Thread safety:** Singleton beans are shared between threads. They must be **stateless** (no instance variables that change between requests) or properly synchronized.

### Prototype

```java
@Service
@Scope("prototype")
public class RequestParser { }
```

```
Every getBean("requestParser") creates a NEW instance.
Spring creates and injects it, then forgets about it.
Spring does NOT manage prototype bean lifecycle after creation.
→ @PreDestroy is NOT called for prototype beans
→ Caller is responsible for cleanup
```

### Web Scopes (Only in WebApplicationContext)

```java
@Scope(value = "request", proxyMode = ScopedProxyMode.TARGET_CLASS)
@Component
public class RequestContext {
    private String requestId = UUID.randomUUID().toString();
}

@Scope(value = "session", proxyMode = ScopedProxyMode.TARGET_CLASS)
@Component
public class ShoppingCart { ... }
```

```
request scope:  New instance per HTTP request. Destroyed after response.
session scope:  New instance per HTTP session. Destroyed when session expires.
application scope: One instance per ServletContext (like singleton for web).
websocket scope:   One instance per WebSocket session.
```

**The `proxyMode` requirement:** A singleton bean that injects a request-scoped bean has a problem — the singleton is created once at startup, but the request bean only exists per-request. The `proxyMode` creates a scoped proxy: the singleton holds a proxy that delegates to the correct request-scoped instance at runtime.

---

## 8.10 — The Singleton Cache: Three-Level Architecture

Spring uses three levels of cache to handle singleton beans (critical for understanding circular dependency handling):

```
singletonObjects       (Level 1 cache)
  → Fully initialized beans
  → This is the "real" cache

earlySingletonObjects  (Level 2 cache)
  → Beans that have been created (instantiated) but not yet fully initialized
  → Used when another bean needs this bean before it's fully ready

singletonFactories     (Level 3 cache)
  → ObjectFactory lambdas that can produce early references
  → Used to break circular dependencies (before the object is even in L2)
```

```
getBean("A"):
  Level 1 cache → null
  Level 2 cache → null
  Level 3 cache → null
  → Create A:
      instantiate A (L3 factory registered)
      populate A → needs B
          getBean("B"):
            L1 → null, L2 → null, L3 → null
            → Create B:
                instantiate B (L3 factory registered)
                populate B → needs A
                    getBean("A"):
                      L1 → null
                      L2 → null
                      L3 → FOUND! (ObjectFactory for A)
                      → call factory → get early reference to A
                      → put in L2
                      → return early A (incomplete but usable)
                B.fieldA = early A ← B can now finish initializing
            B fully initialized → put in L1
      A.fieldB = B ← A can now finish initializing
  A fully initialized → put in L1
```

This three-level cache is why Spring can resolve **field-injected circular dependencies** at runtime. Constructor-injected circular dependencies can't be resolved this way (the object can't be instantiated before its dependencies are ready).

---

## 8.11 — Circular Dependencies

### Field Injection: Spring Resolves It (But You Shouldn't)

```java
@Service
public class ServiceA {
    @Autowired
    private ServiceB serviceB;  // needs B
}

@Service
public class ServiceB {
    @Autowired
    private ServiceA serviceA;  // needs A
}
```

Spring resolves this using the three-level cache above. BUT: this is a design smell. Two services that depend on each other likely need to be refactored — extract the shared logic into a third service.

### Constructor Injection: Spring Fails Fast

```java
@Service
public class ServiceA {
    public ServiceA(ServiceB b) { ... }  // needs B in constructor
}

@Service
public class ServiceB {
    public ServiceB(ServiceA a) { ... }  // needs A in constructor
}
```

```
BeanCurrentlyInCreationException:
  "The dependencies of some of the beans in the application context
   form a cycle: serviceA → serviceB → serviceA"
```

This is **good**. Fail at startup rather than producing a half-initialized object graph.

Spring Boot 2.6+ detects all circular dependencies by default (even field injection) and fails at startup. Use `spring.main.allow-circular-references=true` to revert (not recommended).

---

## 8.12 — `BeanPostProcessor`

A `BeanPostProcessor` intercepts **every bean** during creation, after properties are set but around initialization:

```java
public interface BeanPostProcessor {
    // Called BEFORE init methods (@PostConstruct, afterPropertiesSet)
    Object postProcessBeforeInitialization(Object bean, String beanName)
        throws BeansException;

    // Called AFTER init methods
    Object postProcessAfterInitialization(Object bean, String beanName)
        throws BeansException;
}
```

**The key power:** The return value REPLACES the original bean. This is how AOP proxies are created (Chapter 9).

### Built-in BPPs You Use Every Day

```
AutowiredAnnotationBeanPostProcessor
  → Processes @Autowired, @Value, @Inject on fields and methods

CommonAnnotationBeanPostProcessor
  → Processes @PostConstruct, @PreDestroy, @Resource

PersistenceAnnotationBeanPostProcessor (JPA)
  → Processes @PersistenceContext, @PersistenceUnit

AnnotationAwareAspectJAutoProxyCreator (AOP)
  → Wraps beans in proxies for @Transactional, @Async, @Cacheable, etc.
  → Runs in postProcessAfterInitialization
```

### Writing a Custom `BeanPostProcessor`

```java
@Component
public class TimingBeanPostProcessor implements BeanPostProcessor {

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) {
        System.out.println("Before init: " + beanName);
        return bean;  // MUST return the bean (or replacement)
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        System.out.println("After init: " + beanName + " [" + bean.getClass().getSimpleName() + "]");
        return bean;
    }
}
```

Register as a bean and it automatically intercepts ALL beans. Print the bean names at startup — you'll see the entire Spring context materializing.

### `InstantiationAwareBeanPostProcessor`

Extends `BeanPostProcessor` with additional hooks:

```java
// Called BEFORE instantiation (before new Object())
// Return non-null to short-circuit creation with a custom object
Object postProcessBeforeInstantiation(Class<?> beanClass, String beanName)

// Called AFTER instantiation, BEFORE property population
// Return false to skip property population
boolean postProcessAfterInstantiation(Object bean, String beanName)

// Called during property population
// Can modify PropertyValues before they're applied
PropertyValues postProcessProperties(PropertyValues pvs, Object bean, String beanName)
```

`AutowiredAnnotationBeanPostProcessor` implements this to inject `@Autowired` fields/methods in `postProcessProperties`.

---

## 8.13 — `BeanFactoryPostProcessor`

While `BeanPostProcessor` works with bean **instances**, `BeanFactoryPostProcessor` works with bean **definitions** (before any beans are created):

```java
public interface BeanFactoryPostProcessor {
    void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory)
        throws BeansException;
}
```

Called after all BeanDefinitions are loaded but **before any beans are instantiated**.

### Use Cases

```java
@Component
public class MyBFPP implements BeanFactoryPostProcessor {
    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory bf) {
        // Can: read all BeanDefinitions
        BeanDefinition bd = bf.getBeanDefinition("orderService");

        // Can: modify BeanDefinitions before instantiation
        bd.setLazyInit(true);
        bd.getPropertyValues().add("timeout", 5000);

        // Can: register new BeanDefinitions
        bf.registerBeanDefinition("dynamicBean",
            BeanDefinitionBuilder.genericBeanDefinition(DynamicService.class)
                .getBeanDefinition());

        // Can: modify the factory itself
        bf.addBeanPostProcessor(new CustomBeanPostProcessor());
    }
}
```

### `ConfigurationClassPostProcessor`

The most important `BeanFactoryPostProcessor`. Runs at Step 5 of `refresh()`. It:

1. Processes `@Configuration` classes
2. Processes `@ComponentScan` → triggers class scanning
3. Processes `@Import` → imports additional configuration
4. Processes `@Bean` methods → creates BeanDefinitions for them
5. Processes `@PropertySource` → loads property files
6. Handles `@Conditional` → decides which beans to register

Without `ConfigurationClassPostProcessor`, none of `@Configuration`, `@ComponentScan`, or `@Bean` would work.

---

## 8.14 — `@Configuration` and `@Bean`

### `@Configuration` Classes

```java
@Configuration
public class AppConfig {

    @Bean
    public DataSource dataSource() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:postgresql://localhost:5432/mydb");
        config.setUsername("user");
        config.setPassword("pass");
        return new HikariDataSource(config);
    }

    @Bean
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);  // Spring injects DataSource bean
    }

    @Bean
    @Primary
    public PaymentService stripePaymentService(StripeConfig stripeConfig) {
        return new StripePaymentService(stripeConfig);
    }
}
```

### How `@Bean` Methods Work

```
@Bean methods are registered as BeanDefinitions:
  factoryBeanName:   "appConfig"    (the @Configuration class)
  factoryMethodName: "dataSource"   (the method name)
  beanClass:         DataSource
  scope:             singleton

At instantiation time:
  Spring calls appConfig.dataSource() via reflection
  Returns the object → cached as the "dataSource" singleton bean
```

### The `@Configuration` Proxy Magic

```java
@Configuration
public class AppConfig {

    @Bean
    public ServiceA serviceA() {
        return new ServiceA(serviceB()); // calls serviceB() directly!
    }

    @Bean
    public ServiceB serviceB() {
        return new ServiceB();
    }
}
```

If `AppConfig` were a plain class, `serviceB()` would be called twice — once from `serviceA()` and once directly — creating two `ServiceB` instances.

`@Configuration` classes are **CGLIB proxied** (Chapter 9). The proxy intercepts calls to `@Bean` methods:

```
appConfig.serviceB() from serviceA():
    │
    ▼
CGLIB proxy intercepts
    │
    ▼
Is "serviceB" already in the container? YES → return existing instance
    │                                    NO  → call original method
    ▼
Returns THE singleton — same instance every time
```

This is why `@Configuration` is not just a marker. It changes the class behavior.

`@Component` (or `@Configuration(proxyBeanMethods=false)`) does NOT CGLIB-proxy. `@Bean` methods in those classes behave as plain Java — `serviceB()` called twice = two objects.

---

## 8.15 — Bean Lifecycle Callbacks

### The Full Lifecycle of One Bean

```
1. INSTANTIATION
   new OrderService(paymentService, inventoryService)
   — or — factoryMethod.invoke()

2. DEPENDENCY INJECTION
   @Autowired fields populated
   @Value fields resolved

3. AWARE INTERFACES INVOKED
   setBeanName(name)       if implements BeanNameAware
   setBeanFactory(bf)      if implements BeanFactoryAware
   setApplicationContext   if implements ApplicationContextAware
   setEnvironment          if implements EnvironmentAware
   setResourceLoader       if implements ResourceLoaderAware

4. postProcessBeforeInitialization()   (all BeanPostProcessors)
   → @PostConstruct method runs here (CommonAnnotationBPP)

5. INITIALIZATION
   afterPropertiesSet()    if implements InitializingBean
   init-method             if specified in @Bean(initMethod=...)

6. postProcessAfterInitialization()    (all BeanPostProcessors)
   → AOP proxy creation happens here

7. [BEAN IS READY — IN USE]

8. CONTEXT CLOSE (ApplicationContext.close() or JVM shutdown)

9. @PreDestroy method      (CommonAnnotationBPP triggers this)

10. destroy()              if implements DisposableBean
    destroy-method         if specified in @Bean(destroyMethod=...)
```

### `@PostConstruct` and `@PreDestroy` in Practice

```java
@Service
public class CacheService {
    private Map<String, Object> cache;

    @PostConstruct
    public void init() {
        // Called after all dependencies injected, before bean is used
        cache = new ConcurrentHashMap<>();
        loadInitialData(); // safe: all dependencies already injected
        log.info("CacheService initialized with {} entries", cache.size());
    }

    @PreDestroy
    public void cleanup() {
        // Called before bean is removed from context
        cache.clear();
        log.info("CacheService destroyed");
    }
}
```

### `InitializingBean` / `DisposableBean` (Legacy)

```java
@Service
public class ConnectionPool implements InitializingBean, DisposableBean {

    @Override
    public void afterPropertiesSet() throws Exception {
        // Same as @PostConstruct — avoid in new code (ties to Spring API)
        openConnections();
    }

    @Override
    public void destroy() throws Exception {
        // Same as @PreDestroy
        closeAllConnections();
    }
}
```

Prefer `@PostConstruct`/`@PreDestroy` (JSR-250, not Spring-specific) over `InitializingBean`/`DisposableBean` (Spring-specific interfaces).

---

## 8.16 — Aware Interfaces

Beans can request Spring infrastructure through `Aware` interfaces:

```java
@Service
public class MyService implements ApplicationContextAware, BeanNameAware {

    private ApplicationContext context;
    private String beanName;

    @Override
    public void setApplicationContext(ApplicationContext ctx) {
        this.context = ctx;
    }

    @Override
    public void setBeanName(String name) {
        this.beanName = name;
        System.out.println("My bean name is: " + name);
    }

    public void doSomethingDynamic(String serviceType) {
        // Dynamically look up a bean by name at runtime:
        Object service = context.getBean(serviceType);
        // Caution: this is a service locator pattern — avoid if possible
    }
}
```

Common `Aware` interfaces:

```
BeanNameAware            → get own bean name
BeanFactoryAware         → get the BeanFactory
ApplicationContextAware  → get the ApplicationContext
EnvironmentAware         → get the Environment (properties, profiles)
ResourceLoaderAware      → get a ResourceLoader (for classpath resources)
MessageSourceAware       → get the MessageSource (i18n)
ApplicationEventPublisherAware → get the event publisher
```

Overusing `Aware` interfaces (especially `ApplicationContextAware`) is an anti-pattern — it couples your code to Spring. Prefer constructor injection.

---

## 8.17 — `@Lazy`

```java
@Service
@Lazy  // Not created until first getBean() or first @Autowired injection
public class HeavyInitializationService {

    @PostConstruct
    public void init() {
        System.out.println("Created on first use!");
    }
}
```

Or at the injection site:

```java
@Service
public class MyService {

    @Autowired
    @Lazy  // Inject a lazy proxy — HeavyInitService not created until method called
    private HeavyInitializationService heavy;

    public void process() {
        heavy.doWork(); // HeavyInitializationService created HERE, first time
    }
}
```

Use `@Lazy` for:
- Beans with expensive initialization that may not be needed
- Breaking circular dependencies (as last resort)
- Speeding up startup for development

---

## 8.18 — Spring Events

ApplicationContext is also an event bus:

```java
// Define event:
public class OrderPlacedEvent extends ApplicationEvent {
    private final Order order;
    public OrderPlacedEvent(Object source, Order order) {
        super(source);
        this.order = order;
    }
    public Order getOrder() { return order; }
}

// Publish event:
@Service
public class OrderService {
    @Autowired
    private ApplicationEventPublisher publisher;

    public void placeOrder(Order order) {
        // business logic...
        publisher.publishEvent(new OrderPlacedEvent(this, order));
    }
}

// Handle event:
@Component
public class InventoryListener {
    @EventListener
    public void onOrderPlaced(OrderPlacedEvent event) {
        inventoryService.reserve(event.getOrder());
    }
}

// Async event handling:
@Async
@EventListener
public void sendNotification(OrderPlacedEvent event) {
    emailService.send(event.getOrder());
}
```

Events are synchronous by default (publisher's thread calls all listeners in sequence). `@Async` on the listener makes it asynchronous.

Built-in events:
```
ContextRefreshedEvent    → ApplicationContext fully initialized
ContextStartedEvent      → after Lifecycle.start()
ContextStoppedEvent      → after Lifecycle.stop()
ContextClosedEvent       → before context destroyed
ServletRequestHandledEvent → after HTTP request handled (Spring MVC)
```

---

## 8.19 — `@Value` and the `Environment`

```java
@Service
public class PaymentService {

    @Value("${payment.timeout.ms:5000}")  // default = 5000
    private int timeoutMs;

    @Value("${payment.api.key}")          // required — fails at startup if missing
    private String apiKey;

    @Value("#{systemProperties['user.name']}")  // SpEL expression
    private String userName;

    @Value("#{@orderService.maxRetries}")  // inject from another bean via SpEL
    private int maxRetries;
}
```

### Property Sources

```
Property resolution order (highest to lowest priority):
  1. Command line args (--server.port=9090)
  2. SPRING_APPLICATION_JSON env variable
  3. JNDI (java:comp/env)
  4. System properties (System.getProperty())
  5. OS environment variables (System.getenv())
  6. application-{profile}.properties / .yml
  7. application.properties / .yml (in classpath)
  8. @PropertySource annotations
  9. Default property values
```

---

## 8.20 — Profiles

```java
@Configuration
@Profile("production")
public class ProductionConfig {
    @Bean
    public DataSource dataSource() { return realDatabase(); }
}

@Configuration
@Profile("test")
public class TestConfig {
    @Bean
    public DataSource dataSource() { return h2InMemoryDatabase(); }
}
```

```bash
# Activate profile:
java -Dspring.profiles.active=production -jar app.jar
# or:
SPRING_PROFILES_ACTIVE=production java -jar app.jar
```

Profile-specific properties:
```
application.yml       ← always loaded
application-prod.yml  ← only when "prod" profile active
application-test.yml  ← only when "test" profile active
```

`@ConditionalOnProfile` from Spring Boot selects beans at context refresh time (Step 5).

---

## 8.21 — Build Your Own DI Container

Building a minimal DI container makes everything above intuitive.

```java
public class MinimalContainer {

    // Bean definitions (class → metadata)
    private final Map<Class<?>, Class<?>> bindings = new HashMap<>();

    // Singleton cache
    private final Map<Class<?>, Object> singletons = new HashMap<>();

    // Register a class:
    public <T> void register(Class<T> type) {
        bindings.put(type, type);
    }

    // Register an interface → implementation:
    public <T> void register(Class<T> iface, Class<? extends T> impl) {
        bindings.put(iface, impl);
    }

    // Get or create a bean:
    @SuppressWarnings("unchecked")
    public <T> T getBean(Class<T> type) {
        // Check singleton cache:
        if (singletons.containsKey(type)) {
            return (T) singletons.get(type);
        }

        // Find the implementation class:
        Class<?> implClass = bindings.getOrDefault(type, type);

        // Find the constructor to use (take the first if multiple):
        Constructor<?>[] constructors = implClass.getDeclaredConstructors();
        Constructor<?> constructor = constructors[0];

        // Resolve constructor parameters recursively:
        Class<?>[] paramTypes = constructor.getParameterTypes();
        Object[] params = new Object[paramTypes.length];
        for (int i = 0; i < paramTypes.length; i++) {
            params[i] = getBean(paramTypes[i]); // recursion!
        }

        // Create instance:
        try {
            constructor.setAccessible(true);
            Object instance = constructor.newInstance(params);

            // Cache as singleton:
            singletons.put(type, instance);
            return (T) instance;

        } catch (Exception e) {
            throw new RuntimeException("Failed to create bean: " + implClass, e);
        }
    }
}
```

### Usage

```java
MinimalContainer container = new MinimalContainer();
container.register(DataSource.class, HikariDataSource.class);
container.register(UserRepository.class);
container.register(UserService.class);

UserService service = container.getBean(UserService.class);
// Container creates HikariDataSource, injects into UserRepository,
// injects UserRepository into UserService — automatically!
```

**What's missing vs Spring:**
- `BeanDefinition` metadata (scope, init methods, lazy, etc.)
- `BeanPostProcessor` pipeline
- Component scanning (this requires classpath scanning)
- `@Value` / property injection
- Prototype and web scopes
- Circular dependency detection and handling
- `@Configuration` proxy
- Event publishing
- Profile support
- Lifecycle callbacks

But the core idea — **recursive dependency resolution via reflection** — is exactly what Spring does.

---

## 8.22 — Common Spring Context Mistakes

### Mistake 1: `@Transactional` on private method

```java
@Service
public class OrderService {
    @Transactional
    private void processPayment() { ... }  // DOES NOTHING
}
```

`@Transactional` works via AOP proxy (Chapter 9). The proxy intercepts method calls. **Private methods are not overridable** — the proxy can't intercept them. Transaction never starts. No error. Silent bug.

### Mistake 2: Calling `@Transactional` method from same class

```java
@Service
public class OrderService {
    public void placeOrder() {
        processPayment();  // calls this.processPayment(), NOT proxy.processPayment()
    }

    @Transactional
    public void processPayment() { ... }  // transaction ignored!
}
```

When `placeOrder()` calls `processPayment()` directly, it bypasses the proxy. No transaction. (Detailed in Chapter 9.)

### Mistake 3: `@Autowired` on a non-Spring-managed class

```java
public class UtilHelper {  // NOT @Component, not managed by Spring
    @Autowired
    private UserService userService;  // ALWAYS NULL — Spring never touches this object
}
```

Spring only processes `@Autowired` on beans it manages. Objects created with `new UtilHelper()` never get injected.

### Mistake 4: Mutable singleton with shared state

```java
@Service  // singleton — shared between ALL requests
public class UserService {
    private User currentUser;  // DANGER — race condition

    public void setCurrentUser(User user) { this.currentUser = user; }
    public User getCurrentUser() { return this.currentUser; }
}
```

Use `ThreadLocal` or pass state as method parameters instead.

---

## 8.23 — Experiments To Run

### Experiment 1: Observe BeanPostProcessor

```java
@Component
public class LoggingBPP implements BeanPostProcessor {
    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        System.out.printf("Bean created: %-50s [%s]%n",
            beanName, bean.getClass().getSimpleName());
        return bean;
    }
}
```

Start your Spring Boot app. Watch every bean get logged — notice how many Spring creates automatically.

### Experiment 2: Trace the lifecycle order

```java
@Service
public class LifecycleBean implements InitializingBean, DisposableBean,
        BeanNameAware, ApplicationContextAware {

    @Override public void setBeanName(String name) {
        System.out.println("1. setBeanName: " + name); }

    @Override public void setApplicationContext(ApplicationContext ctx) {
        System.out.println("2. setApplicationContext"); }

    @PostConstruct
    public void postConstruct() { System.out.println("3. @PostConstruct"); }

    @Override public void afterPropertiesSet() {
        System.out.println("4. afterPropertiesSet"); }

    @PreDestroy
    public void preDestroy() { System.out.println("5. @PreDestroy"); }

    @Override public void destroy() { System.out.println("6. destroy"); }
}
```

Start and stop the context. Verify the exact order.

### Experiment 3: Circular dependency failure

```java
@Service
public class ServiceA {
    public ServiceA(ServiceB b) { }
}

@Service
public class ServiceB {
    public ServiceB(ServiceA a) { }
}
```

Start the app. Read the `BeanCurrentlyInCreationException` message — notice it shows the full cycle path.

### Experiment 4: Prove `@Configuration` CGLIB proxying

```java
@Configuration
public class Config {
    @Bean
    public ServiceB serviceB() {
        System.out.println("serviceB() called");
        return new ServiceB();
    }

    @Bean
    public ServiceA serviceA() {
        return new ServiceA(serviceB()); // calls serviceB() directly
    }
}

// Add: @SpringBootTest and check how many times "serviceB() called" prints
// Answer: 1 time (CGLIB proxy intercepts the second call, returns cached bean)
```

Change `@Configuration` to `@Configuration(proxyBeanMethods=false)` — it will print twice.

---

## 8.24 — Mental Model

```
ApplicationContext = BeanDefinitionRegistry + BeanFactory + Extensions

Startup:
  1. Scan classpath → find @Component classes → BeanDefinitions
  2. Process @Configuration → more BeanDefinitions
  3. Register BeanPostProcessors
  4. Create all singleton beans (topological order by dependencies)
     For each:
       instantiate → inject → Aware → postProcessBefore → init → postProcessAfter

  AOP proxies are created in postProcessAfterInitialization
  (This is why @Transactional, @Async, @Cacheable work — they're proxies)

Request time:
  getBean("orderService") → return cached singleton

Shutdown:
  @PreDestroy → destroy() on all DisposableBean singletons
  (in reverse registration order)
```

---

## 8.25 — Important Rules

1. **Prefer constructor injection.** `final` fields, testable without Spring, clear dependencies.
2. **Singleton beans must be stateless** (or use `ThreadLocal` for per-request state).
3. **`@PostConstruct` runs after all dependencies injected** — safe to use them there.
4. **`@PreDestroy` is NOT called for prototype beans.** Manage their lifecycle yourself.
5. **`@Transactional` on private methods is silently ignored.** The proxy can't intercept.
6. **Calling `this.method()` bypasses the Spring proxy.** Self-invocation breaks AOP.
7. **`@Configuration` classes are CGLIB proxied.** `@Bean` methods return singletons.
8. **`BeanFactoryPostProcessor` modifies BeanDefinitions before beans are created.**
9. **`BeanPostProcessor` modifies bean instances during creation.**
10. **Return the bean (or a replacement) from `BeanPostProcessor`.** Never return null.
11. **Circular dependencies with constructor injection = startup failure.** Fix the design.
12. **The `ApplicationContext.getBean()` service locator pattern couples code to Spring.** Use injection.

---

## 8.26 — Failure Modes

| Failure | Root Cause | Fix |
|---------|------------|-----|
| `NoSuchBeanDefinitionException` | No bean of that type/name found | Add @Component / register @Bean / check package scanning |
| `NoUniqueBeanDefinitionException` | Multiple beans of same type | Add @Primary or @Qualifier |
| `BeanCurrentlyInCreationException` | Circular dependency (constructor) | Refactor — extract shared service |
| `BeanCreationException` | Exception during @PostConstruct / init | Check init method logic |
| `UnsatisfiedDependencyException` | Dependency chain fails | Read full cause chain — find root cause |
| `@Transactional` not working | Private method / self-invocation / missing @EnableTransactionManagement | Use public method via another bean |
| `NullPointerException` on @Autowired field | Object created with `new` not managed by Spring | Get object from context or inject it |
| Startup never completes | Bean creation deadlock (rare) | Thread dump during startup |
| `@Value` returns literal `${...}` | PropertySource not loaded | Check @PropertySource / application.properties |

---

## 8.27 — Interview Questions

1. **What is Inversion of Control? What problem does it solve?**
2. **What is the difference between `BeanFactory` and `ApplicationContext`?**
3. **What is a `BeanDefinition`? When is it created? When is the actual bean created?**
4. **Walk me through `ApplicationContext.refresh()`.** (At least the key steps)
5. **How does component scanning work? How does `@Service` map to `@Component`?**
6. **Walk me through the full lifecycle of a bean from instantiation to destruction.**
7. **What is the difference between constructor, setter, and field injection? Which do you prefer and why?**
8. **How does Spring resolve `NoUniqueBeanDefinitionException`?**
9. **What is a `BeanPostProcessor`? How is it different from a `BeanFactoryPostProcessor`?**
10. **How are AOP proxies created? At what point in the bean lifecycle?**
11. **What is the difference between `@Configuration` and `@Component` for a class with `@Bean` methods?**
12. **Why does `@Transactional` not work on private methods?**
13. **Why does calling `this.transactionalMethod()` bypass the transaction?**
14. **What are bean scopes? What is the difference between singleton and prototype?**
15. **What is a scoped proxy? When do you need one?**
16. **How does Spring handle circular dependencies? When does it fail?**
17. **What is the three-level singleton cache?**
18. **What are `Aware` interfaces? When would you use `ApplicationContextAware`?**
19. **When is `@PostConstruct` called? Is it safe to use injected dependencies?**
20. **Is `@PreDestroy` called for prototype beans?**
21. **What does `@Lazy` do? Give a use case.**
22. **How does `ApplicationEventPublisher` work? Are events synchronous?**
23. **What is the property resolution order in Spring Boot?**
24. **What is `ConfigurationClassPostProcessor`?**

---

## 8.28 — Trade-offs

| Choice | Benefit | Cost |
|--------|---------|------|
| Constructor injection | Immutable, testable, explicit | More verbose, breaks circular deps |
| Field injection | Concise, convenient | Not testable without Spring, hides deps |
| Singleton scope | One instance, low memory | Must be stateless, concurrency bugs if mutable |
| Prototype scope | New instance per use, can be stateful | Spring doesn't manage destroy lifecycle |
| `@Lazy` | Faster startup, only creates when needed | First call is slower, harder to debug |
| `@Configuration` (proxyBeanMethods=true) | Singleton @Bean methods | CGLIB overhead at startup |
| `@Configuration(proxyBeanMethods=false)` | Faster startup, less bytecode gen | @Bean methods called multiple times if cross-referenced |

---

## What's Next

You now understand:
- How Spring's IoC container finds, creates, and wires every bean
- The complete bean lifecycle from BeanDefinition to destruction
- How `BeanPostProcessor` and `BeanFactoryPostProcessor` extend the container
- Why `@Configuration` is CGLIB proxied and what that means
- How circular dependencies are (and aren't) resolved
- Why self-invocation breaks `@Transactional`

**Chapter 9** — Spring AOP + Proxies: JDK dynamic proxies, CGLIB, the proxy pattern, pointcuts, advice, the `@Transactional` proxy in detail, `@Async`, `@Cacheable`, and all the ways AOP surprises you in production.

---

*Experiments to complete before moving on:*
- [ ] Add `LoggingBPP` — watch every bean creation logged at startup
- [ ] Trace the `LifecycleBean` callback order — verify the 6-step sequence
- [ ] Trigger circular dependency with constructors — read the error message
- [ ] Prove `@Configuration` CGLIB proxy: `serviceB()` called once vs twice with `proxyBeanMethods=false`
- [ ] Build and test `MinimalContainer` — inject a 3-level dependency chain
