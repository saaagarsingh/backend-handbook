# Chapter 12 — Production Backend

> **Goal:** Build a complete, production-grade backend from scratch — then
> deliberately break it in every way production systems actually fail. Learn to
> diagnose each failure using the tools from all previous chapters. By the end,
> you can build, observe, and recover a real Java backend system.

---

## 12.1 — The System We're Building

We'll build an **Order Processing Service** — a realistic microservice that:

```
┌─────────────────────────────────────────────────────────────────────┐
│                    Order Processing Service                         │
│                                                                     │
│  REST API                                                           │
│  ├── POST /api/orders          → create order                      │
│  ├── GET  /api/orders/{id}     → get order (Redis cache)           │
│  ├── GET  /api/orders          → list orders (pagination)          │
│  └── PUT  /api/orders/{id}/status → update status                  │
│                                                                     │
│  Async Processing                                                   │
│  └── OrderEventProcessor       → sends email + charges payment     │
│      (runs on dedicated thread pool)                                │
│                                                                     │
│  Scheduled Jobs                                                     │
│  └── StaleOrderCleaner         → cancel old pending orders         │
│  └── MetricsReporter           → log health metrics every minute   │
│                                                                     │
│  Downstream HTTP Calls                                              │
│  └── PaymentClient             → external payment gateway          │
│  └── NotificationClient        → email service                     │
│                                                                     │
│  Infrastructure                                                     │
│  ├── PostgreSQL (primary store)                                     │
│  ├── Redis (cache + distributed lock)                               │
│  ├── Micrometer + Prometheus (metrics)                              │
│  ├── Logback JSON (structured logging)                              │
│  └── Spring Actuator (health + management)                         │
└─────────────────────────────────────────────────────────────────────┘
```

---

## 12.2 — Project Structure

```
src/main/java/com/example/orders/
├── Application.java
├── config/
│   ├── AsyncConfig.java
│   ├── CacheConfig.java
│   ├── DatabaseConfig.java
│   ├── HttpClientConfig.java
│   ├── MetricsConfig.java
│   └── SecurityConfig.java
├── controller/
│   └── OrderController.java
├── service/
│   ├── OrderService.java
│   ├── OrderEventProcessor.java
│   └── StaleOrderCleaner.java
├── repository/
│   └── OrderRepository.java
├── domain/
│   ├── Order.java
│   ├── OrderStatus.java
│   └── OrderItem.java
├── dto/
│   ├── CreateOrderRequest.java
│   ├── OrderResponse.java
│   └── ErrorResponse.java
├── client/
│   ├── PaymentClient.java
│   └── NotificationClient.java
├── exception/
│   ├── OrderNotFoundException.java
│   ├── InsufficientStockException.java
│   └── GlobalExceptionHandler.java
└── util/
    └── TraceContext.java

src/main/resources/
├── application.yml
├── application-dev.yml
├── application-prod.yml
└── logback-spring.xml

docker/
├── docker-compose.yml
└── Dockerfile
```

---

## 12.3 — The Domain Model

```java
@Entity
@Table(name = "orders",
       indexes = {
           @Index(columnList = "user_id"),
           @Index(columnList = "status"),
           @Index(columnList = "created_at")
       })
public class Order {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "order_seq")
    @SequenceGenerator(name = "order_seq", sequenceName = "orders_id_seq", allocationSize = 50)
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "status", nullable = false)
    @Enumerated(EnumType.STRING)
    private OrderStatus status;

    @Column(name = "total_amount", nullable = false, precision = 10, scale = 2)
    private BigDecimal totalAmount;

    @OneToMany(mappedBy = "order", cascade = CascadeType.ALL,
               orphanRemoval = true, fetch = FetchType.LAZY)
    private List<OrderItem> items = new ArrayList<>();

    @Column(name = "created_at", nullable = false, updatable = false)
    @CreationTimestamp
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    @UpdateTimestamp
    private LocalDateTime updatedAt;

    @Version
    private Integer version;  // optimistic locking

    @Column(name = "trace_id")
    private String traceId;   // distributed tracing

    protected Order() {}

    public Order(Long userId, List<OrderItem> items) {
        this.userId = userId;
        this.status = OrderStatus.PENDING;
        this.items = items;
        items.forEach(item -> item.setOrder(this));
        this.totalAmount = items.stream()
            .map(i -> i.getUnitPrice().multiply(BigDecimal.valueOf(i.getQuantity())))
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    }
    // getters...
}

public enum OrderStatus {
    PENDING, CONFIRMED, PROCESSING, SHIPPED, DELIVERED, CANCELLED
}
```

---

## 12.4 — Application Configuration

```yaml
# application.yml (base — always loaded)
spring:
  application:
    name: order-service
  jpa:
    open-in-view: false                   # NEVER enable in production
    properties:
      hibernate:
        default_batch_fetch_size: 50      # prevents N+1
        jdbc.batch_size: 50               # bulk inserts
        order_inserts: true
        order_updates: true
  data:
    redis:
      timeout: 2s                         # fail fast if Redis is down

management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,loggers,threaddump,env,conditions
  endpoint:
    health:
      show-details: always
  metrics:
    export:
      prometheus:
        enabled: true
  server:
    port: 8081  # actuator on separate port

server:
  port: 8080
  shutdown: graceful
  tomcat:
    threads:
      max: 200
      min-spare: 20
    accept-count: 100

spring.lifecycle.timeout-per-shutdown-phase: 30s
```

```yaml
# application-prod.yml
spring:
  datasource:
    url: jdbc:postgresql://${DB_HOST:localhost}:5432/orders_db
    username: ${DB_USER}
    password: ${DB_PASS}
    hikari:
      pool-name: orders-db-pool
      maximum-pool-size: 20
      minimum-idle: 5
      connection-timeout: 3000       # fail fast — 3s
      idle-timeout: 300000
      max-lifetime: 600000           # 10 min — less than DB timeout (typically 30min+)
      keepalive-time: 30000
      leak-detection-threshold: 5000 # warn if connection held > 5s

  data:
    redis:
      host: ${REDIS_HOST:localhost}
      port: 6379
      password: ${REDIS_PASS:}
      lettuce:
        pool:
          max-active: 16
          max-idle: 8
          min-idle: 2

logging:
  level:
    root: INFO
    com.example: DEBUG
    org.hibernate.SQL: WARN           # suppress SQL in prod (use slow query log)
```

---

## 12.5 — Structured Logging with Trace IDs

Every production system needs:
1. Structured logs (JSON — parseable by log aggregators)
2. Trace IDs (correlate all logs from one request)

### `logback-spring.xml`

