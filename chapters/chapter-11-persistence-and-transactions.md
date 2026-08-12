# Chapter 11 — Persistence + Transactions

> **Goal:** Understand the full persistence stack from raw JDBC through HikariCP,
> JPA, Hibernate's persistence context, Spring Data JPA, the N+1 problem and every
> fix, transaction isolation levels, optimistic vs pessimistic locking, and every
> production failure mode that comes from misunderstanding how objects and
> connections move between layers.

---

## 11.1 — The Full Stack: Spring → JDBC → Database

Every database operation in a Spring app travels through this stack:

```
@Service method with @Transactional
    │
    ▼
Spring's TransactionInterceptor (AOP proxy)
    │  Gets Connection from pool, sets autoCommit=false, binds to ThreadLocal
    ▼
Spring Data JPA Repository method
    │
    ▼
JPA EntityManager (Hibernate implementation)
    │  Manages the Persistence Context (first-level cache)
    │  Generates SQL via Hibernate Dialect
    ▼
Spring's JdbcTemplate / HibernateJdbcCoordinator
    │  Retrieves Connection from TransactionSynchronizationManager (ThreadLocal)
    ▼
JDBC Driver (e.g., PostgreSQL JDBC, MySQL Connector/J)
    │  Sends SQL bytes over TCP socket
    ▼
HikariCP Connection Pool
    │  Manages a pool of real DB connections
    ▼
Database (PostgreSQL / MySQL / Oracle / H2)
    │  Executes SQL, returns ResultSet
    ▼
(Response travels back up the same chain)
```

---

## 11.2 — JDBC: The Foundation

JDBC (Java Database Connectivity) is the standard Java API for database access. Everything else (JPA, Spring Data) sits on top of it.

### Raw JDBC Flow

```java
// 1. Get a connection from the driver:
Connection conn = DriverManager.getConnection(
    "jdbc:postgresql://localhost:5432/mydb",
    "user", "password"
);

// 2. Create a statement:
PreparedStatement ps = conn.prepareStatement(
    "SELECT id, name, email FROM users WHERE id = ?"
);
ps.setLong(1, userId);  // prevent SQL injection — always use prepared statements

// 3. Execute:
ResultSet rs = ps.executeQuery();

// 4. Read results:
while (rs.next()) {
    long id     = rs.getLong("id");
    String name = rs.getString("name");
    String email = rs.getString("email");
    // map to domain object
}

// 5. Close resources (ALWAYS — even on exception):
rs.close();
ps.close();
conn.close();  // returns to pool when using HikariCP
```

### Why Prepared Statements Are Critical

```java
// SQL INJECTION VULNERABILITY — NEVER DO THIS:
String query = "SELECT * FROM users WHERE name = '" + userInput + "'";
// userInput = "'; DROP TABLE users; --"
// Final SQL: SELECT * FROM users WHERE name = ''; DROP TABLE users; --

// SAFE with PreparedStatement:
PreparedStatement ps = conn.prepareStatement(
    "SELECT * FROM users WHERE name = ?"
);
ps.setString(1, userInput);  // userInput is treated as DATA, not SQL
// SQL: SELECT * FROM users WHERE name = '''; DROP TABLE users; --' (escaped)
```

### `DataSource` vs `DriverManager`

```java
// DriverManager: creates NEW connection every call — expensive, not pooled
Connection conn = DriverManager.getConnection(url, user, pass);

// DataSource (HikariCP): returns connection FROM POOL — fast, reused
@Autowired DataSource dataSource;
Connection conn = dataSource.getConnection();  // borrowed from pool
conn.close();  // RETURNED to pool, NOT actually closed
```

### Spring's `JdbcTemplate`

```java
@Service
public class UserDao {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // Query single object:
    public User findById(Long id) {
        return jdbcTemplate.queryForObject(
            "SELECT id, name, email FROM users WHERE id = ?",
            (rs, rowNum) -> new User(rs.getLong("id"), rs.getString("name")),
            id
        );
    }

    // Query list:
    public List<User> findAll() {
        return jdbcTemplate.query(
            "SELECT id, name, email FROM users",
            (rs, rowNum) -> new User(rs.getLong("id"), rs.getString("name"))
        );
    }

    // Update / Insert:
    public int updateEmail(Long id, String email) {
        return jdbcTemplate.update(
            "UPDATE users SET email = ? WHERE id = ?",
            email, id
        );
    }

    // Insert with generated key:
    public Long insert(User user) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO users (name, email) VALUES (?, ?)",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, user.getName());
            ps.setString(2, user.getEmail());
            return ps;
        }, keyHolder);
        return keyHolder.getKey().longValue();
    }
}
```

`JdbcTemplate` handles the boilerplate (open/close statement, iterate ResultSet, handle exceptions) but you write SQL manually.

---

## 11.3 — HikariCP: The Connection Pool

HikariCP is the default (and fastest) connection pool in Spring Boot.

### Why Connection Pools Exist

```
Without pool:
  Every DB operation:
    TCP connect to DB (~5ms)
    + DB authentication (~5ms)
    + Execute query (~5ms)
    + TCP teardown (~1ms)
  Total: ~16ms just for overhead
  For 1000 req/s: 1000 × 10ms overhead = 10,000ms wasted per second

With pool (HikariCP):
  Connections opened ONCE at startup
  Each DB operation:
    Borrow connection from pool (~0.01ms)
    + Execute query (~5ms)
    + Return to pool (~0.01ms)
  Total: ~5ms (no connection setup overhead)
```

### HikariCP Internal Architecture

```
HikariPool
┌──────────────────────────────────────────────────────────────────┐
│  ConcurrentBag (thread-local connection management)              │
│                                                                  │
│  ┌─────────────┐  ┌─────────────┐  ┌─────────────┐            │
│  │ Connection 1│  │ Connection 2│  │ Connection 3│  ...        │
│  │ state: IDLE │  │ state: IN_USE│  │ state: IDLE │            │
│  │ lastUsed: t │  │ lastUsed: t │  │ lastUsed: t │            │
│  └─────────────┘  └─────────────┘  └─────────────┘            │
│                                                                  │
│  Stats: totalConnections=10, activeConnections=1,               │
│         idleConnections=9, pendingThreads=0                     │
└──────────────────────────────────────────────────────────────────┘
```

### ConcurrentBag: The Innovation

HikariCP's `ConcurrentBag` uses thread-local lists for "soft affinity":

```
Thread 1 previously used Connection 3
    → ConcurrentBag first checks Thread 1's local list
    → finds Connection 3 available
    → returns it (no lock needed, no shared state contention!)
    → much faster than a shared queue with a lock

Only if thread-local list is empty:
    → Scan shared list for any IDLE connection
    → CAS to mark as IN_USE
```

### HikariCP Configuration

