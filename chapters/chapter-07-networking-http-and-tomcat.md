# Chapter 7 — Networking + HTTP + Tomcat

> **Goal:** Understand the complete network stack your Spring Boot application sits on
> — from the TCP handshake through HTTP parsing, TLS, keep-alive, connection pools,
> Tomcat's thread model, the Servlet API, the filter chain, and how
> `DispatcherServlet` bridges it all into Spring MVC. Every abstraction leaks.
> You need to understand what's underneath.

---

## 7.1 — The Network Stack Your Request Travels Through

Every HTTP request to your Spring Boot app travels through this stack:

```
Client (browser / RestTemplate / Postman)
    │
    │  DNS lookup → IP address
    ▼
TCP Connection (3-way handshake)
    │
    │  Optional: TLS Handshake
    ▼
HTTP Request (text over TCP stream)
    │
    ▼
OS TCP/IP stack → NIC → network → server NIC → OS TCP/IP stack
    │
    ▼
Server OS accept queue
    │
    ▼
Tomcat Connector (NIO or blocking)
    │
    ▼
Tomcat Thread Pool
    │
    ▼
Servlet Filter Chain
    │
    ▼
DispatcherServlet (Spring MVC)
    │
    ▼
HandlerMapping → HandlerAdapter → @Controller method
    │
    ▼
HTTP Response sent back through same layers
```

We will build understanding of every layer.

---

## 7.2 — DNS: Before the Connection

Before a TCP connection can be made, the client resolves the hostname to an IP.

```
Client: "I want to connect to api.example.com"
    │
    ▼
Check local hosts file (/etc/hosts)
    │ not found
    ▼
Check OS DNS cache
    │ not found
    ▼
Query configured DNS resolver (e.g., 8.8.8.8)
    │
    ▼
DNS resolver → root nameserver → .com nameserver → example.com nameserver
    │
    ▼
Returns: api.example.com → 93.184.216.34 (A record)
    │
    ▼
OS caches result for TTL seconds (e.g., 60s)
    │
    ▼
Client now has IP address → can open TCP connection
```

### DNS Implications for Backend Systems

- **TTL matters for failover.** If your load balancer IP changes, clients won't know until their cached TTL expires.
- **DNS caching in JVM is aggressive by default.** Java caches DNS responses forever (or for `networkaddress.cache.ttl` seconds). For services that use DNS-based load balancing (e.g., AWS ELB), this means a JVM restart may be needed to pick up new IPs.
- **`networkaddress.cache.ttl=60`** is a common production setting to allow DNS-based failover.

---

## 7.3 — TCP: The Foundation

### What TCP Provides

```
TCP guarantees:
  ✓ Ordered delivery    (bytes arrive in the order sent)
  ✓ Reliable delivery   (lost packets are retransmitted)
  ✓ Flow control        (don't overwhelm slow receiver)
  ✓ Congestion control  (don't overwhelm the network)

TCP does NOT provide:
  ✗ Message boundaries  (it's a byte STREAM, not messages)
  ✗ Encryption          (that's TLS's job)
  ✗ Fast setup          (3-way handshake costs ~1 RTT)
```

### The 3-Way Handshake

Before any data is sent, TCP establishes a connection:

```
Client                              Server
──────                              ──────
SYN (seq=x) ─────────────────────► 
             SYN-ACK (seq=y, ack=x+1) ◄────
ACK (ack=y+1) ───────────────────►

Connection established. Data can flow.
Total cost: 1 RTT (round-trip time)
```

- **SYN:** "I want to connect, my starting sequence number is x"
- **SYN-ACK:** "OK, my sequence number is y, acknowledged your x"
- **ACK:** "Acknowledged your y"

The sequence numbers are random (SYN flood prevention) and are used to order packets and detect loss.

### TCP Teardown (4-Way)

```
Client                              Server
──────                              ──────
FIN ──────────────────────────────►
     ACK ◄───────────────────────────
     FIN ◄───────────────────────────
ACK ──────────────────────────────►

TIME_WAIT state on client (2 × MSL, typically 60-120s)
```

**TIME_WAIT:** The client waits before reusing the port, in case a delayed ACK from the old connection arrives. Under high connection rate, TIME_WAIT can exhaust client ports (`ss -tan | grep TIME_WAIT | wc -l`).

### TCP Buffers and Backpressure

Every TCP connection has send and receive buffers in the OS:

```
Application         OS Send Buffer           Network
    │                   │
    │  write(data)       │ TCP segments
    └──────────────────► ├─────────────────►
                         │
                     [send buffer]
                     (if full → write() blocks or returns 0)
```

If the remote end stops reading (its receive buffer fills), TCP flow control propagates backwards — your `write()` call will block. This is how slow consumers create backpressure all the way to the application.

---

## 7.4 — Building a TCP Server in Java

Understanding the raw API before HTTP abstractions:

```java
import java.net.*;
import java.io.*;

public class RawTcpServer {
    public static void main(String[] args) throws IOException {
        // 1. Create a server socket bound to port 8080
        ServerSocket serverSocket = new ServerSocket(8080);
        System.out.println("Listening on port 8080...");

        while (true) {
            // 2. Accept blocks until a client connects
            Socket clientSocket = serverSocket.accept();
            System.out.println("Client connected: " + clientSocket.getRemoteSocketAddress());

            // 3. Handle synchronously (blocking — one client at a time!)
            handleClient(clientSocket);
        }
    }

    static void handleClient(Socket socket) throws IOException {
        try (
            BufferedReader in  = new BufferedReader(new InputStreamReader(socket.getInputStream()));
            PrintWriter    out = new PrintWriter(socket.getOutputStream(), true)
        ) {
            String line;
            while ((line = in.readLine()) != null) {
                System.out.println("Received: " + line);
                out.println("Echo: " + line);
            }
        }
    }
}
```