```xml
<?xml version="1.0" encoding="UTF-8"?>
<configuration>

    <springProfile name="prod">
        <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
            <encoder class="net.logstash.logback.encoder.LogstashEncoder">
                <!-- JSON fields: -->
                <customFields>{"service":"order-service","env":"prod"}</customFields>
                <includeMdc>true</includeMdc>  <!-- includes traceId, userId, etc. -->
            </encoder>
        </appender>
    </springProfile>

    <springProfile name="!prod">
        <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
            <encoder>
                <pattern>%d{HH:mm:ss.SSS} [%thread] [%X{traceId:-}] %-5level %logger{36} - %msg%n</pattern>
            </encoder>
        </appender>
    </springProfile>

    <root level="INFO">
        <appender-ref ref="STDOUT"/>
    </root>
</configuration>
```

### `TraceContext` — Thread-Safe Request Correlation

```java
@Component
public class TraceContext {

    private static final String TRACE_ID_KEY = "traceId";
    private static final String USER_ID_KEY  = "userId";

    public String generateTraceId() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    public void set(String traceId, String userId) {
        MDC.put(TRACE_ID_KEY, traceId);
        if (userId != null) MDC.put(USER_ID_KEY, userId);
    }

    public String getTraceId() {
        return MDC.get(TRACE_ID_KEY);
    }

    public void clear() {
        MDC.clear();
    }
}
```

### `TraceIdFilter` — Sets Trace ID on Every Request

```java
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceIdFilter extends OncePerRequestFilter {

    private static final String TRACE_HEADER = "X-Trace-Id";

    @Autowired private TraceContext traceContext;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain)
        throws ServletException, IOException {

        String traceId = request.getHeader(TRACE_HEADER);
        if (traceId == null || traceId.isBlank()) {
            traceId = traceContext.generateTraceId();
        }

        String userId = extractUserId(request);
        traceContext.set(traceId, userId);
        response.setHeader(TRACE_HEADER, traceId);   // echo back in response

        try {
            chain.doFilter(request, response);
        } finally {
            traceContext.clear();  // CRITICAL: must clear MDC — thread is reused in pool!
        }
    }

    private String extractUserId(HttpServletRequest request) {
        // Extract from JWT / session / security context
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null ? auth.getName() : null;
    }
}
```

### Propagating Trace IDs to Async Threads

```java
// Without this, @Async threads have no MDC context:
@Configuration
@EnableAsync
public class AsyncConfig implements AsyncConfigurer {

    @Override
    public Executor getAsyncExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(4);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(200);
        executor.setThreadNamePrefix("order-async-");
        executor.setTaskDecorator(task -> {
            // Capture MDC BEFORE task runs (on HTTP thread):
            Map<String, String> contextMap = MDC.getCopyOfContextMap();
            return () -> {
                // Restore MDC on the ASYNC thread:
                if (contextMap != null) MDC.setContextMap(contextMap);
                try {
                    task.run();
                } finally {
                    MDC.clear();  // clean up async thread's MDC
                }
            };
        });
        executor.setRejectedExecutionHandler(
            new ThreadPoolExecutor.CallerRunsPolicy()  // backpressure
        );
        executor.initialize();
        return executor;
    }

    @Override
    public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
        return (ex, method, params) ->
            log.error("[async] Unhandled exception in {}: {}", method.getName(), ex.getMessage(), ex);
    }
}
```

---

## 12.6 — Redis Caching

```java
@Configuration
@EnableCaching
public class CacheConfig {

    @Bean
    public RedisCacheManager cacheManager(RedisConnectionFactory connectionFactory) {
        RedisCacheConfiguration defaultConfig = RedisCacheConfiguration.defaultCacheConfig()
            .entryTtl(Duration.ofMinutes(15))
            .serializeKeysWith(
                RedisSerializationContext.SerializationPair
                    .fromSerializer(new StringRedisSerializer()))
            .serializeValuesWith(
                RedisSerializationContext.SerializationPair
                    .fromSerializer(new GenericJackson2JsonRedisSerializer()))
            .disableCachingNullValues();

        Map<String, RedisCacheConfiguration> cacheConfigs = new HashMap<>();
        cacheConfigs.put("orders",    defaultConfig.entryTtl(Duration.ofMinutes(5)));
        cacheConfigs.put("user-stats", defaultConfig.entryTtl(Duration.ofHours(1)));

        return RedisCacheManager.builder(connectionFactory)
            .cacheDefaults(defaultConfig)
            .withInitialCacheConfigurations(cacheConfigs)
            .build();
    }
}
```

---

## 12.7 — The Service Layer

```java
@Service
@Slf4j
@RequiredArgsConstructor
public class OrderService {

    private final OrderRepository orderRepository;
    private final OrderEventProcessor eventProcessor;
    private final MeterRegistry meterRegistry;

    // Cache individual orders, evict on status change:
    @Cacheable(value = "orders", key = "#id", unless = "#result == null")
    @Transactional(readOnly = true)
    public OrderResponse getOrder(Long id) {
        log.debug("Fetching order id={}", id);
        return orderRepository.findById(id)
            .map(OrderResponse::from)
            .orElseThrow(() -> new OrderNotFoundException(id));
    }

    @Transactional
    public OrderResponse createOrder(CreateOrderRequest request, Long userId) {
        log.info("Creating order for userId={} items={}", userId, request.getItems().size());

        Order order = new Order(userId, buildOrderItems(request));
        order.setTraceId(MDC.get("traceId"));
        Order saved = orderRepository.save(order);

        // Metrics:
        meterRegistry.counter("orders.created",
            "userId", String.valueOf(userId)).increment();
        meterRegistry.summary("orders.value").record(saved.getTotalAmount().doubleValue());

        // Async processing — fire-and-forget:
        eventProcessor.processOrderCreated(saved.getId());

        log.info("Order created id={} total={}", saved.getId(), saved.getTotalAmount());
        return OrderResponse.from(saved);
    }

    @Transactional
    @CacheEvict(value = "orders", key = "#id")
    public OrderResponse updateStatus(Long id, OrderStatus newStatus, Long userId) {
        log.info("Updating order id={} to status={}", id, newStatus);

        Order order = orderRepository.findByIdWithLock(id)
            .orElseThrow(() -> new OrderNotFoundException(id));

        validateStatusTransition(order.getStatus(), newStatus);
        order.setStatus(newStatus);

        log.info("Order id={} status updated: {} → {}", id, order.getStatus(), newStatus);
        return OrderResponse.from(order);
    }

    @Transactional(readOnly = true)
    public Page<OrderResponse> listOrders(Long userId, Pageable pageable) {
        return orderRepository.findByUserId(userId, pageable)
            .map(OrderResponse::from);
    }

    private void validateStatusTransition(OrderStatus from, OrderStatus to) {
        // Finite state machine validation
        Map<OrderStatus, Set<OrderStatus>> allowed = Map.of(
            PENDING,    Set.of(CONFIRMED, CANCELLED),
            CONFIRMED,  Set.of(PROCESSING, CANCELLED),
            PROCESSING, Set.of(SHIPPED),
            SHIPPED,    Set.of(DELIVERED)
        );
        if (!allowed.getOrDefault(from, Set.of()).contains(to)) {
            throw new InvalidStatusTransitionException(from, to);
        }
    }
}
```