```yaml
spring:
  datasource:
    url: jdbc:postgresql://localhost:5432/mydb
    username: user
    password: secret
    driver-class-name: org.postgresql.Driver
    hikari:
      pool-name: main-db-pool
      minimum-idle: 5           # min idle connections (default = maximumPoolSize)
      maximum-pool-size: 20     # max total connections (default: 10)
      connection-timeout: 30000 # ms to wait for available connection (default: 30s)
      idle-timeout: 600000      # ms idle before connection discarded (default: 10min)
      max-lifetime: 1800000     # ms max connection age (default: 30min) — must be < DB timeout
      keepalive-time: 30000     # ms between keepalive pings (default: 0 = disabled)
      validation-timeout: 5000  # ms to validate connection
      connection-test-query: SELECT 1  # validation query (not needed for JDBC4+ drivers)
      leak-detection-threshold: 2000   # ms — log if connection held longer (debug leaks)
```

### Connection Pool Sizing

```
For I/O-bound DB calls (most apps):
  maximumPoolSize = number of cores × 2
  (Oversimplified. Correct formula in Chapter 5: cores × (1 + wait/compute ratio))

For PostgreSQL specifically, the PostgreSQL team recommends:
  connections = ((core_count * 2) + effective_spindle_count)
  For 4-core SSD server: (4×2) + 1 = ~9-10

Practical rule: start with 10, measure, scale up if pool is frequently exhausted
```

### Connection Validation and Leaks

```java
// HikariCP validates connections before lending:
hikari.connectionTestQuery = "SELECT 1"
// Runs this before returning a borrowed connection
// If fails (DB restarted): drop old connection, create new one

// Detect connection leaks (connection borrowed but not returned):
hikari.leakDetectionThreshold = 2000  // 2 seconds
// If a connection is held for >2s, log a warning with stack trace
```

### What Happens on Pool Exhaustion

```
All 20 connections in use
    │
    ▼
21st request calls dataSource.getConnection()
    │
    ▼
Thread waits (blocks) for up to connectionTimeout (30s)
    │
    ├── A connection returned within 30s → proceeds
    └── No connection returned in 30s
        → SQLTransientConnectionException: "Unable to acquire connection from pool"
        → HikariCP logs: "Connection is not available, request timed out after 30000ms"
```

**Diagnosing pool exhaustion:**

```bash
# HikariCP metrics via Actuator:
curl http://localhost:8080/actuator/metrics/hikaricp.connections
curl http://localhost:8080/actuator/metrics/hikaricp.connections.active
curl http://localhost:8080/actuator/metrics/hikaricp.connections.pending
# if hikaricp.connections.pending > 0 → pool is saturated
```

---

## 11.4 — JPA and Hibernate: The Abstraction Layer

### What JPA Is

JPA (Jakarta Persistence API) is a specification — a set of interfaces and annotations. Hibernate is the most common implementation.

```
JPA (javax.persistence / jakarta.persistence)
    = Specification (interfaces, annotations)
    
Hibernate
    = Implementation of JPA specification
    = Also has many extensions beyond JPA

EntityManager     ← JPA interface → Hibernate's SessionImpl
EntityManagerFactory ← JPA → Hibernate's SessionFactoryImpl
```

### ORM: The Core Idea

```
Java Object                    Database Row
──────────                     ─────────────
User {                         users table:
  Long id;         ←→          id BIGINT
  String name;     ←→          name VARCHAR(100)
  String email;    ←→          email VARCHAR(255)
  List<Order> orders ←→        orders table (FK: user_id)
}

ORM handles:
  Object → INSERT/UPDATE SQL     (persist, merge)
  SELECT ResultSet → Object      (find, query)
  Object deletion → DELETE SQL   (remove)
  Relationship traversal → JOIN  (lazy/eager loading)
```

### The `@Entity` Class Anatomy

```java
@Entity
@Table(name = "users",
       indexes = @Index(columnList = "email", name = "idx_users_email"),
       uniqueConstraints = @UniqueConstraint(columnNames = "email"))
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE,
                    generator = "user_seq")
    @SequenceGenerator(name = "user_seq", sequenceName = "users_id_seq",
                       allocationSize = 50)  // fetch 50 IDs at once (batch insert friendly)
    private Long id;

    @Column(name = "name", nullable = false, length = 100)
    private String name;

    @Column(name = "email", nullable = false, unique = true)
    private String email;

    @Column(name = "created_at", nullable = false, updatable = false)
    @CreationTimestamp
    private LocalDateTime createdAt;

    @Column(name = "updated_at")
    @UpdateTimestamp
    private LocalDateTime updatedAt;

    @Version
    private Integer version;  // optimistic locking

    @OneToMany(mappedBy = "user",
               cascade = CascadeType.ALL,
               orphanRemoval = true,
               fetch = FetchType.LAZY)
    private List<Order> orders = new ArrayList<>();

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "company_id")
    private Company company;

    // Always provide no-arg constructor for JPA (can be protected):
    protected User() {}

    public User(String name, String email) {
        this.name = name;
        this.email = email;
    }
    // getters...
}
```

---

## 11.5 — The Persistence Context (The Most Important Concept)

The **persistence context** is Hibernate's first-level cache — a unit-of-work pattern. It is the heart of JPA.

### What the Persistence Context Is

```
Persistence Context = a map of entity identity → entity object
                    = the "working area" for a unit of work
                    = scoped to one @Transactional method (by default)

EntityManager em = entityManagerFactory.createEntityManager();
// The em IS the persistence context.
```

```
Persistence Context (during one transaction):

┌──────────────────────────────────────────────────────────────┐
│  Identity Map:                                               │
│  User(id=1)  → User{name="Alice", email="a@b.com"}  MANAGED │
│  User(id=2)  → User{name="Bob",   email="b@c.com"}  MANAGED │
│  Order(id=5) → Order{total=100.00}                  MANAGED │
└──────────────────────────────────────────────────────────────┘
```

### Entity States

```
TRANSIENT    Entity object created with 'new', not known to EntityManager
    │
    │  em.persist(entity)
    ▼
MANAGED      Entity tracked by EntityManager in persistence context
    │        Changes are detected automatically (dirty checking)
    │
    │  em.detach(entity) / clear() / close()
    ▼
DETACHED     Entity no longer tracked. Changes NOT persisted automatically.
             Common in Spring: entity returned from @Transactional method
             → EntityManager closes → entity becomes DETACHED
    │
    │  em.merge(detachedEntity)
    ▼
MANAGED      Back in context with changes merged

    REMOVED  em.remove(entity) → DELETE on flush
```

### Dirty Checking: How Automatic Updates Work

```java
@Transactional
public void updateUserName(Long id, String newName) {
    User user = userRepository.findById(id).get();
    // user is now MANAGED in the persistence context
    // Hibernate stores a SNAPSHOT of the original state

    user.setName(newName);  // modify the Java object
    // NO explicit save() needed!

    // At transaction commit / flush:
    // Hibernate compares current state vs snapshot
    // Detects: name field changed
    // Generates: UPDATE users SET name = ? WHERE id = ?
    // Executes automatically
}
```