**Problems with this:**
- Handles one client at a time — while `handleClient` runs, no other connections are accepted
- A slow client blocks everything
- Fix: thread per connection (but that doesn't scale — Chapter 5 showed why)

### Multi-threaded TCP Server

```java
ExecutorService pool = Executors.newFixedThreadPool(100);

while (true) {
    Socket clientSocket = serverSocket.accept();
    pool.submit(() -> handleClient(clientSocket));
}
```

This is exactly what early versions of Tomcat (blocking I/O connector) did. One thread per connection.

---

## 7.5 — Java NIO: Non-Blocking I/O

Java NIO (New I/O, Java 1.4) introduced non-blocking sockets via `Selector`.

### The Selector Pattern

```java
Selector selector = Selector.open();

ServerSocketChannel serverChannel = ServerSocketChannel.open();
serverChannel.bind(new InetSocketAddress(8080));
serverChannel.configureBlocking(false);  // non-blocking!
serverChannel.register(selector, SelectionKey.OP_ACCEPT);

while (true) {
    selector.select();  // blocks until at least one channel is ready

    Set<SelectionKey> readyKeys = selector.selectedKeys();
    Iterator<SelectionKey> it = readyKeys.iterator();

    while (it.hasNext()) {
        SelectionKey key = it.next();
        it.remove();

        if (key.isAcceptable()) {
            // New connection arrived
            ServerSocketChannel server = (ServerSocketChannel) key.channel();
            SocketChannel client = server.accept();
            client.configureBlocking(false);
            client.register(selector, SelectionKey.OP_READ);

        } else if (key.isReadable()) {
            // Data available to read from a client
            SocketChannel client = (SocketChannel) key.channel();
            ByteBuffer buffer = ByteBuffer.allocate(1024);
            int bytesRead = client.read(buffer);
            // ... process data
        }
    }
}
```

### NIO vs Blocking I/O

```
Blocking I/O (BIO):
  1 thread per connection
  Thread blocks on read/write waiting for data
  500 concurrent connections = 500 threads

  Pros: Simple programming model
  Cons: Doesn't scale to many idle connections (each costs ~1MB stack)

Non-Blocking I/O (NIO):
  1 thread handles many connections via Selector
  Thread never blocks — only called when data is ready
  10,000 concurrent connections = handful of threads

  Pros: Scales to C10K problem
  Cons: Complex programming model, callback hell
       Handlers must NEVER block (or event loop stalls)
```

Tomcat's `NioConnector` (default since Tomcat 8.5) uses NIO under the hood but presents a blocking API to Servlet code, using a thread pool.

---

## 7.6 — HTTP/1.1: The Wire Format

HTTP is text over a TCP stream. Understanding the wire format is critical for debugging.

### HTTP Request Format

```
POST /api/users HTTP/1.1\r\n
Host: api.example.com\r\n
Content-Type: application/json\r\n
Content-Length: 27\r\n
Authorization: Bearer eyJ...\r\n
Connection: keep-alive\r\n
\r\n
{"name":"Alice","age":30}
```

```
[METHOD] [PATH] [VERSION]\r\n     ← Request Line
[Header-Name]: [value]\r\n        ← Headers (one per line)
[Header-Name]: [value]\r\n
\r\n                               ← Empty line = end of headers
[body bytes]                       ← Body (length from Content-Length)
```

### HTTP Response Format

```
HTTP/1.1 200 OK\r\n
Content-Type: application/json\r\n
Content-Length: 42\r\n
Date: Tue, 12 Aug 2026 10:00:00 GMT\r\n
\r\n
{"id":1,"name":"Alice","status":"created"}
```

### How Tomcat Parses This

```
TCP stream arriving at Tomcat:
  "POST /api/users HTTP/1.1\r\nHost: ..."  ← raw bytes

Tomcat HTTP parser:
  1. Read until \r\n → request line
  2. Parse method, path, version
  3. Read lines until \r\n\r\n → headers
  4. Parse each header into name/value
  5. Read Content-Length bytes → body
  6. Construct HttpServletRequest object
  7. Dispatch to Servlet
```

### HTTP Methods and Semantics

```
GET     : Retrieve resource. Safe (no side effects). Idempotent.
POST    : Create/submit. Not idempotent (two identical POSTs may create two resources)
PUT     : Replace resource entirely. Idempotent.
PATCH   : Partial update. Not necessarily idempotent.
DELETE  : Remove resource. Idempotent.
HEAD    : Like GET but no body. Used to check resource existence.
OPTIONS : Returns allowed methods. Used for CORS preflight.

Safe     = read-only, no server state change
Idempotent = calling N times == calling once (result is the same)

GET, HEAD, OPTIONS, DELETE, PUT = idempotent
POST, PATCH = not idempotent
```

### HTTP Status Codes (The Complete Picture)

```
1xx Informational:
  100 Continue        — server received headers, client should send body
  101 Switching Protocols — upgrading to WebSocket or HTTP/2

2xx Success:
  200 OK              — standard success
  201 Created         — resource created (include Location header)
  204 No Content      — success, no response body (common for DELETE)
  206 Partial Content — range request fulfilled

3xx Redirection:
  301 Moved Permanently — permanent redirect, client should update bookmarks
  302 Found             — temporary redirect
  304 Not Modified      — cached version is still valid (ETag/Last-Modified)
  307 Temporary Redirect — like 302 but preserves method (don't change POST to GET)
  308 Permanent Redirect — like 301 but preserves method

4xx Client Error:
  400 Bad Request       — malformed request, validation failure
  401 Unauthorized      — authentication required
  403 Forbidden         — authenticated but not authorized
  404 Not Found         — resource doesn't exist
  405 Method Not Allowed — wrong HTTP method
  409 Conflict          — state conflict (e.g., duplicate unique field)
  410 Gone              — resource permanently deleted
  422 Unprocessable Entity — request understood but validation failed
  429 Too Many Requests — rate limited

5xx Server Error:
  500 Internal Server Error — unhandled exception
  502 Bad Gateway           — upstream returned invalid response
  503 Service Unavailable   — server overloaded or down for maintenance
  504 Gateway Timeout       — upstream didn't respond in time
```

---

## 7.7 — HTTP Keep-Alive and Connection Pooling

### The Problem With Connection-Per-Request

Every HTTP request without keep-alive:
```
Client                Server
──────                ──────
TCP SYN ────────────►
    ◄─── TCP SYN-ACK
TCP ACK ────────────►   (1 RTT for handshake)
HTTP request ───────►
    ◄─── HTTP response
TCP FIN ────────────►
    ◄─── TCP FIN-ACK   (teardown)

Total: 2+ RTTs just for connection management
```

For 100 requests: 200+ RTTs wasted on connection setup/teardown.

### HTTP/1.1 Keep-Alive (Persistent Connections)

```
Client                Server
──────                ──────
TCP SYN ────────────►
    ◄─── TCP SYN-ACK
TCP ACK ────────────►   (once per connection)

HTTP GET /1 ────────►
    ◄─── 200 OK

HTTP GET /2 ────────►   (same connection reused!)
    ◄─── 200 OK

HTTP GET /3 ────────►
    ◄─── 200 OK
Connection: close
TCP FIN ────────────►
```

Keep-alive is the **default** in HTTP/1.1. Opt out with `Connection: close`.

### HTTP/1.1 Limitation: Head-of-Line Blocking

```
Request 1 ───────────────────►
                    Response 1 ◄─── (must arrive before response 2)
Request 2 ───────────────────►
                    Response 2 ◄───
```

HTTP/1.1 is strictly sequential on a single connection. If Request 1 takes 500ms, Response 2 is delayed even if it would only take 10ms. This is **Head-of-Line Blocking**.

Workaround: browsers open **6 TCP connections per domain** to parallelize.

### Connection Pooling in HTTP Clients (RestTemplate / WebClient)

```java
// Spring RestTemplate with connection pooling via Apache HttpClient:
PoolingHttpClientConnectionManager cm = new PoolingHttpClientConnectionManager();
cm.setMaxTotal(200);             // total connections across all routes
cm.setDefaultMaxPerRoute(50);    // connections per host

CloseableHttpClient httpClient = HttpClients.custom()
    .setConnectionManager(cm)
    .build();

RestTemplate restTemplate = new RestTemplate(
    new HttpComponentsClientHttpRequestFactory(httpClient));
```

```
Connection Pool:
  Route to api.service.com:
    [conn1: idle] [conn2: active] [conn3: active] [conn4: idle]
  Route to auth.service.com:
    [conn1: active] [conn2: idle]

Request to api.service.com:
  → Check pool for idle connection → found conn1 → reuse (no 3-way handshake!)
  → If none: create new connection (if under limit)
  → If at limit: wait for a connection to be returned
```

### Connection Pool Exhaustion (HTTP Client Side)

```
Your service calls downstream-api.com
maxPerRoute = 10
All 10 connections in use (downstream is slow)

11th request: waits for a connection to become available
  → connectionRequestTimeout exceeded → ConnectionPoolTimeoutException

Impact: your threads are now blocked waiting for a connection,
        not even waiting for a DB response — pool exhaustion cascades
```

---

## 7.8 — TLS / HTTPS

### What TLS Provides

```
TLS (Transport Layer Security) provides:
  ✓ Encryption      — data is unreadable to eavesdroppers
  ✓ Authentication  — proves server identity (certificate)
  ✓ Integrity       — data hasn't been tampered with (MAC/HMAC)
```

### TLS 1.3 Handshake (Simplified)

```
Client                              Server
──────                              ──────
TCP connected (3-way handshake done)

ClientHello ────────────────────────►
(supported cipher suites, key share,
 TLS version, random nonce)

               ServerHello ◄─────────
               (selected cipher suite,
                server key share,
                certificate,
                random nonce)

[Client verifies certificate against trusted CA]
[Both sides compute session keys independently using ECDHE]

[Encrypted from here]
ClientFinished ─────────────────────►
               ServerFinished ◄───────

HTTP request (encrypted) ───────────►
               HTTP response ◄────────
```

**TLS 1.3 in 1 RTT** (vs TLS 1.2 which needed 2 RTTs). With session resumption (0-RTT), even faster.

### Certificate Verification

```
Server presents certificate: "I am api.example.com"
  └── Signed by: Let's Encrypt (intermediate CA)
        └── Signed by: ISRG Root X1 (root CA, trusted by OS/browser)

Client checks:
  1. Hostname in cert matches requested hostname
  2. Certificate not expired
  3. Chain of signatures leads to a trusted root CA
  4. Certificate not in CRL (Certificate Revocation List) / OCSP check

If all checks pass: connection is authenticated.
```

### TLS in Spring Boot

```yaml
# application.yml
server:
  ssl:
    key-store: classpath:keystore.p12
    key-store-password: changeit
    key-store-type: PKCS12
    key-alias: tomcat
  port: 8443
```

For production, you typically terminate TLS at a load balancer or reverse proxy (nginx, AWS ALB) — not at the application level. This offloads the CPU cost of encryption from your app.

---

## 7.9 — HTTP/2

### HTTP/2 Core Features

HTTP/2 is a binary protocol (not text) built on top of the same TCP connection.

#### 1. Multiplexing (Solves Head-of-Line Blocking)

```
HTTP/1.1 (sequential on one connection):
  Request 1 ──────────────── Response 1
                Request 2 ── Response 2
                      Request 3 ─ Response 3

HTTP/2 (multiplexed, all on ONE TCP connection):
  Stream 1 request ──────────────────────────► Stream 1 response
  Stream 2 request ─────────────────────────►  Stream 2 response
  Stream 3 request ────────────────────────►   Stream 3 response
  (all interleaved in binary frames on the same TCP connection)
```

Multiple requests and responses fly in parallel on a single TCP connection. No more 6 connections per domain. No more head-of-line blocking.

#### 2. Header Compression (HPACK)

```
HTTP/1.1: Every request sends full headers:
  Authorization: Bearer eyJhbGciOiJIUzI1NiJ9...  (300 bytes)
  Accept: application/json                          (30 bytes)
  User-Agent: Mozilla/5.0 ...                       (120 bytes)
  Host: api.example.com                             (30 bytes)

HTTP/2 HPACK compression:
  Both sides maintain a header table (dictionary of seen headers)
  Repeated headers → just send the index number (1-2 bytes)
  First occurrence: Huffman-encoded, stored in table

  Request 100: only send changed headers (e.g., path)
  Authorization header: just "index 32" (1 byte instead of 300)
```

#### 3. Server Push

Server can proactively send resources the client will need:

```
Client: GET /index.html
Server: 200 /index.html
Server: PUSH /style.css   ← server initiates, before client asks
Server: PUSH /app.js
```

Not widely used in REST APIs, mainly for web page optimization.

#### 4. Stream Prioritization

Streams can have weights and dependencies. Critical resources can be fetched before others.

### HTTP/2 Framing

```
HTTP/2 Frame structure:
┌─────────────────────────────────────────┐
│ Length (24 bits)                        │
├─────────────────────────────────────────┤
│ Type (8 bits): DATA, HEADERS, RST_STREAM, etc. │
├─────────────────────────────────────────┤
│ Flags (8 bits)                          │
├─────────────────────────────────────────┤
│ Stream Identifier (31 bits)             │
├─────────────────────────────────────────┤
│ Payload                                 │
└─────────────────────────────────────────┘
```

All communication is sliced into frames and interleaved across streams.

### HTTP/2 in Spring Boot

```yaml
server:
  http2:
    enabled: true
  ssl:
    # HTTP/2 requires TLS (h2) or is plaintext (h2c, less common)
    key-store: ...
```

### HTTP/3 (QUIC) — A Brief Look

HTTP/3 replaces TCP with **QUIC** (UDP-based). Key difference:

```
TCP limitation:
  TCP is ordered — a lost packet blocks ALL streams (even HTTP/2 ones)
  This is TCP-level head-of-line blocking
  (HTTP/2 solved application-level HOL blocking but not transport-level)

HTTP/3 / QUIC:
  Each QUIC stream is independently ordered
  Packet loss on stream 1 doesn't block stream 2
  → True head-of-line blocking elimination
  Also: 0-RTT connection setup (QUIC + TLS 1.3 combined)
```

---

## 7.10 — Timeouts: The Complete Picture

Every network call needs all of these configured:

```
Client                                       Server
──────                                       ──────
          ← connectionTimeout (ms) →
TCP SYN ─────────────────────────────────────►
         ← TCP SYN-ACK arrives or timeout ────

connection established

          ← socketTimeout (read timeout) →
HTTP request ─────────────────────────────────►
[server processes]
         ← response arrives or read timeout ──

          ← connectionRequestTimeout →
(if using connection pool: time waiting for
 a connection from the pool)
```

### Timeout Types in RestTemplate / HttpClient

```java
HttpComponentsClientHttpRequestFactory factory =
    new HttpComponentsClientHttpRequestFactory();
factory.setConnectTimeout(3000);           // TCP connect timeout: 3s
factory.setReadTimeout(5000);              // Socket read timeout: 5s
factory.setConnectionRequestTimeout(1000); // Pool wait timeout: 1s
```

### Timeout Types in Spring Boot Server

```yaml
server:
  tomcat:
    connection-timeout: 20000       # ms to wait for initial request line
    keep-alive-timeout: 75000       # ms to keep idle connection open
    max-keep-alive-requests: 100    # requests per keep-alive connection

spring:
  datasource:
    hikari:
      connection-timeout: 30000    # ms to wait for DB connection from pool
      socket-timeout: 10000        # ms for socket-level DB read
```

### What Happens With No Timeout

```
No read timeout on HTTP client:
  Thread sends request → server hangs (slow/crashed) → thread waits forever
  → Thread pool exhaustion (Chapter 5)
  → Your service is down because of a downstream service

Rule: Every network call must have:
  - Connection timeout (can't connect: fail fast)
  - Read timeout (connected but no response: fail after N seconds)
  - Connection pool request timeout (pool exhausted: fail fast)
```

---

## 7.11 — Tomcat Architecture: The Deep Dive

### Tomcat Component Hierarchy

```
┌─────────────────────────────────────────────────────────────────┐
│                           Server                                │
│  ┌───────────────────────────────────────────────────────────┐  │
│  │                         Service                           │  │
│  │                                                           │  │
│  │  ┌──────────────┐      ┌─────────────────────────────┐   │  │
│  │  │  Connector   │      │           Engine            │   │  │
│  │  │  (HTTP/1.1   │      │                             │   │  │
│  │  │   port 8080) │──────►  ┌───────────────────────┐ │   │  │
│  │  └──────────────┘      │  │         Host          │ │   │  │
│  │  ┌──────────────┐      │  │   (localhost)         │ │   │  │
│  │  │  Connector   │      │  │  ┌─────────────────┐  │ │   │  │
│  │  │  (HTTPS      │      │  │  │    Context      │  │ │   │  │
│  │  │   port 8443) │      │  │  │  (web app /api) │  │ │   │  │
│  │  └──────────────┘      │  │  └─────────────────┘  │ │   │  │
│  │                        │  └───────────────────────┘ │   │  │
│  │                        └─────────────────────────────┘   │  │
│  └───────────────────────────────────────────────────────────┘  │
└─────────────────────────────────────────────────────────────────┘
```

- **Connector:** Listens on a port, handles TCP/TLS, parses HTTP
- **Engine:** Routes requests to the right Host (virtual hosting)
- **Host:** Maps to a domain name, contains web apps
- **Context:** A single web application (your Spring Boot app)

### Tomcat's NIO Connector: The Accept Loop

This is what actually happens when a request arrives:

```
OS Network Stack
    │
    │ TCP SYN arrives → OS completes handshake → socket placed in accept queue
    ▼
Tomcat Acceptor Thread (single thread)
    │  serverSocketChannel.accept()
    ▼
SocketChannel obtained → wraps in NioChannel → registered with Poller
    │
    ▼
Tomcat Poller Thread (1-2 threads)
    │  Selector.select() — watches all registered sockets for readability
    │
    │  HTTP request data arrives on socket → socket becomes readable
    ▼
Poller sends SocketEvent to Executor (Tomcat's thread pool)
    │
    ▼
Worker Thread from Tomcat Thread Pool
    │  Reads HTTP bytes from socket
    │  Parses HTTP request line + headers
    │  Creates Request/Response objects
    │  Calls Pipeline → Valve chain → StandardWrapperValve
    ▼
Servlet.service() called  ← your code runs here
    │
    ▼
Response written back to socket → worker thread free for next request
```

### Tomcat Thread Pool Configuration

```yaml
server:
  tomcat:
    threads:
      max: 200          # max worker threads (default 200)
      min-spare: 10     # min threads kept alive (core pool size)
    accept-count: 100   # OS-level accept queue size (backlog)
    max-connections: 8192  # max simultaneous connections (NIO selector)
```

```
max-connections = 8192  (NIO: selector can manage 8192 concurrent sockets)
     ├── Most idle (waiting for request data)
     └── Up to max-threads=200 actively processing a request

accept-count = 100  (OS backlog: connections waiting to be accepted by Acceptor)
     If > 100 connections waiting: OS drops new connections (TCP RST)
```

**The key insight:** With NIO, Tomcat can hold **8192 open connections** with only **200 threads**. Most connections are idle or waiting for data — the Poller handles them cheaply. Only actively processing requests need a worker thread.

### Tomcat Valve Pipeline

Before a request reaches your Servlet, it passes through Tomcat's **Valve pipeline**:

```
Request
    │
    ▼
RemoteAddrValve    ← IP filtering (optional)
    │
    ▼
AccessLogValve     ← access logging (optional)
    │
    ▼
ErrorReportValve   ← converts exceptions to error pages
    │
    ▼
StandardHostValve  ← routes to the correct Context
    │
    ▼
StandardContextValve ← invokes Filter chain
    │
    ▼
StandardWrapperValve ← invokes the Servlet
    │
    ▼
Your Servlet (DispatcherServlet)
```

---

## 7.12 — The Servlet API

The **Servlet API** is the Java standard for HTTP request handling. Every Java web framework (Spring MVC, Struts, Jersey) is built on top of it.

### Servlet Interface

```java
public interface Servlet {
    void init(ServletConfig config) throws ServletException;
    void service(ServletRequest req, ServletResponse res)
        throws ServletException, IOException;
    void destroy();
    ServletConfig getServletConfig();
    String getServletInfo();
}
```

`HttpServlet` extends `Servlet` and adds HTTP-specific methods:

```java
public abstract class HttpServlet extends GenericServlet {
    protected void doGet(HttpServletRequest req, HttpServletResponse resp)    { ... }
    protected void doPost(HttpServletRequest req, HttpServletResponse resp)   { ... }
    protected void doPut(HttpServletRequest req, HttpServletResponse resp)    { ... }
    protected void doDelete(HttpServletRequest req, HttpServletResponse resp) { ... }
    // ...

    protected void service(HttpServletRequest req, HttpServletResponse resp) {
        // Dispatches to doGet/doPost/etc. based on HTTP method
        String method = req.getMethod();
        if ("GET".equals(method))       doGet(req, resp);
        else if ("POST".equals(method)) doPost(req, resp);
        // ...
    }
}
```

### `HttpServletRequest` Key API

```java
// Request line:
String method   = req.getMethod();          // "GET", "POST", ...
String path     = req.getRequestURI();      // "/api/users/42"
String query    = req.getQueryString();     // "page=1&size=10"
String protocol = req.getProtocol();        // "HTTP/1.1"

// Headers:
String auth     = req.getHeader("Authorization");
Enumeration<String> names = req.getHeaderNames();
long contentLen = req.getContentLengthLong();

// Parameters (query string + form body):
String userId   = req.getParameter("userId");
String[] tags   = req.getParameterValues("tag");

// Body:
InputStream body = req.getInputStream();    // raw bytes
BufferedReader reader = req.getReader();    // character stream

// Attributes (set by filters/Spring):
Object ctx = req.getAttribute("requestContext");

// Session:
HttpSession session = req.getSession();     // creates if not exists
HttpSession session = req.getSession(false); // null if no session exists

// Remote client:
String ip   = req.getRemoteAddr();
int port    = req.getRemotePort();
```

### `HttpServletResponse` Key API

```java
// Status:
resp.setStatus(200);
resp.sendError(404, "Not found");

// Headers:
resp.setContentType("application/json");
resp.setCharacterEncoding("UTF-8");
resp.addHeader("X-Request-Id", "abc123");
resp.setHeader("Cache-Control", "no-cache");

// Body:
PrintWriter writer = resp.getWriter();     // character output
writer.println("{\"status\":\"ok\"}");

OutputStream out = resp.getOutputStream(); // binary output

// Commit:
// Response is committed (headers sent) on first write
// After commit, headers CANNOT be changed
resp.flushBuffer();
```

---

## 7.13 — The Servlet Filter Chain

Filters intercept requests **before** and **after** the Servlet. They form a chain.

### The Filter Interface

```java
public interface Filter {
    void init(FilterConfig config) throws ServletException;

    void doFilter(ServletRequest request,
                  ServletResponse response,
                  FilterChain chain)
        throws IOException, ServletException;

    void destroy();
}
```

### How the Chain Works

```java
// Filter 1: Authentication
public class AuthFilter implements Filter {
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
        throws IOException, ServletException {
        String token = ((HttpServletRequest)req).getHeader("Authorization");
        if (!isValid(token)) {
            ((HttpServletResponse)res).sendError(401);
            return;  // DO NOT call chain.doFilter() → request stops here
        }
        req.setAttribute("userId", extractUserId(token));
        chain.doFilter(req, res);  // pass to next filter or servlet
    }
}

// Filter 2: Logging
public class LoggingFilter implements Filter {
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
        throws IOException, ServletException {
        long start = System.currentTimeMillis();
        chain.doFilter(req, res);  // call next (servlet runs inside this call)
        long elapsed = System.currentTimeMillis() - start;
        log.info("{} {} {}ms", req.getMethod(), req.getRequestURI(), elapsed);
        // ↑ runs AFTER servlet
    }
}
```

The chain is a **recursive call stack**:

```
Filter 1.doFilter()
    │ chain.doFilter()
    ▼
  Filter 2.doFilter()
      │ chain.doFilter()
      ▼
    Servlet.service()
      │ (returns)
    Filter 2 resumes (post-processing)
  Filter 1 resumes (post-processing)
```

This is an implementation of the **Chain of Responsibility** pattern.

### Spring's Filter Registration

In Spring Boot, filters are registered as beans:

```java
@Bean
public FilterRegistrationBean<AuthFilter> authFilter() {
    FilterRegistrationBean<AuthFilter> bean = new FilterRegistrationBean<>();
    bean.setFilter(new AuthFilter());
    bean.addUrlPatterns("/api/*");
    bean.setOrder(1);  // lower number = earlier in chain
    return bean;
}
```

Common Spring filters you're already using without knowing:
- `SecurityContextPersistenceFilter` (Spring Security — loads SecurityContext)
- `UsernamePasswordAuthenticationFilter` (Spring Security — handles login)
- `OncePerRequestFilter` (base class — guarantees once per request even with forwards)
- `CharacterEncodingFilter` (Spring MVC — sets charset)
- `HiddenHttpMethodFilter` (Spring MVC — enables PUT/DELETE via POST)

---

## 7.14 — `DispatcherServlet`: The Front Controller

`DispatcherServlet` is the single Servlet that handles ALL requests in a Spring MVC application. It implements the **Front Controller** pattern.

### Initialization

When Tomcat starts the Spring context:

```
DispatcherServlet.init()
    │
    ▼
Creates WebApplicationContext (if not already exists)
    │
    ▼
Loads Spring beans from context
    │
    ▼
Initializes 9 strategy components:
  HandlerMappings         (RequestMappingHandlerMapping, ...)
  HandlerAdapters         (RequestMappingHandlerAdapter, ...)
  HandlerExceptionResolvers
  ViewResolvers
  LocaleResolver
  ThemeResolver
  FlashMapManager
  RequestToViewNameTranslator
  MultipartResolver
```

### Request Processing Pipeline

```
HTTP Request arrives at DispatcherServlet.service()
    │
    ▼
DispatcherServlet.doDispatch(request, response)
    │
    ├── 1. getHandler(request)
    │       Iterates HandlerMappings
    │       RequestMappingHandlerMapping: finds @RequestMapping match
    │       Returns HandlerExecutionChain(handler + interceptors)
    │
    ├── 2. getHandlerAdapter(handler)
    │       Returns RequestMappingHandlerAdapter for @Controller methods
    │
    ├── 3. applyPreHandle(interceptors)
    │       Runs HandlerInterceptor.preHandle() for each interceptor
    │       If any returns false → abort (auth check, rate limit, etc.)
    │
    ├── 4. adapter.handle(request, response, handler)
    │       RequestMappingHandlerAdapter:
    │         - Resolve method parameters (@PathVariable, @RequestBody, etc.)
    │         - Invoke the @Controller method via reflection
    │         - Process return value (@ResponseBody → write to response)
    │
    ├── 5. applyPostHandle(interceptors)
    │       Runs HandlerInterceptor.postHandle() (before view rendering)
    │
    ├── 6. processDispatchResult()
    │       Handle exceptions (HandlerExceptionResolver)
    │       Render view (if not @ResponseBody)
    │       Trigger afterCompletion on interceptors
    │
    └── Response sent to client
```

### HandlerMapping: Finding Your `@Controller`

`RequestMappingHandlerMapping` scans all beans at startup for `@RequestMapping` (and its aliases `@GetMapping`, `@PostMapping`, etc.) and builds a mapping:

```
Mapping table (built at startup, looked up at runtime):
┌────────────────────────────────────────────────────────────────────┐
│  Method + Path Pattern  │  Handler (controller method reference)   │
├────────────────────────────────────────────────────────────────────┤
│  GET  /api/users         │  UserController.getUsers()              │
│  POST /api/users         │  UserController.createUser()            │
│  GET  /api/users/{id}    │  UserController.getUserById()           │
│  DELETE /api/users/{id}  │  UserController.deleteUser()            │
│  GET  /api/orders        │  OrderController.getOrders()            │
└────────────────────────────────────────────────────────────────────┘
```

At runtime: `GET /api/users/42` → match pattern `/api/users/{id}` → extract `id=42` → invoke `getUserById`.

### HandlerAdapter: Invoking Your Method

`RequestMappingHandlerAdapter` handles the messy work of invoking your `@Controller` method:

```
Found: UserController.getUserById(Long id, Principal principal, Model model)
    │
    ▼
Argument resolution (each parameter resolved by ArgumentResolver):
  Long id         ← @PathVariable → extract "42" from path → convert to Long
  Principal       ← SecurityContextHolder.getContext().getAuthentication()
  Model           ← create new ModelMap

    ▼
Reflection: method.invoke(controller, 42L, principal, model)
    │
    ▼
Return value: User object with @ResponseBody annotation
    ▼
HttpMessageConverter selected (MappingJackson2HttpMessageConverter)
    │
    ▼
User → Jackson serializes → JSON → written to HttpServletResponse
```

### Argument Resolvers Available in Spring MVC

```
@PathVariable          ← from URL path template
@RequestParam          ← from query string or form body
@RequestBody           ← deserialize request body (Jackson)
@RequestHeader         ← specific HTTP header value
@CookieValue           ← specific cookie
@ModelAttribute        ← bind request parameters to a model object
@SessionAttribute      ← from HTTP session
HttpServletRequest     ← raw request object
HttpServletResponse    ← raw response object
Principal              ← from security context
@AuthenticationPrincipal ← Spring Security user details
Pageable               ← Spring Data paging from ?page=0&size=20
```

### Return Value Handlers

```
@ResponseBody + return Object  ← HttpMessageConverter → JSON/XML to body
@ResponseBody + ResponseEntity ← set status + headers + body
void method                    ← no return value (response written directly)
String                         ← view name (for template rendering)
ModelAndView                   ← view name + model
```

---

## 7.15 — HandlerInterceptors vs Filters

Both intercept requests, but at different levels:

```
HTTP Request
    │
    ▼
Filter 1 (Servlet Filter — Tomcat level)
    │
    ▼
Filter 2 (e.g., Spring Security filter chain)
    │
    ▼
DispatcherServlet
    │
    ▼
HandlerInterceptor.preHandle()   ← Spring MVC level
    │
    ▼
@Controller method
    │
    ▼
HandlerInterceptor.postHandle()  ← after controller, before view
    │
    ▼
HandlerInterceptor.afterCompletion()  ← after view rendered (even if exception)
    │
    ▼
Filter 2 post-processing
    │
    ▼
Filter 1 post-processing
    │
    ▼
Response sent
```

| | Filter | HandlerInterceptor |
|--|--------|-------------------|
| Level | Servlet container (Tomcat) | Spring MVC (DispatcherServlet) |
| Access to handler (controller) | No | Yes |
| Access to Spring context | Only via injection | Full access |
| Works on non-Spring requests | Yes | No (only through DS) |
| Registration | `FilterRegistrationBean` | `WebMvcConfigurer.addInterceptors()` |
| Use for | Auth, logging, CORS, compression | Request tracking, model enrichment, audit logging |

---

## 7.16 — Content Negotiation and `HttpMessageConverter`

### How Spring Decides What to Return

```
Client sends: Accept: application/json
Your method returns: User object

Spring:
  1. Collect all registered HttpMessageConverters
  2. Find converters that can write User as application/json
     → MappingJackson2HttpMessageConverter can
  3. Call converter.write(user, application/json, response)
  4. Jackson serializes User → writes JSON to response body
```

### `HttpMessageConverter` List (Default)

```
ByteArrayHttpMessageConverter     application/octet-stream
StringHttpMessageConverter        text/plain
ResourceHttpMessageConverter      */*
FormHttpMessageConverter          application/x-www-form-urlencoded
MappingJackson2HttpMessageConverter  application/json (if Jackson on classpath)
Jaxb2RootElementHttpMessageConverter application/xml (if JAXB present)
```

### `@RequestBody` Deserialization

```
POST /api/users
Content-Type: application/json
Body: {"name":"Alice","age":30}

@PostMapping("/api/users")
public User createUser(@RequestBody User user) { ... }

Spring:
  1. Reads Content-Type: application/json
  2. Finds converter for (User, application/json) → MappingJackson2
  3. Jackson reads input stream → constructs User object
  4. Passes User to method
```

---

## 7.17 — Exception Handling

### `@ExceptionHandler` (Controller-level)

```java
@RestController
public class UserController {

    @GetMapping("/users/{id}")
    public User getUser(@PathVariable Long id) {
        return userService.findById(id)
            .orElseThrow(() -> new UserNotFoundException(id));
    }

    @ExceptionHandler(UserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ErrorResponse handleNotFound(UserNotFoundException ex) {
        return new ErrorResponse("USER_NOT_FOUND", ex.getMessage());
    }
}
```

### `@ControllerAdvice` (Global)

```java
@RestControllerAdvice  // @ControllerAdvice + @ResponseBody
public class GlobalExceptionHandler {

    @ExceptionHandler(UserNotFoundException.class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ErrorResponse handleNotFound(UserNotFoundException ex) {
        return new ErrorResponse("NOT_FOUND", ex.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ErrorResponse handleValidation(MethodArgumentNotValidException ex) {
        List<String> errors = ex.getBindingResult().getFieldErrors().stream()
            .map(e -> e.getField() + ": " + e.getDefaultMessage())
            .collect(toList());
        return new ErrorResponse("VALIDATION_FAILED", errors);
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ErrorResponse handleGeneric(Exception ex, HttpServletRequest req) {
        log.error("Unhandled exception on {}", req.getRequestURI(), ex);
        return new ErrorResponse("INTERNAL_ERROR", "An unexpected error occurred");
    }
}
```

### Exception Resolution in `DispatcherServlet`

```
Exception thrown in @Controller method
    │
    ▼
DispatcherServlet.processHandlerException()
    │
    ├── HandlerExceptionResolver 1: ExceptionHandlerExceptionResolver
    │   → Finds @ExceptionHandler in controller or @ControllerAdvice
    │   → Invokes it → writes response → DONE
    │
    ├── HandlerExceptionResolver 2: ResponseStatusExceptionResolver
    │   → Checks @ResponseStatus on the exception class
    │   → Sends the annotated status code
    │
    └── HandlerExceptionResolver 3: DefaultHandlerExceptionResolver
        → Handles Spring MVC built-in exceptions
          (MethodNotAllowed → 405, TypeMismatch → 400, etc.)
```

---

## 7.18 — Building a Simple HTTP Server From Scratch

This exercise makes Tomcat intuitive by building the same thing manually.

```java
public class SimpleHttpServer {
    public static void main(String[] args) throws IOException {
        ServerSocket server = new ServerSocket(8080);
        ExecutorService pool = Executors.newFixedThreadPool(10);

        System.out.println("HTTP server listening on port 8080");

        while (true) {
            Socket socket = server.accept();
            pool.submit(() -> handleConnection(socket));
        }
    }

    static void handleConnection(Socket socket) {
        try (
            BufferedReader in  = new BufferedReader(new InputStreamReader(socket.getInputStream()));
            OutputStream   out = socket.getOutputStream()
        ) {
            // Parse request line:
            String requestLine = in.readLine();
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            String method = parts[0];
            String path   = parts[1];

            // Read headers (until empty line):
            Map<String, String> headers = new HashMap<>();
            String headerLine;
            while (!(headerLine = in.readLine()).isEmpty()) {
                int colon = headerLine.indexOf(':');
                headers.put(
                    headerLine.substring(0, colon).trim().toLowerCase(),
                    headerLine.substring(colon + 1).trim()
                );
            }

            // Route:
            String body;
            int status;
            if ("GET".equals(method) && "/hello".equals(path)) {
                body   = "{\"message\":\"Hello, World!\"}";
                status = 200;
            } else {
                body   = "{\"error\":\"Not Found\"}";
                status = 404;
            }

            // Write response:
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            String response = "HTTP/1.1 " + status + " OK\r\n"
                + "Content-Type: application/json\r\n"
                + "Content-Length: " + bodyBytes.length + "\r\n"
                + "Connection: close\r\n"
                + "\r\n";

            out.write(response.getBytes(StandardCharsets.UTF_8));
            out.write(bodyBytes);

        } catch (IOException e) {
            e.printStackTrace();
        }
    }
}
```

Test it:
```bash
curl -v http://localhost:8080/hello
curl -v http://localhost:8080/other
```

**What you've built is essentially Tomcat's innermost loop — without the NIO, TLS, keep-alive, SSL, or Servlet API on top.**

---

## 7.19 — Experiments To Run

### Experiment 1: See the raw HTTP wire format

```bash
# Capture what your browser/curl actually sends:
nc -l 8080  # netcat listens on 8080, prints raw bytes

# In another terminal:
curl http://localhost:8080/api/users

# nc prints the raw HTTP request — see the exact wire format
```

### Experiment 2: Test HTTP keep-alive

```bash
# Show connection reuse:
curl -v --http1.1 http://localhost:8080/health http://localhost:8080/health

# Watch: "(Re)using existing connection" in verbose output
# vs
curl -v --http1.0 http://localhost:8080/health  # no keep-alive
```

### Experiment 3: Tomcat thread dump under load

```bash
# Start your Spring Boot app
# Use Apache Bench to generate load:
ab -n 1000 -c 50 http://localhost:8080/api/health

# While running, take a thread dump:
jcmd <pid> Thread.print | grep -A 5 "http-nio-8080-exec"

# Count active vs idle threads
```

### Experiment 4: See the filter chain

Add a custom filter with `System.out.println` before and after `chain.doFilter()`. Add a `HandlerInterceptor` with `System.out.println` in `preHandle`, `postHandle`, and `afterCompletion`. Make a request and observe the exact call order.

### Experiment 5: See content negotiation

```bash
# Request JSON:
curl -H "Accept: application/json" http://localhost:8080/api/users/1

# Request XML (if configured):
curl -H "Accept: application/xml" http://localhost:8080/api/users/1

# Watch Spring select different HttpMessageConverters
```

---

## 7.20 — Mental Model

```
Network Stack:
  DNS → IP
  TCP SYN/SYN-ACK/ACK → connection established
  Optional TLS → encrypted channel
  HTTP text/binary frames over TCP stream

Tomcat:
  Acceptor thread → accept TCP connections
  Poller threads → NIO selector watches for readable data
  Worker thread pool → actually process HTTP and call Servlet

Request path:
  TCP → Tomcat NIO Connector → HTTP parser → HttpServletRequest
      → Filter chain (pre)
      → DispatcherServlet
          → HandlerMapping (find @Controller method)
          → HandlerInterceptor.preHandle()
          → HandlerAdapter (resolve args, invoke method via reflection)
          → HandlerInterceptor.postHandle()
          → HttpMessageConverter (serialize return value)
          → HandlerInterceptor.afterCompletion()
      → Filter chain (post)
  → HttpServletResponse → TCP

HTTP/1.1: text, sequential, keep-alive
HTTP/2:   binary, multiplexed streams, HPACK header compression
TLS:      encryption + authentication above TCP
```

---

## 7.21 — Important Rules

1. **HTTP is text over a TCP stream.** There are no "message boundaries" — the Content-Length header defines where the body ends.
2. **HTTP/1.1 keep-alive is the default.** Connections are reused unless `Connection: close` is set.
3. **HTTP/2 multiplexes multiple streams over one TCP connection.** This solves application-level head-of-line blocking.
4. **Every network call needs a connection timeout AND a read timeout.** No timeout = thread blocked forever.
5. **Tomcat with NIO can hold thousands of open connections with hundreds of threads.** The Poller multiplexes idle connections.
6. **Filters run at the Servlet container level** — before DispatcherServlet. Good for authentication, logging, CORS.
7. **Interceptors run inside Spring MVC** — have access to handler metadata. Good for Spring-specific cross-cutting concerns.
8. **`chain.doFilter()` must be called to pass the request along.** Not calling it short-circuits the chain.
9. **Response headers cannot be changed after the response is committed** (first write/flush).
10. **`@ExceptionHandler` in `@ControllerAdvice` is global.** More specific handlers in `@Controller` take priority.
11. **Content negotiation uses `Accept` header.** Make sure to set `Content-Type` on responses.
12. **DNS caching in JVM is aggressive.** Set `networkaddress.cache.ttl=60` for cloud deployments.

---

## 7.22 — Failure Modes

| Failure | Symptom | Root Cause | Diagnosis | Fix |
|---------|---------|------------|-----------|-----|
| `java.net.ConnectException: Connection refused` | Can't connect | Nothing listening on port, or firewall | `telnet host port` or `nc -zv host port` | Check service is running |
| `java.net.SocketTimeoutException: Read timed out` | Request hangs then fails | Server too slow / hung | Check server logs, thread dump | Add read timeout, fix server |
| `ConnectionPoolTimeoutException` | Requests fail immediately | HTTP client pool exhausted | Metrics: active connections, pool size | Increase pool size or reduce downstream latency |
| `Address already in use` | App fails to start | Port 8080 already bound | `lsof -i :8080` | Kill the other process |
| Tomcat 503 | All requests fail | Tomcat thread pool exhausted | Thread dump: all threads blocked | Increase threads, add timeouts, circuit breaker |
| `Header already committed` exception | Error in logs | Tried to write headers after body started | Code review: ensure no writes before error handling | Use `@ExceptionHandler` properly |
| `Content-Length mismatch` | Response truncated or hanging | Written bytes != Content-Length header | Review response writing code | Let Tomcat set Content-Length |
| Slow DNS lookups | Intermittent high latency | DNS TTL too long, resolver slow | Measure DNS time separately | Set `networkaddress.cache.ttl` |
| `SSLHandshakeException` | TLS failure | Certificate expired/invalid, cipher mismatch | `openssl s_client -connect host:443` | Fix certificate or cipher config |

---

## 7.23 — Interview Questions

1. **What is the 3-way TCP handshake? Why is it necessary?**
2. **What is the difference between TCP and UDP?**
3. **What is HTTP keep-alive? What problem does it solve?**
4. **What is head-of-line blocking in HTTP/1.1? How does HTTP/2 solve it?**
5. **What is HTTP/2 multiplexing? How does it differ from HTTP/1.1 pipelining?**
6. **What is HPACK? Why is HTTP/2 header compression important?**
7. **What are the three timeouts you must configure for any HTTP client call?**
8. **Describe the Tomcat NIO connector's threading model.** (Acceptor → Poller → Worker)
9. **What is the difference between `max-connections` and `max-threads` in Tomcat?**
10. **What is a Servlet? What is the Servlet lifecycle (`init`, `service`, `destroy`)?**
11. **How does the Filter chain work? What happens if `chain.doFilter()` is not called?**
12. **What is `DispatcherServlet`? What pattern does it implement?**
13. **Walk me through a `GET /api/users/42` request through the Spring MVC stack.**
14. **What is `HandlerMapping`? What is `HandlerAdapter`?**
15. **What is the difference between a Filter and a `HandlerInterceptor`?**
16. **What is content negotiation? How does `HttpMessageConverter` work?**
17. **What is the difference between `@ExceptionHandler` on a controller vs `@ControllerAdvice`?**
18. **What HTTP status code should you return for a validation error? A missing resource? An auth failure?**
19. **What is TLS? What does it protect against? What does it NOT protect?**
20. **What is HSTS? What is CORS? What is CSRF?**
21. **What is DNS TTL and why does it matter for microservices?**
22. **What is TIME_WAIT in TCP? When does it cause problems?**
23. **What is HTTP/3 / QUIC? What problem does it solve that HTTP/2 doesn't?**

---

## 7.24 — Trade-offs

| Design Choice | Benefit | Cost |
|---------------|---------|------|
| HTTP/1.1 + connection pool | Simple, widely supported | Head-of-line blocking, multiple connections |
| HTTP/2 | Multiplexing, header compression | More complex, requires TLS in practice |
| TLS termination at app | End-to-end encryption | CPU overhead per connection |
| TLS termination at LB | Offload CPU from app | Unencrypted traffic inside network |
| Large Tomcat thread pool | Handle more concurrent requests | More memory, context switching |
| NIO connector | Fewer threads for many connections | More complex code (though Tomcat hides it) |
| Filter for auth | Works for all requests | No access to Spring context/handler info |
| Interceptor for auth | Rich Spring context access | Only for requests handled by DispatcherServlet |
| Longer keep-alive timeout | Connection reuse, lower latency | More server-side resources held open |

---

## What's Next

You now understand:
- The complete network stack from DNS and TCP through HTTP/1.1, HTTP/2, and TLS
- Tomcat's NIO connector architecture — Acceptor, Poller, Worker threads
- The Servlet API and Filter chain
- How `DispatcherServlet` routes requests through `HandlerMapping` → `HandlerAdapter` → your method
- Argument resolution, `HttpMessageConverter`, and exception handling

**Chapter 8** — Spring Core Internals: IoC container, `BeanFactory`, `ApplicationContext`, component scanning, bean lifecycle from definition to destruction, `BeanPostProcessor`, `BeanFactoryPostProcessor`, and building a miniature DI container from scratch.

---

*Experiments to complete before moving on:*
- [ ] Use `nc -l 8080` to see the raw HTTP wire format of a `curl` request
- [ ] Build and run the simple HTTP server — route `/hello` and `/404`
- [ ] Add a filter + interceptor to your Spring Boot app — observe the call order
- [ ] Take a thread dump while Tomcat is under load — identify worker thread states
- [ ] Try `curl -v --http1.1 URL URL` to see connection reuse in verbose output