---

## 12.8 — Async Event Processing with Retry

```java
@Service
@Slf4j
@RequiredArgsConstructor
public class OrderEventProcessor {

    private final OrderRepository orderRepository;
    private final PaymentClient paymentClient;
    private final NotificationClient notificationClient;
    private final MeterRegistry meterRegistry;

    @Async  // Runs on "order-async-" thread pool (configured in AsyncConfig)
    public CompletableFuture<Void> processOrderCreated(Long orderId) {
        log.info("Processing order created event for orderId={}", orderId);

        return CompletableFuture.runAsync(() -> {
            try {
                chargePaymentWithRetry(orderId);
                sendConfirmationEmail(orderId);
                updateOrderStatus(orderId, OrderStatus.CONFIRMED);
                meterRegistry.counter("orders.processed").increment();

            } catch (Exception e) {
                log.error("Failed to process order orderId={}: {}", orderId, e.getMessage(), e);
                meterRegistry.counter("orders.processing.failed").increment();
                markOrderFailed(orderId);
            }
        });
    }

    private void chargePaymentWithRetry(Long orderId) {
        int maxAttempts = 3;
        long backoffMs = 500;

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                log.info("Payment attempt {}/{} for orderId={}", attempt, maxAttempts, orderId);
                paymentClient.charge(orderId);
                return;  // success

            } catch (TransientPaymentException e) {
                if (attempt == maxAttempts) {
                    log.error("Payment failed after {} attempts for orderId={}", maxAttempts, orderId);
                    throw new PaymentFailedException(orderId, e);
                }
                log.warn("Transient payment error, retrying in {}ms (attempt {})",
                    backoffMs, attempt);
                sleepQuietly(backoffMs * (1L << (attempt - 1)));  // exponential backoff

            } catch (PermanentPaymentException e) {
                log.error("Permanent payment failure for orderId={}: {}", orderId, e.getMessage());
                throw e;  // no retry
            }
        }
    }

    @Transactional
    protected void updateOrderStatus(Long orderId, OrderStatus status) {
        orderRepository.updateStatus(orderId, status);
    }

    private void sleepQuietly(long ms) {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
```

---

## 12.9 — HTTP Client with Timeouts and Circuit Breaker

### HTTP Client Configuration

```java
@Configuration
public class HttpClientConfig {

    @Bean
    public RestClient paymentRestClient() {
        // Apache HttpClient with connection pooling and timeouts:
        PoolingHttpClientConnectionManager cm = new PoolingHttpClientConnectionManager();
        cm.setMaxTotal(50);
        cm.setDefaultMaxPerRoute(20);

        CloseableHttpClient httpClient = HttpClients.custom()
            .setConnectionManager(cm)
            .setDefaultRequestConfig(RequestConfig.custom()
                .setConnectTimeout(Timeout.ofSeconds(3))    // TCP connect timeout
                .setResponseTimeout(Timeout.ofSeconds(10))  // read timeout
                .setConnectionRequestTimeout(Timeout.ofSeconds(2)) // pool wait timeout
                .build())
            .build();

        return RestClient.builder()
            .requestFactory(new HttpComponentsClientHttpRequestFactory(httpClient))
            .baseUrl("${payment.service.url}")
            .defaultHeader("Content-Type", "application/json")
            .defaultHeader("Accept", "application/json")
            .build();
    }
}
```

### Payment Client with Circuit Breaker

```java
@Component
@Slf4j
@RequiredArgsConstructor
public class PaymentClient {

    private final RestClient paymentRestClient;
    private final CircuitBreaker circuitBreaker;
    private final MeterRegistry meterRegistry;

    public PaymentResponse charge(Long orderId) {
        return circuitBreaker.executeSupplier(() -> {
            log.info("Calling payment service for orderId={}", orderId);
            long start = System.currentTimeMillis();

            try {
                PaymentResponse response = paymentRestClient.post()
                    .uri("/charge")
                    .body(new ChargeRequest(orderId))
                    .retrieve()
                    .body(PaymentResponse.class);

                long elapsed = System.currentTimeMillis() - start;
                meterRegistry.timer("payment.charge.latency").record(elapsed, MILLISECONDS);
                log.info("Payment successful for orderId={} in {}ms", orderId, elapsed);
                return response;

            } catch (HttpClientErrorException e) {
                log.error("Payment client error for orderId={}: {} {}", orderId,
                    e.getStatusCode(), e.getResponseBodyAsString());
                if (e.getStatusCode() == HttpStatus.UNPROCESSABLE_ENTITY) {
                    throw new PermanentPaymentException("Payment rejected: " + e.getResponseBodyAsString());
                }
                throw new TransientPaymentException("Payment service error", e);

            } catch (ResourceAccessException e) {
                log.error("Payment service unreachable for orderId={}: {}", orderId, e.getMessage());
                throw new TransientPaymentException("Payment service unreachable", e);
            }
        });
    }
}
```

### Circuit Breaker Configuration (Resilience4j)

```java
@Configuration
public class CircuitBreakerConfig {

    @Bean
    public CircuitBreaker paymentCircuitBreaker(CircuitBreakerRegistry registry) {
        return registry.circuitBreaker("payment-service",
            io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.custom()
                .failureRateThreshold(50)            // open if 50%+ failures in window
                .waitDurationInOpenState(Duration.ofSeconds(30)) // wait before half-open
                .slidingWindowSize(10)               // count last 10 calls
                .minimumNumberOfCalls(5)             // min calls before evaluating
                .permittedNumberOfCallsInHalfOpenState(3) // test 3 calls in half-open
                .recordExceptions(TransientPaymentException.class,
                                  ResourceAccessException.class)
                .ignoreExceptions(PermanentPaymentException.class)
                .build());
    }
}
```

### Circuit Breaker State Machine

```
States:
  CLOSED   → Normal operation. Count failures.
  OPEN     → Fail fast. No calls to downstream. Error returned immediately.
  HALF_OPEN → Tentatively allow N test calls.

Transitions:
  CLOSED: failure rate > threshold  → OPEN
  OPEN:   waitDuration elapsed      → HALF_OPEN
  HALF_OPEN: N test calls succeed   → CLOSED
  HALF_OPEN: any test call fails    → OPEN (back to waiting)

Without circuit breaker:
  DB/payment slow → all threads blocked waiting
  → thread pool exhausted → all requests fail

With circuit breaker:
  DB/payment slow → failures accumulate → CB OPENS
  → subsequent requests fail IMMEDIATELY (no waiting)
  → thread pool stays available for healthy operations
  → system degrades gracefully instead of cascading failure
```