```
Dirty Checking Mechanism:

At load time: Hibernate stores snapshot
  snapshot = {id: 1, name: "Alice", email: "a@b.com"}

At flush time: Hibernate compares
  current = {id: 1, name: "AliceUpdated", email: "a@b.com"}
  diff:     name changed!
  SQL:      UPDATE users SET name = 'AliceUpdated' WHERE id = 1
```

This is powerful but has a cost: Hibernate must compare every field of every managed entity at flush time. With hundreds of managed entities in one transaction, this becomes expensive.

### The First-Level Cache

```java
@Transactional
public void demonstrateCache() {
    // Query 1: hits database
    User u1 = userRepository.findById(1L).get();
    // SELECT * FROM users WHERE id = 1  ← goes to DB

    // Query 2: same entity, same persistence context → CACHE HIT
    User u2 = userRepository.findById(1L).get();
    // NO SQL! Returns cached instance from persistence context

    System.out.println(u1 == u2);  // TRUE — same object reference!
}
```

This is why the first-level cache is called an "identity map" — it guarantees that within one persistence context, there's only ONE Java object per database row.

### Flush Modes

Hibernate can flush (write pending changes to DB) at different points:

```
FlushModeType.AUTO (default):
  Flush before: executing a query if changes might affect results
  Flush at: transaction commit

FlushModeType.COMMIT:
  Flush ONLY at transaction commit
  Good for read-heavy transactions with occasional writes
  Risk: queries may see stale data from earlier in the transaction

FlushModeType.ALWAYS:
  Flush before EVERY query
  Safe but expensive

FlushModeType.MANUAL:
  Only flush when you call em.flush() explicitly
  Use: batch processing to control flush timing
```

---

## 11.6 — Lazy Loading: The Double-Edged Sword

### What It Is

```java
@OneToMany(fetch = FetchType.LAZY)  // default for @OneToMany, @ManyToMany
private List<Order> orders;

@ManyToOne(fetch = FetchType.LAZY)  // should always be LAZY for @ManyToOne too
private Company company;
```

When you load a `User`:

```sql
-- Only this SQL fires:
SELECT id, name, email FROM users WHERE id = 1

-- orders is a Hibernate proxy: empty, not loaded
-- When you call user.getOrders():
SELECT * FROM orders WHERE user_id = 1  ← fires NOW (lazy load)
```

### The `LazyInitializationException`

The most common JPA error in Spring:

```java
@Transactional
public User getUser(Long id) {
    return userRepository.findById(id).get();
    // transaction ends here → persistence context closed → entity DETACHED
}

// Controller:
User user = userService.getUser(1L);
user.getOrders();  // BOOM: LazyInitializationException
// "could not initialize proxy - no Session"
// The session (persistence context) is closed. Can't lazy load.
```

### Open Session In View (OSIV) — The Anti-Pattern

Spring Boot enables OSIV by default (`spring.jpa.open-in-view=true`):

```
HTTP Request arrives
    │
    ▼
OpenEntityManagerInViewInterceptor opens EntityManager
    │
    ▼ (EntityManager kept open for entire request)
@Service.getUser() @Transactional  ← transaction
    │
    ▼ (transaction ends, but EntityManager still open)
@Controller returns JSON
    │
    ▼ Jackson serializes: user.getOrders() → lazy loads! (session still open)
    │
    ▼
Response sent → EntityManager closed
```

OSIV **solves** `LazyInitializationException` but at a cost:
- Holds a DB connection for the entire HTTP request duration (not just the transaction)
- Under load: DB connections exhausted
- Lazy queries in the view layer are invisible — performance problems hide

**Best practice:**

```yaml
spring:
  jpa:
    open-in-view: false  # DISABLE OSIV
```

And fix `LazyInitializationException` properly by loading what you need within the transaction.

---

## 11.7 — The N+1 Problem: The Most Common Performance Bug

### What It Is

```java
// Scenario: load all users and their orders

List<User> users = userRepository.findAll();
// SQL: SELECT * FROM users  → returns 100 users

for (User user : users) {
    System.out.println(user.getOrders().size());
    // SQL: SELECT * FROM orders WHERE user_id = ?  ← 1 query per user!
    // Fires 100 times for 100 users
}

// Total: 1 query (users) + N queries (orders) = N+1 queries
// For 100 users: 101 SQL queries!
// For 1000 users: 1001 SQL queries!
```

### Fix 1: JPQL JOIN FETCH

```java
// In your repository:
@Query("SELECT u FROM User u LEFT JOIN FETCH u.orders WHERE u.id IN :ids")
List<User> findByIdsWithOrders(@Param("ids") List<Long> ids);

// Or fetch all:
@Query("SELECT DISTINCT u FROM User u LEFT JOIN FETCH u.orders")
List<User> findAllWithOrders();
```

```sql
-- Generated SQL (ONE query):
SELECT DISTINCT u.*, o.*
FROM users u
LEFT JOIN orders o ON o.user_id = u.id
```

**Caution:** Fetching multiple collections in one FETCH JOIN causes Cartesian product (result set explodes). Use `@EntityGraph` for multiple collections.

### Fix 2: `@EntityGraph`

```java
// Define named entity graph on entity:
@Entity
@NamedEntityGraph(
    name = "User.withOrdersAndItems",
    attributeNodes = {
        @NamedAttributeNode(value = "orders", subgraph = "orders"),
    },
    subgraphs = @NamedSubgraph(
        name = "orders",
        attributeNodes = @NamedAttributeNode("items")
    )
)
public class User { ... }

// Use in repository:
@EntityGraph(value = "User.withOrdersAndItems")
List<User> findAll();

// Or inline (no named graph):
@EntityGraph(attributePaths = {"orders", "orders.items"})
@Query("SELECT u FROM User u")
List<User> findAllWithOrdersAndItems();
```

`@EntityGraph` generates a single SQL query with appropriate LEFT JOINs, avoiding N+1 without the Cartesian product problem of multiple FETCH JOINs.

### Fix 3: Batch Fetching (Hibernate-specific)

```java
@OneToMany(mappedBy = "user", fetch = FetchType.LAZY)
@BatchSize(size = 30)
private List<Order> orders;
```

```
Without @BatchSize:
  User 1 → SELECT orders WHERE user_id = 1
  User 2 → SELECT orders WHERE user_id = 2
  User 3 → SELECT orders WHERE user_id = 3
  ... 100 queries

With @BatchSize(30):
  Users 1-30 → SELECT orders WHERE user_id IN (1,2,3,...,30)  ← 1 query
  Users 31-60 → SELECT orders WHERE user_id IN (31,32,...,60) ← 1 query
  Users 61-90 → SELECT orders WHERE user_id IN (...)          ← 1 query
  Users 91-100 → SELECT orders WHERE user_id IN (...)         ← 1 query
  4 queries total instead of 100!
```

Or globally:

```yaml
spring:
  jpa:
    properties:
      hibernate:
        default_batch_fetch_size: 100
```

### Fix 4: DTO Projection (Best for Read-Only)

```java
// Interface projection:
public interface UserOrderSummary {
    Long getUserId();
    String getUserName();
    Long getOrderCount();
}

// Repository:
@Query("""
    SELECT u.id as userId, u.name as userName, COUNT(o.id) as orderCount
    FROM User u LEFT JOIN u.orders o
    GROUP BY u.id, u.name
    """)
List<UserOrderSummary> findUserOrderSummaries();
```

No entity loaded, no dirty checking, no lazy loading issues. Just raw data projection. **Fastest for read-only queries.**

### Fix 5: Native Query

```java
@Query(value = """
    SELECT u.id, u.name, u.email,
           json_agg(json_build_object('id', o.id, 'total', o.total)) as orders
    FROM users u
    LEFT JOIN orders o ON o.user_id = u.id
    GROUP BY u.id
    """, nativeQuery = true)
List<Object[]> findUsersWithOrdersNative();
```

Use for complex queries that JPQL can't express (window functions, CTEs, DB-specific functions).

### Detecting N+1 in Development

```yaml
spring:
  jpa:
    properties:
      hibernate:
        show_sql: true
        format_sql: true
        # Count queries during tests (detect N+1 automatically):

# Or use p6spy / datasource-proxy to log all queries with stack traces
```

```java
// datasource-proxy bean (add to test config):
@Bean
public DataSource dataSource(DataSourceProperties properties) {
    DataSource original = properties.initializeDataSourceBuilder().build();
    return ProxyDataSourceBuilder.create(original)
        .countQuery()
        .logQueryBySlf4j(DEBUG, "SQL")
        .multiline()
        .build();
}
```

---

## 11.8 — Transaction Isolation Levels

Database transactions provide ACID guarantees. The "I" (Isolation) is configurable.

### Read Phenomena (Problems Without Proper Isolation)

```
Dirty Read:
  Transaction A reads data written by Transaction B that hasn't committed yet.
  If B rolls back: A read data that never existed.

Non-Repeatable Read:
  Transaction A reads row X → value=10
  Transaction B updates row X to value=20, commits
  Transaction A reads row X again → value=20
  Same query, different result within same transaction.

Phantom Read:
  Transaction A queries "SELECT * FROM orders WHERE amount > 100" → 5 rows
  Transaction B inserts a new order with amount=150, commits
  Transaction A queries same → 6 rows
  New row "appeared" within same transaction.

Lost Update:
  Transaction A reads value=10
  Transaction B reads value=10
  Transaction A writes value=15
  Transaction B writes value=12 (overwrites A's update)
  A's update is lost.
```

### The Four Isolation Levels

```
┌───────────────────────────────────────────────────────────────────┐
│ Isolation Level    │ Dirty Read │ Non-Repeatable │ Phantom Read   │
├───────────────────────────────────────────────────────────────────┤
│ READ_UNCOMMITTED   │ Possible   │ Possible       │ Possible       │
│ READ_COMMITTED     │ Prevented  │ Possible       │ Possible       │
│ REPEATABLE_READ    │ Prevented  │ Prevented      │ Possible       │
│ SERIALIZABLE       │ Prevented  │ Prevented      │ Prevented      │
└───────────────────────────────────────────────────────────────────┘

Higher isolation = more consistency = lower concurrency (more locking)
Lower isolation  = less consistency = higher concurrency (fewer locks)
```

### Isolation Level Details

#### `READ_UNCOMMITTED` (Never use in production)

```
Transaction A: UPDATE users SET balance = 0 WHERE id = 1
Transaction B: SELECT balance FROM users WHERE id = 1 → reads 0 (uncommitted!)
Transaction A: ROLLBACK → balance is back to original

Transaction B read data that never committed. This is a dirty read.
Use case: none in practice. Dangerous.
```

#### `READ_COMMITTED` (PostgreSQL default)

```
Transaction A: reads only COMMITTED data.
Each statement sees a fresh snapshot of committed data.

Problem: two reads within same transaction may see different data
(if another transaction commits between them).

PostgreSQL: uses MVCC (Multi-Version Concurrency Control)
  → Each row has version timestamps
  → Readers see a snapshot from start of their statement
  → Writers write new versions, don't block readers
```

#### `REPEATABLE_READ` (MySQL InnoDB default)

```
Transaction A: first read creates a snapshot of ALL data.
All subsequent reads in that transaction see the SAME snapshot.
Even if Transaction B commits changes, Transaction A sees the original.

Use case: reports that must be internally consistent.
          Long-running calculations that read the same data multiple times.
```

#### `SERIALIZABLE`

```
Transactions behave as if executed one at a time (serially).
All phenomena prevented, including phantoms.

Implementation: range locks or predicate locks.
PostgreSQL uses Serializable Snapshot Isolation (SSI) — lower overhead.

Use case: financial transfers, inventory management where any anomaly is unacceptable.
Cost: lowest throughput, highest latency, most lock contention.
```

### Setting Isolation in Spring

```java
@Transactional(isolation = Isolation.READ_COMMITTED)  // most common
public Order createOrder(OrderRequest request) { ... }

@Transactional(isolation = Isolation.REPEATABLE_READ)
public ReportResult generateReport() { ... }

@Transactional(isolation = Isolation.SERIALIZABLE)
public void transferFunds(Long from, Long to, BigDecimal amount) { ... }
```

### PostgreSQL's MVCC: How It Achieves Read Without Locks

```
PostgreSQL keeps multiple versions of each row:

Row: id=1, name="Alice", xmin=100, xmax=null
  → Created by transaction 100, not yet deleted

Transaction A starts (reads snapshot at t=105)
Transaction B updates row: name="AliceUpdated"
  → New version: id=1, name="AliceUpdated", xmin=106, xmax=null
  → Old version: id=1, name="Alice",        xmin=100, xmax=106

Transaction A reads id=1:
  → Sees version xmin=100, xmax=106 (still valid at t=105)
  → Returns "Alice" (original value)
  → Transaction B's change is INVISIBLE to A (isolated by version)

Result: A reads without taking any row lock.
        B writes without blocking A.
        Concurrent reads + writes, no reader-writer contention.
```

---

## 11.9 — Optimistic Locking

Optimistic locking assumes conflicts are rare. It doesn't lock rows but detects conflicts at commit time.

### How It Works

```java
@Entity
public class Product {
    @Id @GeneratedValue
    private Long id;

    private String name;
    private int stock;

    @Version
    private Integer version;  // Hibernate manages this field
}
```

```
Transaction A: SELECT * FROM products WHERE id=1 → {stock=10, version=5}
Transaction B: SELECT * FROM products WHERE id=1 → {stock=10, version=5}

Transaction A: UPDATE products SET stock=9, version=6 WHERE id=1 AND version=5
  → Affected 1 row → SUCCESS → commits

Transaction B: UPDATE products SET stock=9, version=6 WHERE id=1 AND version=5
  → Affected 0 rows (version is now 6, not 5!)
  → Hibernate throws: OptimisticLockException / StaleObjectStateException
  → Transaction B rolls back

Caller of B: catches exception → retry with fresh data
```