---

## 12.10 — Metrics with Micrometer

```java
@Service
@Slf4j
@RequiredArgsConstructor
public class OrderService {

    private final MeterRegistry meterRegistry;

    // Counter: total orders created
    // Timer: order creation latency
    // Gauge: current pending orders count

    @PostConstruct
    public void initMetrics() {
        // Gauge: reads a value on demand (not incremented)
        Gauge.builder("orders.pending.count", orderRepository,
                      repo -> repo.countByStatus(PENDING))
             .description("Number of pending orders")
             .register(meterRegistry);
    }

    public OrderResponse createOrder(CreateOrderRequest req, Long userId) {
        return Timer.builder("orders.create.latency")
            .description("Time to create an order")
            .tag("userId", String.valueOf(userId))
            .register(meterRegistry)
            .record(() -> {
                // ... actual creation logic
                meterRegistry.counter("orders.created",
                    "status", "success").increment();
                return result;
            });
    }
}
```

### Exposing Metrics to Prometheus

```yaml
# pom.xml dependencies:
# micrometer-registry-prometheus (auto-configures /actuator/prometheus endpoint)

# Prometheus scrape config:
scrape_configs:
  - job_name: 'order-service'
    metrics_path: '/actuator/prometheus'
    static_configs:
      - targets: ['order-service:8081']
    scrape_interval: 15s
```

### Custom Metrics to Always Track

```java
// In any service/component — register these for production:

// Request rate:
meterRegistry.counter("http.requests", "endpoint", "/api/orders", "method", "POST")

// Latency percentiles:
Timer.builder("db.query.latency")
    .publishPercentiles(0.5, 0.95, 0.99)  // p50, p95, p99
    .register(meterRegistry)

// Error rate:
meterRegistry.counter("errors", "type", "payment_failure", "severity", "critical")

// Queue depth:
Gauge.builder("async.queue.depth", executor, e -> e.getQueue().size())
     .register(meterRegistry)

// Connection pool:
// HikariCP auto-registers: hikaricp.connections.active, .idle, .pending
```

### Grafana Dashboard Queries (PromQL)

```promql
# Request rate (req/s):
rate(orders_created_total[5m])

# Error rate (%):
rate(errors_total{severity="critical"}[5m]) / rate(http_requests_total[5m]) * 100

# p99 latency:
histogram_quantile(0.99, rate(orders_create_latency_seconds_bucket[5m]))

# DB connection pool utilization:
hikaricp_connections_active / hikaricp_connections_max * 100

# Async queue depth:
async_queue_depth
```

---

## 12.11 — Health Checks

```java
@Component
@RequiredArgsConstructor
public class PaymentServiceHealthIndicator implements HealthIndicator {

    private final PaymentClient paymentClient;
    private final CircuitBreaker circuitBreaker;

    @Override
    public Health health() {
        CircuitBreaker.State cbState = circuitBreaker.getState();

        Health.Builder builder = switch (cbState) {
            case CLOSED     -> Health.up();
            case HALF_OPEN  -> Health.status("DEGRADED");
            case OPEN       -> Health.down();
            default         -> Health.unknown();
        };

        builder
            .withDetail("circuitBreaker", cbState.name())
            .withDetail("failureRate", circuitBreaker.getMetrics().getFailureRate() + "%")
            .withDetail("callsInWindow", circuitBreaker.getMetrics().getNumberOfBufferedCalls());

        return builder.build();
    }
}

@Component
@RequiredArgsConstructor
public class AsyncQueueHealthIndicator implements HealthIndicator {

    private final ThreadPoolTaskExecutor asyncExecutor;

    @Override
    public Health health() {
        int queueSize  = asyncExecutor.getThreadPoolExecutor().getQueue().size();
        int queueCap   = asyncExecutor.getQueueCapacity();
        double fillPct = (double) queueSize / queueCap * 100;

        if (fillPct > 80) {
            return Health.down()
                .withDetail("queueSize", queueSize)
                .withDetail("queueCapacity", queueCap)
                .withDetail("fillPercent", fillPct)
                .withDetail("warning", "Async queue nearly full — processing falling behind")
                .build();
        }
        return Health.up()
            .withDetail("queueSize", queueSize)
            .withDetail("activeThreads", asyncExecutor.getActiveCount())
            .build();
    }
}
```

---

## 12.12 — Global Exception Handler

```java
@RestControllerAdvice
@Slf4j
public class GlobalExceptionHandler {

    @ExceptionHandler(OrderNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ErrorResponse handleNotFound(OrderNotFoundException ex, HttpServletRequest req) {
        log.warn("Order not found: {} path={}", ex.getMessage(), req.getRequestURI());
        return ErrorResponse.of("ORDER_NOT_FOUND", ex.getMessage(), MDC.get("traceId"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ErrorResponse handleValidation(MethodArgumentNotValidException ex) {
        List<String> errors = ex.getBindingResult().getFieldErrors().stream()
            .map(e -> e.getField() + ": " + e.getDefaultMessage())
            .collect(toList());
        return ErrorResponse.of("VALIDATION_FAILED", errors.toString(), MDC.get("traceId"));
    }

    @ExceptionHandler(OptimisticLockingFailureException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    public ErrorResponse handleConflict(OptimisticLockingFailureException ex) {
        log.warn("Optimistic lock conflict: {}", ex.getMessage());
        return ErrorResponse.of("CONCURRENT_MODIFICATION",
            "This resource was modified by another request. Please retry.",
            MDC.get("traceId"));
    }

    @ExceptionHandler(CallNotPermittedException.class)  // Circuit Breaker OPEN
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    public ErrorResponse handleCircuitOpen(CallNotPermittedException ex) {
        log.warn("Circuit breaker OPEN: {}", ex.getMessage());
        return ErrorResponse.of("SERVICE_UNAVAILABLE",
            "Payment service is temporarily unavailable. Please retry later.",
            MDC.get("traceId"));
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ErrorResponse handleGeneric(Exception ex, HttpServletRequest req) {
        log.error("Unhandled exception on {}: {}", req.getRequestURI(), ex.getMessage(), ex);
        return ErrorResponse.of("INTERNAL_ERROR",
            "An unexpected error occurred. TraceId: " + MDC.get("traceId"),
            MDC.get("traceId"));
    }
}
```

---

## 12.13 — Scheduled Jobs

```java
@Component
@Slf4j
@RequiredArgsConstructor
public class StaleOrderCleaner {

    private final OrderRepository orderRepository;
    private final MeterRegistry meterRegistry;

    // Cancel orders that have been PENDING for > 30 minutes
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000) // every minute
    @Transactional
    public void cancelStaleOrders() {
        log.debug("Running stale order cleanup");
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(30);

        int cancelled = orderRepository.cancelPendingOrdersBefore(cutoff);

        if (cancelled > 0) {
            log.info("Cancelled {} stale pending orders older than {}", cancelled, cutoff);
            meterRegistry.counter("orders.cancelled.stale").increment(cancelled);
        }
    }

    // Daily report at 2 AM
    @Scheduled(cron = "0 0 2 * * ?")
    @Transactional(readOnly = true)
    public void generateDailyReport() {
        log.info("Generating daily order report");
        // ... report logic
    }
}
```

### Configuring the Scheduler Thread Pool

```java
@Configuration
public class SchedulerConfig implements SchedulingConfigurer {

    @Override
    public void configureTasks(ScheduledTaskRegistrar registrar) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(4);  // 4 scheduler threads (default is 1 — tasks can block each other!)
        scheduler.setThreadNamePrefix("scheduler-");
        scheduler.setErrorHandler(t ->
            log.error("Scheduled task error: {}", t.getMessage(), t));
        scheduler.initialize();
        registrar.setTaskScheduler(scheduler);
    }
}
```

---

## 12.14 — Docker and Docker Compose

### `Dockerfile`

```dockerfile
# Multi-stage build — small production image
FROM eclipse-temurin:21-jdk-alpine AS builder
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN ./mvnw package -DskipTests

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# Non-root user (security):
RUN addgroup -S appgroup && adduser -S appuser -G appgroup
USER appuser

COPY --from=builder /app/target/*.jar app.jar

# JVM tuning for containers:
ENV JAVA_OPTS="-XX:+UseContainerSupport \
               -XX:MaxRAMPercentage=75.0 \
               -XX:+UseG1GC \
               -XX:MaxGCPauseMillis=200 \
               -XX:+HeapDumpOnOutOfMemoryError \
               -XX:HeapDumpPath=/tmp/heap.hprof \
               -Xlog:gc*:file=/tmp/gc.log:time,uptime \
               -Djava.security.egd=file:/dev/urandom"

EXPOSE 8080 8081
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar app.jar"]
```

### `docker-compose.yml`

```yaml
version: '3.9'

services:
  app:
    build: .
    ports:
      - "8080:8080"
      - "8081:8081"
    environment:
      SPRING_PROFILES_ACTIVE: prod
      DB_HOST: postgres
      DB_USER: orders
      DB_PASS: secret
      REDIS_HOST: redis
    depends_on:
      postgres:
        condition: service_healthy
      redis:
        condition: service_healthy
    healthcheck:
      test: ["CMD", "wget", "-q", "-O-", "http://localhost:8081/actuator/health"]
      interval: 10s
      timeout: 5s
      retries: 3
      start_period: 30s
    deploy:
      resources:
        limits:
          memory: 512m

  postgres:
    image: postgres:16-alpine
    environment:
      POSTGRES_DB: orders_db
      POSTGRES_USER: orders
      POSTGRES_PASSWORD: secret
    ports:
      - "5432:5432"
    volumes:
      - postgres_data:/var/lib/postgresql/data
    command: >
      postgres
        -c max_connections=100
        -c shared_buffers=256MB
        -c log_min_duration_statement=100  # log slow queries > 100ms
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U orders"]
      interval: 5s
      timeout: 3s
      retries: 5

  redis:
    image: redis:7-alpine
    ports:
      - "6379:6379"
    command: redis-server --maxmemory 256mb --maxmemory-policy allkeys-lru
    healthcheck:
      test: ["CMD", "redis-cli", "ping"]
      interval: 5s
      timeout: 3s
      retries: 5

  prometheus:
    image: prom/prometheus:latest
    ports:
      - "9090:9090"
    volumes:
      - ./docker/prometheus.yml:/etc/prometheus/prometheus.yml

  grafana:
    image: grafana/grafana:latest
    ports:
      - "3000:3000"
    depends_on:
      - prometheus

volumes:
  postgres_data:
```

---

## 12.15 — Now We Break It

This is where learning happens. Start the full stack (`docker-compose up`) and simulate each failure.

### Failure 1: Database Slowdown

**Simulate:**
```sql
-- Connect to PostgreSQL:
docker exec -it postgres psql -U orders orders_db

-- Simulate slow query:
ALTER TABLE orders SET (autovacuum_enabled = off);

-- Simulate lock contention (run in separate session):
BEGIN;
SELECT * FROM orders WHERE status = 'PENDING' FOR UPDATE;
-- Don't commit — holds locks
```

Or use `tc` to add network delay:
```bash
docker exec orders-postgres tc qdisc add dev eth0 root netem delay 500ms
```

**What you observe:**
```
logs: "HikariPool-1 - Connection is not available, request timed out after 3000ms"
metrics: hikaricp_connections_pending > 0
         hikaricp_connections_active = maximumPoolSize (all in use)
         orders_create_latency p99 spikes to 3000ms+
health: /actuator/health → {"status":"DOWN","db":{"status":"DOWN"}}
```

**Trace the cascade:**
```
DB responds in 500ms
→ Each DB call takes 500ms
→ Thread pool: 200 threads, each request takes 500ms
→ At 400 req/s: 400 × 0.5s = 200 concurrent threads needed → pool saturated
→ 201st request: waits for thread (connectionTimeout=3s)
→ Returns 503 or exception

Thread dump (jcmd <pid> Thread.print | grep -c "BLOCKED"):
→ All 200 Tomcat threads WAITING on DB response
```

**Diagnose from tools:**
```bash
# Thread dump to see what threads are doing:
jcmd $(pgrep java) Thread.print | grep -B1 "BLOCKED\|WAITING" | head -50

# Metrics in real-time:
curl -s http://localhost:8081/actuator/metrics/hikaricp.connections.pending

# Which queries are slow (PostgreSQL):
SELECT query, calls, mean_exec_time, total_exec_time
FROM pg_stat_statements
ORDER BY mean_exec_time DESC
LIMIT 10;
```

**Fix:**
- Add connection timeout to DB calls (`hikari.connection-timeout`)
- Add circuit breaker on DB-heavy paths
- Index missing columns
- Increase connection pool size (if DB can handle it)
- Scale DB read replicas for read load

---

### Failure 2: Database Outage (Complete)

**Simulate:**
```bash
docker stop postgres
```

**What you observe:**
```
Immediately: HikariCP tries to create/validate connections → fails
             All new requests get: "Unable to acquire connection from pool"
             Spring health: db status = DOWN
             Circuit breaker (if configured) → OPEN

If OSIV is accidentally enabled:
  Error at start of request (connection acquired before any code runs)
  → All requests fail immediately

If OSIV disabled (correct):
  Error at first DB call
  → Exception flows up to GlobalExceptionHandler
  → 503 returned with traceId
```