### When to Use Optimistic Locking

```
✓ Low contention (conflicts are rare)
✓ Short read operations
✓ Can retry on conflict
✓ Web/REST APIs where round-trip time prevents long lock holding

✗ High contention (many writers on same rows)
✗ Long-running operations (many conflicts = many retries = poor UX)
```

### Handling `OptimisticLockException` in Spring

```java
@Service
public class ProductService {

    @Retryable(
        value = OptimisticLockException.class,
        maxAttempts = 3,
        backoff = @Backoff(delay = 100, multiplier = 2)
    )
    @Transactional
    public void decrementStock(Long productId, int quantity) {
        Product product = productRepository.findById(productId)
            .orElseThrow(() -> new ProductNotFoundException(productId));

        if (product.getStock() < quantity) {
            throw new InsufficientStockException();
        }

        product.setStock(product.getStock() - quantity);
        // @Transactional commit → version check → OptimisticLockException if conflict
    }
}
```

---

## 11.10 — Pessimistic Locking

Pessimistic locking acquires an exclusive lock on the row immediately, preventing other transactions from reading or writing until the lock is released.

### Lock Types

```java
// Pessimistic WRITE lock (FOR UPDATE):
@Lock(LockModeType.PESSIMISTIC_WRITE)
@Query("SELECT p FROM Product p WHERE p.id = :id")
Optional<Product> findByIdForUpdate(@Param("id") Long id);
// SQL: SELECT * FROM products WHERE id = ? FOR UPDATE
// Blocks other transactions trying to read OR write this row

// Pessimistic READ lock (FOR SHARE / LOCK IN SHARE MODE):
@Lock(LockModeType.PESSIMISTIC_READ)
@Query("SELECT p FROM Product p WHERE p.id = :id")
Optional<Product> findByIdForShare(@Param("id") Long id);
// SQL: SELECT * FROM products WHERE id = ? FOR SHARE
// Allows other readers but blocks writers
```

### Optimistic vs Pessimistic: Decision Guide

```
┌────────────────────────────────────────────────────────────────┐
│              Optimistic vs Pessimistic Locking                 │
├──────────────────────────────┬─────────────────────────────────┤
│ Use Optimistic when:         │ Use Pessimistic when:           │
├──────────────────────────────┼─────────────────────────────────┤
│ Reads >> Writes              │ Writes >> Reads                 │
│ Short transactions           │ Long transactions               │
│ Retry is acceptable          │ Retry is too expensive/complex  │
│ Distributed (no shared lock) │ Single DB, low contention        │
│ High read throughput needed  │ Data must not be read-then-stale│
└──────────────────────────────┴─────────────────────────────────┘

Example: ticket booking system
  Many users try to book the same last seat simultaneously
  Optimistic: each tries, most fail → bad UX (retry storms)
  Pessimistic: first gets lock, others wait briefly → better UX
```

---

## 11.11 — Spring Data JPA

Spring Data JPA auto-generates repository implementations from interface methods.

### Repository Hierarchy

```
Repository<T, ID>               (marker interface)
    │
CrudRepository<T, ID>           save, findById, findAll, delete, count
    │
PagingAndSortingRepository      findAll(Sort), findAll(Pageable)
    │
JpaRepository<T, ID>            flush, saveAndFlush, deleteInBatch, getOne
```

### Query Derivation

Spring Data parses the method name and generates JPQL:

```java
public interface UserRepository extends JpaRepository<User, Long> {

    // Derived queries (no @Query needed):
    Optional<User> findByEmail(String email);
    // → SELECT u FROM User u WHERE u.email = :email

    List<User> findByNameContainingIgnoreCase(String name);
    // → SELECT u FROM User u WHERE UPPER(u.name) LIKE UPPER('%?%')

    List<User> findByActiveTrue();
    // → SELECT u FROM User u WHERE u.active = true

    List<User> findByCreatedAtAfter(LocalDateTime date);
    // → SELECT u FROM User u WHERE u.createdAt > :date

    List<User> findByCompanyIdAndActiveTrueOrderByNameAsc(Long companyId);
    // → SELECT u FROM User u WHERE u.company.id = :companyId AND u.active = true ORDER BY u.name ASC

    long countByActive(boolean active);
    // → SELECT COUNT(u) FROM User u WHERE u.active = :active

    boolean existsByEmail(String email);
    // → SELECT COUNT(u) > 0 FROM User u WHERE u.email = :email

    @Modifying
    @Transactional
    int deleteByActiveFalseAndCreatedAtBefore(LocalDateTime cutoff);
    // → DELETE FROM User u WHERE u.active = false AND u.createdAt < :cutoff
}
```

### Query Derivation Keywords

```
find...By, read...By, get...By, query...By, count...By
Distinct      → DISTINCT
And, Or       → AND, OR
Is, Equals    → =
Between       → BETWEEN
LessThan, GreaterThan → <, >
After, Before → > date, < date
IsNull, IsNotNull → IS NULL, IS NOT NULL
Like, NotLike, Containing, StartingWith, EndingWith
In, NotIn     → IN (...)
True, False   → = true, = false
OrderBy       → ORDER BY
```

### Pagination and Sorting

```java
// Service:
Page<User> users = userRepository.findAll(
    PageRequest.of(0, 20, Sort.by("name").ascending())
);

// Result:
users.getContent()      // List<User> — current page items
users.getTotalElements() // long — total count
users.getTotalPages()    // int — total pages
users.hasNext()          // boolean
users.getNumber()        // int — current page number (0-based)

// HTTP: GET /users?page=0&size=20&sort=name,asc
// Spring MVC auto-resolves Pageable from request params with:
// @PageableDefault(size = 20, sort = "createdAt", direction = DESC)
```

### Custom Queries with `@Query`

```java
@Query("""
    SELECT new com.example.dto.UserStats(
        u.id, u.name, COUNT(o.id), SUM(o.total)
    )
    FROM User u
    LEFT JOIN u.orders o
    WHERE u.active = true
    GROUP BY u.id, u.name
    HAVING COUNT(o.id) > :minOrders
    ORDER BY SUM(o.total) DESC
    """)
List<UserStats> findActiveUsersWithStats(@Param("minOrders") long minOrders);
```

Constructor expressions (`new com.example.dto.UserStats(...)`) create DTOs directly from JPQL — no entity lifecycle overhead.

### Specifications (Dynamic Queries)

```java
public class UserSpecifications {

    public static Specification<User> hasName(String name) {
        return (root, query, cb) ->
            name == null ? null : cb.like(cb.lower(root.get("name")), "%" + name.toLowerCase() + "%");
    }

    public static Specification<User> isActive(Boolean active) {
        return (root, query, cb) ->
            active == null ? null : cb.equal(root.get("active"), active);
    }

    public static Specification<User> createdAfter(LocalDateTime date) {
        return (root, query, cb) ->
            date == null ? null : cb.greaterThan(root.get("createdAt"), date);
    }
}

// Repository must extend JpaSpecificationExecutor:
public interface UserRepository extends JpaRepository<User, Long>,
        JpaSpecificationExecutor<User> { }

// Service:
Specification<User> spec = Specification
    .where(UserSpecifications.hasName(nameFilter))
    .and(UserSpecifications.isActive(activeFilter))
    .and(UserSpecifications.createdAfter(dateFilter));

Page<User> results = userRepository.findAll(spec, pageable);
```

Use when: filter combinations are dynamic (search forms with many optional filters). Cleaner than string concatenation or dozens of repository methods.

---

## 11.12 — Hibernate SQL Generation Tuning

### Showing SQL (Development Only)

```yaml
spring:
  jpa:
    show-sql: true
    properties:
      hibernate:
        format_sql: true
        use_sql_comments: true  # adds JPQL as comment before SQL
logging:
  level:
    org.hibernate.SQL: DEBUG
    org.hibernate.type.descriptor.sql: TRACE  # shows bind parameters
```

### Batch Inserts/Updates

```yaml
spring:
  jpa:
    properties:
      hibernate:
        jdbc:
          batch_size: 50           # batch 50 INSERTs in one DB round trip
          batch_versioned_data: true  # enable for entities with @Version
        order_inserts: true         # sort by entity type for better batching
        order_updates: true
```

```java
@Transactional
public void bulkInsert(List<Order> orders) {
    for (int i = 0; i < orders.size(); i++) {
        orderRepository.save(orders.get(i));

        if (i % 50 == 0) {
            entityManager.flush();   // execute batch
            entityManager.clear();   // free memory (detach all)
        }
    }
}
```

Without `flush()`/`clear()`, all 10,000 entities accumulate in the persistence context → dirty checking becomes O(n²) → very slow.

### Second-Level Cache (L2 Cache)

The persistence context (L1 cache) is per-transaction. The second-level cache is shared across all transactions and EntityManagers.

```yaml
spring:
  jpa:
    properties:
      hibernate:
        cache:
          use_second_level_cache: true
          region:
            factory_class: org.hibernate.cache.jcache.JCacheRegionFactory
        javax:
          cache:
            provider: org.ehcache.jsr107.EhcacheCachingProvider
```

```java
@Entity
@Cache(usage = CacheConcurrencyStrategy.READ_WRITE)  // L2 cache this entity
public class Country {  // rarely changes — good L2 cache candidate
    @Id private Long id;
    private String name;
    private String code;
}
```

```
L2 Cache Miss:
  Thread 1: find Country(id=1) → not in L2 cache → DB query → store in L2

L2 Cache Hit (later, different transaction):
  Thread 2: find Country(id=1) → found in L2 cache → NO DB query!
```

Use L2 cache for: reference data (countries, categories, config) that changes rarely and is read frequently.

---

## 11.13 — Transaction Synchronization Manager

How Spring links connections to transactions (from Chapter 9, expanded):

```java
// TransactionSynchronizationManager stores per-thread resources:
private static final ThreadLocal<Map<Object, Object>> resources =
    new NamedThreadLocal<>("Transactional resources");

// Thread 1 starts @Transactional:
TransactionSynchronizationManager.bindResource(dataSource, connectionHolder);
// threadLocal.get() = {dataSource → ConnectionHolder(conn)}

// Any repository on Thread 1 calls:
DataSourceUtils.getConnection(dataSource)
    → TransactionSynchronizationManager.getResource(dataSource)
    → returns the BOUND connection (same one!)

// All repositories participate in the same transaction
// because they all use the same Connection from ThreadLocal.

// On commit/rollback:
TransactionSynchronizationManager.unbindResource(dataSource);
```

This ThreadLocal binding is why `@Async` breaks transactions — the async thread has no resource binding from the caller's thread.

---

## 11.14 — Common JPA Mistakes and Anti-Patterns

### Mistake 1: `FetchType.EAGER` on Collections

```java
// WRONG:
@OneToMany(fetch = FetchType.EAGER)  // loads ALL orders whenever User is loaded
private List<Order> orders;

// Problem: Loading 1000 users → 1000 additional ORDER queries
// Or: Cartesian product JOIN with EAGER → massive result set

// CORRECT:
@OneToMany(fetch = FetchType.LAZY)   // load only when needed
@BatchSize(size = 30)                // with batch fetching to prevent N+1
private List<Order> orders;
```

**Rule:** `@OneToMany` and `@ManyToMany` should ALWAYS be `LAZY`. Use `@EntityGraph` or JOIN FETCH when you need the data.

### Mistake 2: Not Using `@Modifying` for UPDATE/DELETE

```java
// WRONG:
@Query("UPDATE Product p SET p.stock = p.stock - :qty WHERE p.id = :id")
void decrementStock(@Param("id") Long id, @Param("qty") int qty);
// Throws: org.springframework.dao.InvalidDataAccessApiUsageException

// CORRECT:
@Modifying
@Query("UPDATE Product p SET p.stock = p.stock - :qty WHERE p.id = :id")
int decrementStock(@Param("id") Long id, @Param("qty") int qty);
// Returns number of updated rows
```

### Mistake 3: Removing Entities Outside Transaction

```java
// WRONG:
@GetMapping("/users/{id}")
public ResponseEntity<?> deleteUser(@PathVariable Long id) {
    userRepository.deleteById(id);  // no @Transactional on controller!
    return ResponseEntity.noContent().build();
}
// Throws: javax.persistence.TransactionRequiredException
// Fix: @Transactional in service layer, not controller

// CORRECT:
// Service:
@Transactional
public void deleteUser(Long id) {
    userRepository.deleteById(id);
}
// Controller calls service method
```

### Mistake 4: Loading Entity Just to Update One Field

```java
// WRONG: loads entire entity, does dirty check, generates UPDATE with ALL fields
@Transactional
public void updateEmail(Long id, String newEmail) {
    User user = userRepository.findById(id).get();
    user.setEmail(newEmail);
    // Hibernate generates: UPDATE users SET name=?, email=?, created_at=?, ... WHERE id=?
    // Sends ALL fields even though only email changed!
}

// BETTER: update only changed column
@Transactional
public void updateEmail(Long id, String newEmail) {
    userRepository.updateEmail(id, newEmail);
}

@Modifying
@Query("UPDATE User u SET u.email = :email WHERE u.id = :id")
int updateEmail(@Param("id") Long id, @Param("email") String email);
// SQL: UPDATE users SET email = ? WHERE id = ?  (only changed field)
```

Or use `@DynamicUpdate`:
```java
@Entity
@DynamicUpdate  // Hibernate: only include changed columns in UPDATE SQL
public class User { ... }
```