**What logs say:**
```
[ERROR] HikariPool-1 - Failed to validate connection com.zaxxer.hikari.pool.PoolEntry
        (This connection has been closed.)
[ERROR] Unable to acquire JDBC Connection; nested exception is
        com.zaxxer.hikari.pool.HikariPool$PoolInitializationException
```

**Fix:**
- Health check `/actuator/health` → monitored by load balancer → routes around failed instance
- Circuit breaker opens → fail fast instead of waiting 30s per request
- Application continues serving cached responses (Redis) where possible:

```java
@Cacheable(value = "orders", key = "#id", unless = "#result == null")
@Transactional(readOnly = true)
public OrderResponse getOrder(Long id) {
    // If DB is down and cache has it → still serves stale data
    return orderRepository.findById(id)
        .map(OrderResponse::from)
        .orElseThrow(() -> new OrderNotFoundException(id));
}
```

**Recovery when DB comes back:**
- HikariCP auto-reconnects (polls with `keepalive-time`)
- Spring health flips back to UP
- Circuit breaker enters HALF_OPEN → tests 3 calls → CLOSED

---

### Failure 3: Thread Pool Exhaustion

**Simulate:**
```java
// Add a slow endpoint that holds threads:
@GetMapping("/slow")
public String slow() throws InterruptedException {
    Thread.sleep(10_000);  // hold thread for 10 seconds
    return "done";
}
```

Then hammer it:
```bash
ab -n 10000 -c 300 http://localhost:8080/api/slow
```

**What you observe:**
```
After 200 concurrent slow requests:
  Tomcat thread pool exhausted (max=200)
  All subsequent requests wait in accept queue (up to accept-count=100)
  After that: TCP RST — connection refused at OS level

curl http://localhost:8080/api/orders/1
→ "Failed to connect" or very long wait

Actuator still accessible (on port 8081, separate connector):
  /actuator/health → {"status":"UP"} (app is up, just can't process)
  /actuator/threaddump → ALL threads show TIMED_WAITING at Thread.sleep
```

**Thread dump analysis:**
```bash
jcmd $(pgrep java) Thread.print | grep -A 10 "http-nio-8080-exec"

Output:
"http-nio-8080-exec-1" TIMED_WAITING
  at java.lang.Thread.sleep(...)
  at com.example.OrderController.slow(OrderController.java:45)

"http-nio-8080-exec-2" TIMED_WAITING
  at java.lang.Thread.sleep(...)
  ...
(200 threads all sleeping)
```

**Fix:**
- Add timeout to slow operations:
```java
@GetMapping("/slow")
public CompletableFuture<String> slow() {
    return CompletableFuture.supplyAsync(() -> longOperation(), asyncExecutor)
        .orTimeout(5, TimeUnit.SECONDS)
        .exceptionally(ex -> "timeout");
}
```
- Separate thread pools for different operations
- Add timeouts on all downstream calls

---

### Failure 4: Downstream Service Timeout (Retry Storm)

**Simulate:** Make payment service artificially slow:
```bash
docker exec payment-service tc qdisc add dev eth0 root netem delay 8000ms
```

**What you observe without circuit breaker:**
```
Order creation: POST /api/orders
→ Async processor calls payment service
→ Payment takes 8s (read timeout = 10s)
→ Each retry: wait 8s
→ 3 retries × 8s = 24s total
→ Meanwhile: many orders queued, each waiting 24s
→ Async thread pool exhausts
→ Order creation starts timing out

Retry storm:
  100 failed orders retry simultaneously
  → payment service gets 300 requests (100 × 3 retries)
  → payment service overwhelmed
  → latency increases further
  → more retries
  → cascading amplification
```

**What logs say:**
```
[WARN] Transient payment error, retrying in 500ms (attempt 1) orderId=1001
[WARN] Transient payment error, retrying in 1000ms (attempt 2) orderId=1001
[ERROR] Payment failed after 3 attempts for orderId=1001
[WARN] Transient payment error, retrying in 500ms (attempt 1) orderId=1002
... (100 more)
```

**Fix — Circuit Breaker + Jitter:**
```java
// Add jitter to prevent synchronized retries:
private long jitteredBackoff(int attempt) {
    long baseMs = 500 * (1L << (attempt - 1));
    long jitter  = (long)(Math.random() * baseMs);  // random between 0 and baseMs
    return baseMs + jitter;
    // attempt 1: 500-1000ms
    // attempt 2: 1000-2000ms
    // attempt 3: 2000-4000ms
    // Prevents synchronized retry waves
}
```

With circuit breaker:
```
50%+ failures in 10-call window → circuit OPENS
→ Subsequent payment calls fail IMMEDIATELY (no 8s wait)
→ Thread pool freed immediately
→ System degraded but functional
→ Orders queued for later retry when circuit closes
```

---

### Failure 5: Memory Leak

**Simulate:**
```java
// "Accidentally" cache everything forever:
@Component
public class UserSessionCache {
    // Static map — grows forever with each unique user:
    private static final Map<String, UserSession> sessions = new HashMap<>();

    public void store(String sessionId, UserSession session) {
        sessions.put(sessionId, session);  // never evicted
    }
}
```

**What you observe:**
```
Hour 1: heap usage 200MB
Hour 4: heap usage 400MB
Hour 8: heap usage 700MB
Hour 12: OutOfMemoryError: Java heap space
          JVM crashes (if no heap dump on OOM)
```

**Early warning signals:**
```bash
# Watch heap usage via JFR:
jcmd $(pgrep java) JFR.start duration=60s filename=/tmp/recording.jfr

# Or metrics:
curl http://localhost:8081/actuator/metrics/jvm.memory.used
# {"measurements":[{"statistic":"VALUE","value":734003200}]}  ← growing

# GC logs show increasing Full GC frequency as heap pressure grows:
[gc] GC(100) Pause Full (Ergonomics) 900M->800M(1024M) 8500ms
# GC is recovering less and less memory each time
```

**Diagnosis with heap dump:**
```bash
# Capture heap dump:
jcmd $(pgrep java) GC.heap_dump /tmp/heap.hprof

# Open in Eclipse MAT → Dominator Tree:
# → UserSessionCache$sessions 650MB (89% of heap!)
# → 5,000,000 UserSession objects retained
# → Root: static field UserSessionCache.sessions
```

**Fix:**
```java
// Use Caffeine cache with TTL and size limit:
@Bean
public Cache<String, UserSession> sessionCache() {
    return Caffeine.newBuilder()
        .maximumSize(10_000)
        .expireAfterWrite(30, TimeUnit.MINUTES)
        .build();
}
```

---

### Failure 6: Deadlock