### Mistake 5: Using `save()` for Updates

```java
// WRONG (anti-pattern):
@Transactional
public User updateUser(Long id, UserDTO dto) {
    User user = userRepository.findById(id).get();
    user.setName(dto.getName());
    return userRepository.save(user);  // save() is redundant for managed entities!
}

// save() on a MANAGED entity calls merge() or does nothing useful.
// Dirty checking will flush the change at commit anyway.

// CORRECT:
@Transactional
public User updateUser(Long id, UserDTO dto) {
    User user = userRepository.findById(id).get();
    user.setName(dto.getName());
    return user;  // No save() needed. Dirty checking handles it.
}
```

`save()` is needed for: NEW entities (ID is null), DETACHED entities (returned from another transaction).

---

## 11.15 — Connection Lifecycle Diagram

End-to-end view of a connection's life during a request:

```
HTTP Request arrives
    │
    ▼
TransactionInterceptor.invoke() → tx starts
    │
    ▼
HikariCP.getConnection()
    ├── Check thread-local soft affinity list for this thread
    ├── Found idle connection? → mark IN_USE → return
    └── All connections busy? → wait up to connectionTimeout
    │
    ▼
Connection bound to ThreadLocal (TransactionSynchronizationManager)
    │
    ▼
Repository.findById() → JdbcTemplate → gets Connection from ThreadLocal
    │
    │ SQL prepared statement: SELECT * FROM users WHERE id = ?
    │ Parameters set
    │ Statement executed over TCP socket to DB
    │ ResultSet returned → mapped to entities
    │
    ▼
Entity manipulation (dirty checking tracking snapshot)
    │
    ▼
Repository.save() (if any new entities)
    │ SQL: INSERT INTO ... → Connection sends over TCP
    │
    ▼
@Transactional method returns
    │
    ▼
TransactionInterceptor:
    ├── No exception → connection.commit()
    └── RuntimeException → connection.rollback()
    │
    ▼
TransactionSynchronizationManager.unbindResource(dataSource)
Connection returned to HikariCP pool (marked IDLE)
    │
    ▼
HTTP Response sent
```

---

## 11.16 — Experiments To Run

### Experiment 1: Observe Hibernate SQL

```yaml
spring.jpa.show-sql: true
spring.jpa.properties.hibernate.format_sql: true
logging.level.org.hibernate.type.descriptor.sql: TRACE
```

Make a request that loads an entity with a collection. Count the SQL statements. Is it N+1?

### Experiment 2: Prove dirty checking

```java
@Transactional
public void updateTest() {
    User user = userRepository.findById(1L).orElseThrow();
    // No save() call:
    user.setName("UpdatedByDirtyCheck");
    // Watch the SQL log — UPDATE fires at transaction commit!
}
```

### Experiment 3: Trigger LazyInitializationException

Disable OSIV (`spring.jpa.open-in-view=false`). Load an entity in a service method, return it to the controller, try to access a lazy collection. Observe the exception. Fix it with JOIN FETCH.

### Experiment 4: Demonstrate optimistic locking conflict

```java
@Test
@Transactional  // gives us a fresh context
public void testOptimisticLock() throws InterruptedException {
    Product product = productRepo.save(new Product("Widget", 10));
    Long id = product.getId();

    // Simulate two concurrent transactions reading same version:
    CountDownLatch start = new CountDownLatch(1);
    AtomicReference<Exception> error = new AtomicReference<>();

    Thread t1 = new Thread(() -> {
        try {
            start.await();
            transactionTemplate.execute(status -> {
                Product p = productRepo.findById(id).orElseThrow();
                Thread.sleep(100); // hold the read
                p.setStock(p.getStock() - 1); // version=0 → 1
                return null;
            });
        } catch (Exception e) { error.set(e); }
    });

    Thread t2 = new Thread(() -> {
        try {
            start.await();
            transactionTemplate.execute(status -> {
                Product p = productRepo.findById(id).orElseThrow();
                p.setStock(p.getStock() - 1); // same version=0 → conflict!
                return null;
            });
        } catch (Exception e) { error.set(e); }
    });

    t1.start(); t2.start();
    start.countDown();
    t1.join(); t2.join();

    System.out.println("Error: " + error.get()); // ObjectOptimisticLockingFailureException
}
```

### Experiment 5: HikariCP pool exhaustion

```java
// Hold all connections:
ExecutorService pool = Executors.newFixedThreadPool(20);
CountDownLatch hold = new CountDownLatch(1);

for (int i = 0; i < 20; i++) {
    pool.submit(() -> {
        Connection conn = dataSource.getConnection();
        hold.await();  // hold connection
        conn.close();
    });
}

Thread.sleep(100); // wait for all to be acquired

// Try to get one more:
try {
    dataSource.getConnection(); // should fail after connectionTimeout
} catch (SQLTransientConnectionException e) {
    System.out.println("Pool exhausted: " + e.getMessage());
}

hold.countDown();
```

---

## 11.17 — Mental Model

```
Persistence Stack:
  Your @Transactional method
      → TransactionInterceptor borrows Connection from HikariCP
      → Binds to ThreadLocal
      → EntityManager (Hibernate) is your working context

  EntityManager = Persistence Context:
      → Map of entity ID → managed entity
      → Snapshot of original state for dirty checking
      → First-level cache (per-transaction)

  At flush/commit:
      Hibernate compares current state vs snapshot
      Generates SQL for changed entities
      Sends to DB via ThreadLocal Connection
      commit() or rollback()
      Connection returned to pool

  N+1: 1 query for parent + N queries for children (lazy load)
  Fix: JOIN FETCH / @EntityGraph / @BatchSize / DTO projection

  Locking:
    Optimistic (@Version): check at commit, retry on conflict
    Pessimistic (@Lock): block at read, wait for lock

  Isolation:
    READ_COMMITTED: default (PG), prevents dirty reads
    REPEATABLE_READ: consistent snapshot in one tx
    SERIALIZABLE: serial execution (slowest, safest)
```

---

## 11.18 — Important Rules

1. **Always use `FetchType.LAZY` for `@OneToMany` and `@ManyToMany`.** EAGER causes Cartesian products.
2. **No need to call `save()` on managed entities.** Dirty checking handles updates.
3. **`save()` on a DETACHED entity triggers a merge.** On a new entity (id=null) triggers an INSERT.
4. **Disable OSIV in production** (`spring.jpa.open-in-view=false`). Holding connections for the full HTTP request exhausts the pool.
5. **Measure SQL count in tests.** N+1 is invisible in unit tests, catastrophic in production.
6. **`@Modifying` is required for `@Query` UPDATE/DELETE statements.**
7. **Set `max-lifetime` in HikariCP less than the DB connection timeout.** HikariCP retires connections before the DB forcibly closes them (avoids `StaleConnectionException`).
8. **`@Version` for optimistic locking.** Never skip it on high-contention entities.
9. **`flush()` + `clear()` in bulk insert loops.** Prevents unbounded persistence context growth.
10. **Batch size for sequences (`allocationSize`) dramatically speeds up bulk inserts.** Use SEQUENCE strategy, not IDENTITY, for batching.
11. **Use DTO projections for read-only queries.** No entity lifecycle overhead, faster, smaller memory footprint.
12. **Set `leak-detection-threshold` in HikariCP** to catch connection leaks early.