**Simulate:**
```java
// Two methods lock resources in opposite orders:
@Transactional
public void transferFunds(Long fromId, Long toId, BigDecimal amount) {
    // Thread A: locks account 1, then tries to lock account 2
    // Thread B: locks account 2, then tries to lock account 1
    Account from = accountRepo.findByIdForUpdate(fromId);  // LOCK
    Account to   = accountRepo.findByIdForUpdate(toId);    // LOCK (may deadlock!)
    from.debit(amount);
    to.credit(amount);
}
```

**What you observe:**
```
Two concurrent transfers: A→B and B→A
→ PostgreSQL detects deadlock
→ Kills one transaction: "ERROR: deadlock detected"
→ Spring throws: CannotAcquireLockException
→ One transfer rolls back, the other succeeds
```

**PostgreSQL deadlock detection log:**
```
DETAIL: Process 12345 waits for ShareLock on transaction 67890;
        blocked by process 23456.
        Process 23456 waits for ShareLock on transaction 12345;
        blocked by process 12345.
HINT:   See server log for query details.
```

**Fix — Consistent Lock Ordering:**
```java
@Transactional
public void transferFunds(Long fromId, Long toId, BigDecimal amount) {
    // Always lock in ascending ID order:
    Long firstId  = Math.min(fromId, toId);
    Long secondId = Math.max(fromId, toId);

    Account first  = accountRepo.findByIdForUpdate(firstId);
    Account second = accountRepo.findByIdForUpdate(secondId);

    Account from = fromId.equals(firstId) ? first : second;
    Account to   = toId.equals(firstId)   ? first : second;

    from.debit(amount);
    to.credit(amount);
}
```

---

### Failure 7: Redis Cache Stampede

**Simulate:**
```
Cache TTL for popular order summary = 5 minutes
At exactly 5 minutes: cache expires for 1000 users viewing the same data
→ All 1000 requests simultaneously miss cache
→ All 1000 hit the database with the same query
→ Database: 1000 × 200ms queries = 200 seconds of load in 1 second
→ Connection pool exhausted
```

**Fix — Cache Lock / `@Cacheable(sync = true)`:**
```java
@Cacheable(value = "order-summary", key = "#userId", sync = true)
// sync = true: only one thread computes the value on cache miss
// Others wait for the first computation
// → 1 DB hit instead of 1000
@Transactional(readOnly = true)
public OrderSummary getOrderSummary(Long userId) {
    return orderRepository.computeSummary(userId);
}
```

Or probabilistic early expiration:
```java
// Extend TTL randomly before actual expiry:
private boolean shouldRefresh(long expiresAt) {
    long remaining = expiresAt - System.currentTimeMillis();
    // Probability of refresh increases as expiry approaches:
    return Math.random() < Math.exp(-remaining / (BETA * avgComputeTimeMs));
}
```

---

### Failure 8: High Concurrent Write Contention

**Simulate:**
```bash
# 500 concurrent requests all trying to update the same hot order:
ab -n 1000 -c 500 -m PUT http://localhost:8080/api/orders/1/status
```

**What you observe:**
```
With optimistic locking (@Version):
  First request: UPDATE orders SET status=?, version=6 WHERE id=1 AND version=5 → SUCCESS
  499 others: UPDATE ... WHERE version=5 → 0 rows affected → OptimisticLockException
  → 499 responses: HTTP 409 Conflict
  → Load test shows 99.8% error rate

With pessimistic locking (FOR UPDATE):
  First request: acquires row lock
  499 others: WAIT (block on DB row lock)
  → Latency spikes to 30+ seconds for last request
  → Connection pool exhausts waiting for row lock
```

**Fix — Queue + Deduplication:**
```java
// For hot resources: serialize writes through a queue
@Async("order-processor")
public CompletableFuture<Void> queueStatusUpdate(Long orderId, OrderStatus status) {
    // Use Redis distributed lock to serialize:
    String lockKey = "order:lock:" + orderId;
    String lockValue = UUID.randomUUID().toString();

    boolean locked = redisTemplate.opsForValue()
        .setIfAbsent(lockKey, lockValue, Duration.ofSeconds(10));

    if (!locked) {
        throw new ConcurrentModificationException("Order update already in progress");
    }

    try {
        orderService.updateStatus(orderId, status, userId);
    } finally {
        // Only release if we own the lock (compare-and-delete):
        String currentValue = (String) redisTemplate.opsForValue().get(lockKey);
        if (lockValue.equals(currentValue)) {
            redisTemplate.delete(lockKey);
        }
    }
    return CompletableFuture.completedFuture(null);
}
```

---

## 12.16 — Production Readiness Checklist

Use this before every deployment:

```
CONFIGURATION:
  ✓ spring.jpa.open-in-view=false
  ✓ All timeouts configured (DB, HTTP client, connection pool)
  ✓ Bounded queues on all thread pools
  ✓ max-lifetime < DB connection timeout
  ✓ server.shutdown=graceful
  ✓ Profiles configured for prod (no debug logging, no H2)

OBSERVABILITY:
  ✓ Structured logging (JSON) enabled for production
  ✓ Trace ID on every request (MDC propagated to async)
  ✓ Metrics: request rate, latency p99, error rate, pool utilization
  ✓ Health checks cover: DB, Redis, downstream services, async queue
  ✓ Actuator on separate port, secured
  ✓ GC logging enabled (-Xlog:gc*)
  ✓ -XX:+HeapDumpOnOutOfMemoryError set

RESILIENCE:
  ✓ Circuit breakers on all downstream HTTP calls
  ✓ Retry with exponential backoff + jitter (not naive retry!)
  ✓ Timeouts on all async operations (CompletableFuture.orTimeout)
  ✓ @Version optimistic locking on entities with concurrent updates
  ✓ Idempotency keys for payment/critical operations

SECURITY:
  ✓ All user inputs validated (@Valid + constraints)
  ✓ PreparedStatements everywhere (no string SQL concatenation)
  ✓ Secrets via environment variables (not in application.yml)
  ✓ Non-root Docker user
  ✓ Actuator endpoints secured

PERFORMANCE:
  ✓ N+1 queries verified absent (SQL logging + test)
  ✓ Database indexes on all WHERE/JOIN columns
  ✓ Pagination on all list endpoints
  ✓ Redis cache for expensive/frequently read data
  ✓ @Transactional(readOnly=true) on all query methods
  ✓ Async for fire-and-forget operations (email, notifications)

JVM:
  ✓ -XX:+UseContainerSupport (for Docker)
  ✓ -XX:MaxRAMPercentage=75.0 (not -Xmx in containers)
  ✓ G1GC or ZGC for latency-sensitive apps
  ✓ SEQUENCE (not IDENTITY) for batch-insert entities
```

---

## 12.17 — Live Debugging Runbook

When the on-call alarm fires at 3am, do this in order:

```
1. CHECK HEALTH (10 seconds):
   curl http://service:8081/actuator/health
   → Which component is DOWN?
   → If all UP but traffic affected: check metrics

2. CHECK METRICS (30 seconds):
   Request rate:    Is traffic lower than usual? (cascade symptom)
   Error rate:      What % of requests are failing?
   Latency p99:     Is it high? Since when?
   Pool utilization: DB pool active/pending > 0? → DB issue
   Async queue depth: Growing? → producer faster than consumer

3. CHECK LOGS (1 minute):
   kubectl logs pod/order-service | grep ERROR | tail -50
   Look for: exception type, traceId, repeated patterns
   Most common patterns:
     HikariCP timeout → DB is slow or pool undersized
     LazyInit exception → OSIV disabled (good) + missing join fetch
     OptimisticLockException → concurrent writes, need retry/backoff
     CircuitBreaker OPEN → downstream failure, check payment/email service

4. THREAD DUMP (2 minutes):
   jcmd <pid> Thread.print > /tmp/threads.txt
   grep -c "BLOCKED" /tmp/threads.txt    → high? deadlock or slow lock
   grep -c "WAITING" /tmp/threads.txt    → check WHAT they wait on
   All on same stack frame? → that operation is the bottleneck

5. HEAP DUMP (if OOM or growing memory):
   jcmd <pid> GC.heap_dump /tmp/heap.hprof
   Open in Eclipse MAT → Dominator Tree → what's retaining memory?

6. QUICK FIXES (while investigating root cause):
   Restart to clear memory leak (temporary)
   Scale horizontally (add pods) to handle load spike
   Kill slow DB queries (pg_cancel_backend)
   POST /actuator/loggers/com.example → set DEBUG (more context)
   Circuit breaker: if downstream is known-broken, trip CB manually

7. ROOT CAUSE:
   Correlate trace ID across service logs
   Find the first error in the chain
   Fix in code, deploy, verify metrics recover
```

---

## 12.18 — Mental Model

```
Production backend = business logic
                   + observability (logs, metrics, traces, health)
                   + resilience (timeouts, retries, circuit breakers, backpressure)
                   + correctness (transactions, locking, idempotency)
                   + operability (graceful shutdown, config externalization, Docker)

Every failure mode follows a pattern:
  Slow downstream → threads block → pool exhausted → cascade failure
  Fix: timeout + circuit breaker + bounded queues

  Memory leak → GC pressure → Full GC → pauses → latency spikes → OOM crash
  Fix: detect with heap dump, fix root cause, bound caches

  Concurrent writes → race condition / deadlock
  Fix: consistent lock ordering / optimistic locking / serialization via queue

  Cache miss storm → DB overload → cascade
  Fix: sync=true / distributed lock / probabilistic early expiration

Observability is not optional. You cannot fix what you cannot see.
Trace ID ties together every log line from one request across all threads.
Metrics show trends before they become incidents.
```

---

## 12.19 — Interview Questions (Production Systems)

1. **A user reports their order is stuck in PENDING. Walk me through how you investigate.**
2. **Your service's p99 latency spiked to 5 seconds. What do you check first?**
3. **The DB connection pool is exhausted. Walk through the cascade and the fix.**
4. **What is a retry storm? How does exponential backoff with jitter help?**
5. **What is a circuit breaker? Draw the state machine. When does it open and close?**
6. **How do you propagate trace IDs across asynchronous operations?**
7. **What is the MDC? What must you always do with it in a thread pool?**
8. **How do you detect a memory leak in a running Java service?**
9. **Your service is receiving 503s from a downstream payment API. What do you do?**
10. **How do you prevent a cache stampede?**
11. **What is the difference between `fixed-delay` and `fixed-rate` for scheduled jobs? Which is safer when jobs are slow?**
12. **How do you gracefully handle a DB outage in a cached read endpoint?**
13. **What is `-XX:+UseContainerSupport` and why is it critical in Docker?**
14. **Why is `MaxRAMPercentage` preferred over `-Xmx` in containers?**
15. **How do you design idempotent endpoints? Why does it matter for retries?**
16. **What JVM flags do you always set in production? Justify each one.**
17. **Your Kubernetes pod gets OOMKilled. What do you do?**
18. **Describe a production incident you'd diagnose with a thread dump.**
19. **What is graceful shutdown and why does `server.shutdown=graceful` matter?**
20. **You see `hikaricp_connections_pending > 0`. What does it mean and what do you check next?**

---

## 12.20 — Summary: The Complete Backend Mental Stack

You've now built a complete mental model of the entire Java backend:

```
Level 1 — Java Runtime:
  .java → javac → bytecode → ClassLoader → JVM → JIT → CPU

Level 2 — Java Language:
  Objects on heap, vtable dispatch, type erasure, generics, threads

Level 3 — Collections + Streams:
  HashMap internals, ConcurrentHashMap, stream laziness, lambda compilation

Level 4 — Concurrency:
  JMM, happens-before, synchronized, volatile, CAS, locks, deadlocks

Level 5 — Executors:
  ThreadPoolExecutor decision tree, CompletableFuture pipeline, ForkJoinPool

Level 6 — JVM Performance:
  GC generations, G1/ZGC, JIT optimization, heap dumps, thread dumps, JFR

Level 7 — Networking:
  TCP, HTTP/1.1 wire format, HTTP/2 multiplexing, TLS, keep-alive, Tomcat NIO

Level 8 — Spring Core:
  IoC, BeanDefinition, refresh(), lifecycle, BeanPostProcessor, proxies

Level 9 — Spring AOP:
  JDK proxy, CGLIB, @Transactional, @Async, @Cacheable, self-invocation trap

Level 10 — Spring Boot:
  Auto-configuration, @Conditional, starters, embedded Tomcat, Actuator

Level 11 — Persistence:
  JDBC, HikariCP, JPA persistence context, dirty checking, N+1, isolation,
  optimistic/pessimistic locking, Spring Data JPA

Level 12 — Production:
  Structured logging, distributed tracing, Micrometer metrics, health checks,
  circuit breakers, retry with jitter, Docker, failure simulation, runbook
```

---

*Experiments to complete before considering the bootcamp done:*

- [ ] Start the full docker-compose stack
- [ ] Create 100 orders via load test (`ab -n 100 -c 10 ...`)
- [ ] View traces in logs: filter by a single traceId, see all SQL + events
- [ ] Simulate DB slowdown: `tc netem delay 500ms`, watch pool metrics saturate
- [ ] Kill PostgreSQL: watch health endpoint flip DOWN, Redis cache still serves reads
- [ ] Trigger circuit breaker: kill payment service, watch CB OPEN, requests fail fast
- [ ] Enable heap dump on OOM: introduce memory leak, run until OOM, analyze hprof
- [ ] Take a thread dump during load: identify the bottleneck operation
- [ ] Add a Grafana dashboard: request rate + p99 latency + error rate + pool utilization
- [ ] Deploy behind a load balancer: simulate rolling restart without dropped requests