---

## 11.19 — Failure Modes

| Failure | Symptom | Root Cause | Diagnosis | Fix |
|---------|---------|------------|-----------|-----|
| N+1 queries | Endpoint slow under load, many SELECT queries | Lazy collection accessed in loop | Enable SQL logging, count queries | JOIN FETCH / @EntityGraph / @BatchSize |
| `LazyInitializationException` | `could not initialize proxy - no Session` | Accessing lazy association after tx closes | Stack trace shows line in controller/serializer | Load eagerly in tx, or fix association in service |
| Pool exhaustion | `Unable to acquire connection from pool` | All connections busy (slow queries, leaks) | `hikaricp.connections.pending` metric | Increase pool, fix slow queries, add timeouts |
| Connection leak | Pool shrinks over time, eventually exhausted | Connection borrowed but not returned | `leakDetectionThreshold` log warning | Fix missing `close()` or use try-with-resources |
| `StaleConnectionException` | Occasional DB errors | DB closed connection, pool returned stale one | DB timeout < `maxLifetime` | Set `maxLifetime` < DB timeout |
| `OptimisticLockException` | Concurrent users get errors | Two transactions update same row | Logs show version mismatch | Retry logic or switch to pessimistic for hot rows |
| Dirty checking too slow | Slow transaction at high entity count | Too many entities in persistence context | Profiler shows flush overhead | `entityManager.clear()` periodically in batches |
| Wrong data returned | Transaction isolation issue | Dirty/non-repeatable reads | Add `REPEATABLE_READ` or `SERIALIZABLE` | Correct isolation level for use case |
| Lost update | Two users overwrite each other | No locking | Data audit log shows overwrites | Add `@Version` optimistic locking |

---

## 11.20 — Interview Questions

1. **What is JDBC? What is a `PreparedStatement` and why is it important for security?**
2. **What is a connection pool? Why is creating a new connection per request expensive?**
3. **Walk me through HikariCP's `ConcurrentBag` and why it's faster than a queue.**
4. **What should `max-lifetime` in HikariCP be relative to the DB timeout? Why?**
5. **What is the JPA persistence context? How does it differ from the second-level cache?**
6. **What is dirty checking? How does it work?**
7. **What are the four entity states in JPA?**
8. **What is a `LazyInitializationException`? Why does it happen? How do you fix it?**
9. **What is Open Session In View (OSIV)? Why should it be disabled in production?**
10. **What is the N+1 problem? Give a code example. List four ways to fix it.**
11. **What is `JOIN FETCH` in JPQL? What is the risk with multiple collections?**
12. **What is `@EntityGraph`? How does it differ from `JOIN FETCH`?**
13. **What is `@BatchSize`? How does it improve performance?**
14. **What is a DTO projection in Spring Data JPA? When is it better than loading entities?**
15. **What is optimistic locking? How does `@Version` work?**
16. **What is pessimistic locking? What SQL does `LockModeType.PESSIMISTIC_WRITE` generate?**
17. **When do you choose optimistic vs pessimistic locking?**
18. **Explain the four transaction isolation levels. What phenomena does each prevent?**
19. **What is MVCC in PostgreSQL? How does it allow reads without blocking?**
20. **Why does calling `save()` on a managed entity in a `@Transactional` method do nothing extra?**
21. **What is `@Modifying`? When is it required?**
22. **What is `flush()` vs `commit()`?**
23. **How does Spring bind the JDBC Connection to the current thread for transaction management?**
24. **What is `FlushModeType.COMMIT`? When would you use it?**
25. **What is the `SEQUENCE` vs `IDENTITY` strategy for ID generation? Which is better for batch inserts?**
26. **What is `@DynamicUpdate`? What problem does it solve?**
27. **What is the second-level cache in Hibernate? What type of data should be cached there?**
28. **What is `Specification` in Spring Data JPA? When do you use it?**

---

## 11.21 — Trade-offs

| Design Choice | Benefit | Cost |
|---------------|---------|------|
| JPA/Hibernate | Object mapping, dirty checking, portability | Magic SQL, N+1 risk, complex tuning |
| Plain JdbcTemplate | Full SQL control, predictable | No ORM features, manual mapping |
| EAGER fetch | No LazyInitializationException | Cartesian product JOINs, over-fetching |
| LAZY fetch | Load only what's needed | LazyInitializationException risk |
| Optimistic locking | High concurrency, no DB lock | Exception handling, retry complexity |
| Pessimistic locking | Simple, no retries | Reduced concurrency, deadlock risk |
| OSIV enabled | Convenient lazy loading anywhere | DB connection held for full HTTP request |
| OSIV disabled | Efficient connection use | Must manage loading explicitly |
| READ_COMMITTED | High concurrency | Non-repeatable reads possible |
| SERIALIZABLE | Perfect isolation | Lowest throughput, highest latency |
| Large HikariCP pool | Handles more concurrency | More DB connections (DB has limits too) |
| DTO projections | Fast, no entity overhead | More code, no dirty checking |
| Batch insert with flush/clear | Efficient bulk operations | Must manage flush cycles manually |

---

## What's Next

You now understand the entire persistence stack:
- JDBC → PreparedStatement → SQL injection prevention
- HikariCP connection pool internals, sizing, exhaustion, leak detection
- JPA persistence context — entity states, dirty checking, first-level cache, flush
- Lazy loading, LazyInitializationException, OSIV anti-pattern
- The N+1 problem with 5 concrete fixes
- Transaction isolation levels and PostgreSQL MVCC
- Optimistic vs pessimistic locking with decision guide
- Spring Data JPA — query derivation, pagination, specifications, projections
- HikariCP + ThreadLocal transaction binding

**Chapter 12** — Production Backend: building a complete backend with REST APIs, PostgreSQL, Redis caching, async processing, scheduled jobs, retry/timeout/circuit breaker, distributed tracing, metrics with Micrometer, structured logging, health checks, Docker, and deliberately breaking it — simulating DB slowdown, pool exhaustion, retry storms, and deadlocks.

---

*Experiments to complete before moving on:*
- [ ] Enable SQL logging — count queries for a list endpoint — find the N+1
- [ ] Prove dirty checking — update entity, skip `save()`, verify UPDATE fires
- [ ] Disable OSIV — trigger `LazyInitializationException` — fix with JOIN FETCH
- [ ] Add `@Version` — create concurrent conflict — catch `ObjectOptimisticLockingFailureException`
- [ ] Exhaust the connection pool — observe `SQLTransientConnectionException`
