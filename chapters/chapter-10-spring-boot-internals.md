# Chapter 10 — Spring Boot Internals

> **Goal:** Understand what Spring Boot adds on top of Spring — how `SpringApplication.run()`
> works step by step, how auto-configuration decides what beans to create, every
> `@Conditional` annotation and when to use each, starters, embedded Tomcat startup,
> Actuator, configuration property binding, and every key annotation with precise
> use cases. After this chapter you can explain what happens from `main()` to your
> first HTTP response without gaps.

---

## 10.1 — What Spring Boot Actually Is

Spring Boot is NOT a different framework. It is Spring Framework + three things:

```
Spring Boot = Spring Framework
            + Auto-configuration  (creates beans based on classpath)
            + Embedded server     (Tomcat/Jetty/Undertow inside the JAR)
            + Opinionated defaults (sensible production-ready configuration)
```

```
Without Spring Boot:
  - Add 20+ Maven dependencies manually
  - Write XML or @Configuration for every bean
  - Deploy WAR to external Tomcat
  - Configure logging, data source, Jackson separately

With Spring Boot:
  - Add one starter (spring-boot-starter-web)
  - Write your business code
  - java -jar app.jar — everything configured automatically
```

---

## 10.2 — `SpringApplication.run()` — Full Startup Timeline

```java
@SpringBootApplication
public class Application {
    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}
```

This single line triggers a complex 15-phase startup. Here's every step:

```
SpringApplication.run(Application.class, args)
    │
    ▼
Phase 1: SpringApplication constructor
    ├── Determine WebApplicationType:
    │     SERVLET  → if spring-webmvc on classpath (standard Spring Boot)
    │     REACTIVE → if spring-webflux on classpath (WebFlux)
    │     NONE     → no web capabilities
    ├── Load ApplicationContextInitializers from spring.factories
    ├── Load ApplicationListeners from spring.factories
    └── Determine main application class (stack trace scan)

    │
    ▼
Phase 2: SpringApplicationRunListeners.starting()
    └── Publishes ApplicationStartingEvent
        (Logging system initializes here — first logging output)

    │
    ▼
Phase 3: Environment preparation
    ├── Create StandardServletEnvironment
    ├── Load property sources in order:
    │     command-line args
    │     → SPRING_APPLICATION_JSON
    │     → OS environment variables
    │     → System.getProperties()
    │     → application.properties / application.yml
    ├── Bind spring.profiles.active
    ├── Apply ConfigFileApplicationListener (loads profile-specific properties)
    └── Publishes EnvironmentPreparedEvent

    │
    ▼
Phase 4: Print Banner
    └── "  .   ____          _            __ _ _" etc.
        (Customize with banner.txt in resources, or spring.banner.*)

    │
    ▼
Phase 5: Create ApplicationContext
    ├── SERVLET  → AnnotationConfigServletWebServerApplicationContext
    ├── REACTIVE → AnnotationConfigReactiveWebServerApplicationContext
    └── NONE     → AnnotationConfigApplicationContext

    │
    ▼
Phase 6: Apply ApplicationContextInitializers
    └── Each initializer.initialize(context) — custom setup hooks

    │
    ▼
Phase 7: Context preparation
    ├── Register ApplicationArguments bean (access CLI args)
    ├── Register SpringApplication.run()'s source class as a bean
    ├── Apply context initializers
    └── Publishes ApplicationContextInitializedEvent

    │
    ▼
Phase 8: Load BeanDefinitions (context.load())
    ├── Register primary source class (Application.class)
    ├── @SpringBootApplication triggers:
    │     @ComponentScan → scans base package
    │     @EnableAutoConfiguration → triggers auto-config loading
    └── Publishes ApplicationPreparedEvent

    │
    ▼
Phase 9: context.refresh() ← FROM CHAPTER 8
    ├── All BeanDefinitions loaded
    ├── ConfigurationClassPostProcessor:
    │     processes @Configuration, @ComponentScan, @Bean
    │     processes @Import → loads AutoConfigurationImportSelector
    │         → reads META-INF/spring/auto-configuration classes list
    │         → filters with @Conditional
    │         → registers qualifying auto-config BeanDefinitions
    ├── All BeanPostProcessors registered
    ├── All singleton beans instantiated
    ├── EMBEDDED SERVER STARTED HERE:
    │     ServletWebServerApplicationContext.onRefresh()
    │         → createWebServer() → TomcatServletWebServerFactory.getWebServer()
    │         → Tomcat.start() → begins listening on port 8080
    └── ContextRefreshedEvent published

    │
    ▼
Phase 10: Post-refresh
    ├── Call ApplicationRunner.run() beans (in order)
    ├── Call CommandLineRunner.run() beans (in order)
    └── Publishes ApplicationStartedEvent

    │
    ▼
Phase 11: ApplicationReadyEvent published
    └── Application is fully ready to serve requests

Total time: ~2-30 seconds depending on app size
```

---

## 10.3 — `@SpringBootApplication` Unpacked

```java
@SpringBootApplication
public class Application { }
```

This single annotation is a composed annotation of three:

```java
@SpringBootConfiguration   // = @Configuration (marks as configuration class)
@EnableAutoConfiguration   // triggers auto-configuration
@ComponentScan             // scans base package of annotated class
public @interface SpringBootApplication {
    // ...
}
```

### `@SpringBootConfiguration`

```java
@Configuration
public @interface SpringBootConfiguration { }
```

Identifies this as a Spring configuration class. Also marks it as a "spring boot configuration" so Spring Boot test infrastructure can find it.

### `@ComponentScan`

Scans the package of `Application.class` and all sub-packages for `@Component` beans.

```java
// Customize what gets scanned:
@SpringBootApplication(
    scanBasePackages = {"com.example.app", "com.example.shared"},
    excludeFilters = @ComponentScan.Filter(
        type = FilterType.ANNOTATION,
        classes = ExcludeFromScan.class
    )
)
```

**Critical:** If your main class is at `com.example`, `@ComponentScan` picks up everything under `com.example.*`. If you place the main class in the default (unnamed) package, Spring scans everything on the classpath — catastrophically slow and unpredictable. **Always put your main class in a proper package.**

### `@EnableAutoConfiguration`

Triggers Spring Boot's auto-configuration mechanism. This is the key differentiator.

---

## 10.4 — Auto-Configuration: The Mechanism

### How It Works

```
@EnableAutoConfiguration
    │
    ▼
@Import(AutoConfigurationImportSelector.class)
    │
    ▼
AutoConfigurationImportSelector.selectImports():
    │
    ▼
Reads: META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports
       (Spring Boot 2.7+)
       or META-INF/spring.factories [EnableAutoConfiguration key] (older)
    │
    ▼
Gets a list of ~150+ auto-configuration class names:
  org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration
  org.springframework.boot.autoconfigure.data.jpa.JpaRepositoriesAutoConfiguration
  org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration
  org.springframework.boot.autoconfigure.cache.CacheAutoConfiguration
  ... (150+ more)
    │
    ▼
For EACH class: evaluate @Conditional annotations
    │
    ├── @ConditionalOnClass: Is this class on the classpath?
    ├── @ConditionalOnMissingBean: Is this bean NOT already defined?
    ├── @ConditionalOnProperty: Is this property set?
    └── ... (more conditions)
    │
    ├── All conditions met? → Register BeanDefinitions from this config
    └── Any condition fails? → Skip entire config class
```

### Reading the Auto-Configuration File

```bash
# Find all auto-configurations in your app:
jar tf ~/.m2/repository/org/springframework/boot/spring-boot-autoconfigure/*.jar \
  | grep "AutoConfiguration.imports"

# Or in your IDE: look inside spring-boot-autoconfigure-*.jar
# → META-INF/spring/org.springframework.boot...AutoConfiguration.imports
```

### Example: `DataSourceAutoConfiguration`

```java
@AutoConfiguration(before = SqlInitializationAutoConfiguration.class)
@ConditionalOnClass({ DataSource.class, EmbeddedDatabaseType.class })
@ConditionalOnMissingBean(type = "io.r2dbc.spi.ConnectionFactory")
@EnableConfigurationProperties(DataSourceProperties.class)
@Import(DataSourcePoolMetadataProvidersConfiguration.class)
public class DataSourceAutoConfiguration {

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnMissingBean(DataSource.class)  // only if you haven't defined one
    @ConditionalOnSingleCandidate(EmbeddedDatabase.class)
    @Conditional(EmbeddedDatabaseCondition.class)
    protected static class EmbeddedDatabaseConfiguration {
        @Bean
        @ConfigurationPropertiesBinding
        public DataSource dataSource(DataSourceProperties properties) {
            return properties.initializeDataSourceBuilder()
                .type(HikariDataSource.class).build();
        }
    }
}
```

**The pattern:** "If `DataSource.class` is on the classpath AND you haven't defined a `DataSource` bean yourself → create a default one using `application.properties` settings."

---

## 10.5 — All `@Conditional` Annotations (Complete Reference)

These are the building blocks of every auto-configuration decision.

### `@ConditionalOnClass` / `@ConditionalOnMissingClass`

```java
@ConditionalOnClass(HikariDataSource.class)
// Condition is TRUE when HikariDataSource is on the classpath
// Used by: DataSourceAutoConfiguration, HikariCP config

@ConditionalOnMissingClass("com.zaxxer.hikari.HikariDataSource")
// Condition is TRUE when the class is NOT on the classpath
// Use case: provide fallback implementation when primary is absent
```

**When to use:** Control beans that only make sense if a library is present. Don't force users to add exclusions if they don't use a feature.

### `@ConditionalOnBean` / `@ConditionalOnMissingBean`

```java
@ConditionalOnBean(DataSource.class)
// Condition is TRUE when a DataSource bean EXISTS in the context
// Use case: only create JdbcTemplate if DataSource exists

@ConditionalOnMissingBean(DataSource.class)
// Condition is TRUE when NO DataSource bean exists
// Use case: create a default DataSource only if user hasn't defined one
// → THE most important pattern in auto-configuration
```

```java
@Configuration
public class JdbcAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean  // no type = check for same return type
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }
    // If user defines their own JdbcTemplate bean → this one is skipped
}
```

**When to use:** Allow user override. Define defaults that yield to explicit user configuration.

### `@ConditionalOnProperty`

```java
@ConditionalOnProperty(
    prefix = "spring.cache",
    name   = "type",
    havingValue = "redis",
    matchIfMissing = false  // don't create if property not set
)
// Condition TRUE when spring.cache.type=redis

@ConditionalOnProperty(
    name = "feature.payment.enabled",
    havingValue = "true",
    matchIfMissing = false
)
// Feature flag: only create payment beans when explicitly enabled
```

**When to use:**
- Feature toggles (`feature.X.enabled=true`)
- Implementation selection (`cache.type=redis`)
- Environment-specific beans

```yaml
# application.yml:
feature:
  payment:
    enabled: true
```

### `@ConditionalOnWebApplication` / `@ConditionalOnNotWebApplication`

```java
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
// TRUE when running in a servlet-based web app (Spring MVC)

@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
// TRUE when running in a reactive web app (WebFlux)

@ConditionalOnNotWebApplication
// TRUE when NOT a web application (batch job, CLI tool)
```

**When to use:** Different beans for web vs non-web contexts. E.g., `RequestContextHolder` beans only in web apps.

### `@ConditionalOnExpression`

```java
@ConditionalOnExpression("${feature.enabled:false} and '${env}' != 'test'")
// Spring Expression Language — most flexible but hardest to debug
```

**When to use:** Complex conditions involving multiple properties or SpEL logic. Prefer `@ConditionalOnProperty` for simple cases — more readable, better tooling support.

### `@ConditionalOnResource`

```java
@ConditionalOnResource(resources = "classpath:my-config.xml")
// TRUE when the specified resource exists on the classpath
```

**When to use:** Activate a bean only when a configuration file is present. E.g., load custom security config only if `security.properties` exists.

### `@ConditionalOnJava`

```java
@ConditionalOnJava(JavaVersion.SEVENTEEN)
// TRUE when running on Java 17 or later

@ConditionalOnJava(value = JavaVersion.SEVENTEEN,
                   range = ConditionalOnJava.Range.OLDER_THAN)
// TRUE when running on older than Java 17
```

**When to use:** Use newer JDK APIs when available, fall back gracefully on older runtimes.

### `@ConditionalOnSingleCandidate`

```java
@ConditionalOnSingleCandidate(DataSource.class)
// TRUE when exactly ONE DataSource bean exists (or one is marked @Primary)
```

**When to use:** Safe bean creation when only one candidate is unambiguous. E.g., create `JdbcTemplate` only when there's one clear `DataSource`.

### `@ConditionalOnCloudPlatform`

```java
@ConditionalOnCloudPlatform(CloudPlatform.KUBERNETES)
// TRUE when running inside Kubernetes
// Detected via: KUBERNETES_SERVICE_HOST env variable
```

**When to use:** Cloud-specific configuration (K8s probes, cloud metrics, cloud-native service discovery).

### `@Profile` (Not a `@Conditional` but related)

```java
@Bean
@Profile("production")
public DataSource productionDataSource() { ... }

@Bean
@Profile({"test", "dev"})
public DataSource embeddedDataSource() { ... }

@Bean
@Profile("!production")  // any profile EXCEPT production
public MockEmailService mockEmail() { ... }
```

**When to use:** Environment-specific beans. **Do not use** for feature toggles (use `@ConditionalOnProperty` instead — profiles don't compose well).

### Creating Custom `@Conditional`

```java
// Custom condition:
public class OnLinuxCondition implements Condition {
    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return System.getProperty("os.name").toLowerCase().contains("linux");
    }
}

// Custom annotation:
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.METHOD})
@Conditional(OnLinuxCondition.class)
public @interface ConditionalOnLinux { }

// Usage:
@Bean
@ConditionalOnLinux
public SystemMonitor linuxMonitor() { return new LinuxSystemMonitor(); }
```

---

## 10.6 — Starters: What They Actually Contain

A Spring Boot starter is a convenience Maven/Gradle dependency that bundles:
1. Other dependencies (transitively pulls what you need)
2. Auto-configuration classes (META-INF/spring/...AutoConfiguration.imports)

```
spring-boot-starter-web
    ├── spring-boot-starter           (core, logging)
    │     ├── spring-boot
    │     ├── spring-boot-autoconfigure
    │     └── spring-boot-starter-logging (Logback)
    ├── spring-boot-starter-json      (Jackson)
    │     ├── jackson-databind
    │     ├── jackson-datatype-jdk8
    │     └── jackson-module-parameter-names
    ├── spring-boot-starter-tomcat    (embedded Tomcat)
    │     ├── tomcat-embed-core
    │     ├── tomcat-embed-el
    │     └── tomcat-embed-websocket
    └── spring-web
    └── spring-webmvc
```

Adding `spring-boot-starter-web` pulls all of this automatically. The auto-configuration then sees these classes on the classpath and creates the appropriate beans.

### Key Starters

```
spring-boot-starter              → Core (logging, yaml, spring-core)
spring-boot-starter-web          → Spring MVC + embedded Tomcat + Jackson
spring-boot-starter-webflux      → Spring WebFlux + Reactor + embedded Netty
spring-boot-starter-data-jpa     → JPA + Hibernate + Spring Data JPA
spring-boot-starter-data-redis   → Spring Data Redis + Lettuce client
spring-boot-starter-security     → Spring Security
spring-boot-starter-test         → JUnit 5, Mockito, AssertJ, Spring Test
spring-boot-starter-actuator     → Actuator endpoints
spring-boot-starter-validation   → Bean Validation (Hibernate Validator)
spring-boot-starter-aop          → Spring AOP + AspectJ
spring-boot-starter-cache        → Spring Cache abstraction
spring-boot-starter-mail         → JavaMail
spring-boot-starter-quartz       → Quartz Scheduler
spring-boot-starter-oauth2-client → OAuth2 client support
spring-boot-starter-oauth2-resource-server → JWT/OAuth2 resource server
```

### Writing Your Own Starter

A custom starter follows this structure:

```
my-library-spring-boot-starter/
  my-library-spring-boot-autoconfigure/
    src/main/java/
      MyLibraryAutoConfiguration.java   (@AutoConfiguration class)
      MyLibraryProperties.java           (@ConfigurationProperties)
    src/main/resources/
      META-INF/spring/
        org.springframework.boot.autoconfigure.AutoConfiguration.imports
        (contains: com.example.MyLibraryAutoConfiguration)
  my-library-spring-boot-starter/
    pom.xml  (just dependencies: autoconfigure + the actual library)
```

---

## 10.7 — Embedded Server Startup

Spring Boot embeds the servlet container inside the JAR. No need for external Tomcat.

### How It Works

```
application context = AnnotationConfigServletWebServerApplicationContext
    │
    │ refresh() → onRefresh()
    ▼
createWebServer()
    │
    ├── Finds ServletWebServerFactory bean:
    │     TomcatServletWebServerFactory    (spring-boot-starter-web)
    │     JettyServletWebServerFactory     (spring-boot-starter-jetty)
    │     UndertowServletWebServerFactory  (spring-boot-starter-undertow)
    │
    ▼
TomcatServletWebServerFactory.getWebServer(initializer)
    │
    ├── new Tomcat()
    ├── Configure connector (port, SSL, compression...)
    ├── Create StandardContext for the web app
    ├── Register Servlets and Filters (DispatcherServlet, Spring Security filters...)
    ├── tomcat.start()
    │     → Tomcat begins listening on 8080
    └── Returns TomcatWebServer (wrapper)
    │
    ▼
WebServerStartedEvent published
    │
    ▼
"Started Application in 2.345 seconds" logged
```

### Customizing Embedded Tomcat

```java
@Bean
public TomcatServletWebServerFactory tomcatFactory() {
    TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory();
    factory.setPort(8080);
    factory.setContextPath("/api");
    factory.addConnectorCustomizers(connector -> {
        connector.setMaxPostSize(20 * 1024 * 1024); // 20MB
    });
    factory.addContextCustomizers(context -> {
        context.setSessionTimeout(30); // 30 minutes
    });
    return factory;
}
```

Or via `application.properties`:

```yaml
server:
  port: 8080
  servlet:
    context-path: /api
  tomcat:
    threads:
      max: 200
      min-spare: 10
    accept-count: 100
    max-connections: 8192
    connection-timeout: 20000
  compression:
    enabled: true
    min-response-size: 2048
    mime-types: application/json,text/html
  ssl:
    key-store: classpath:keystore.p12
    key-store-password: changeit
  http2:
    enabled: true
```

### Switching from Tomcat to Undertow

```xml
<!-- pom.xml -->
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-web</artifactId>
    <exclusions>
        <exclusion>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-tomcat</artifactId>
        </exclusion>
    </exclusions>
</dependency>

<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-undertow</artifactId>
</dependency>
```

Auto-configuration detects Undertow on classpath → uses `UndertowServletWebServerFactory`.

---

## 10.8 — Configuration Properties Binding

### `@ConfigurationProperties` (Type-Safe Properties)

The preferred way to bind multiple related properties:

```java
@ConfigurationProperties(prefix = "payment")
@Validated  // enables Bean Validation on properties
public class PaymentProperties {

    @NotBlank
    private String apiKey;

    @Min(1) @Max(60)
    private int timeoutSeconds = 30;  // default value

    private RetryConfig retry = new RetryConfig();

    @Valid
    public static class RetryConfig {
        private int maxAttempts = 3;
        @Min(100)
        private long backoffMs = 500;
        // getters + setters
    }

    // getters + setters (required for binding)
}
```

```yaml
# application.yml
payment:
  api-key: sk_live_abc123
  timeout-seconds: 15
  retry:
    max-attempts: 5
    backoff-ms: 1000
```

Enable in configuration class:

```java
@Configuration
@EnableConfigurationProperties(PaymentProperties.class)
// Or just add @ConfigurationPropertiesScan to @SpringBootApplication
public class PaymentConfig { }
```

Or annotate the class with `@Component` (simple, but couples the POJO to Spring).

### `@Value` vs `@ConfigurationProperties`

```
@Value:
  ✓ Single properties
  ✓ Simple injection with defaults
  ✗ No type safety for complex structures
  ✗ No validation
  ✗ Harder to test (inject via field)

@ConfigurationProperties:
  ✓ Groups of related properties
  ✓ Type-safe binding (POJO)
  ✓ Validation with @Validated
  ✓ IDE autocompletion (with spring-boot-configuration-processor)
  ✓ Easier to test (just create the POJO)
  ✗ Slightly more setup
```

**Rule:** Use `@Value` for single values in one-off cases. Use `@ConfigurationProperties` for any group of 2+ related properties.

### Property Relaxed Binding

Spring Boot accepts multiple formats for the same property:

```
Property: payment.apiKey

These all bind to the same field:
  payment.apiKey        (camelCase)
  payment.api-key       (kebab-case — RECOMMENDED)
  payment.api_key       (underscore)
  PAYMENT_API_KEY       (uppercase — for environment variables)
```

```yaml
# application.yml (recommended: kebab-case)
payment:
  api-key: sk_live_abc123
```

```bash
# Environment variable (uppercase with underscore):
export PAYMENT_API_KEY=sk_live_abc123
```

### Property Resolution Order (Revisited)

```
Highest priority → Lowest:
  1. Command line arguments:     --server.port=9090
  2. SPRING_APPLICATION_JSON:    JSON object in env var
  3. JNDI (java:comp/env)
  4. System properties:          -Dserver.port=9090
  5. OS environment variables:   SERVER_PORT=9090
  6. application-{profile}.yml  (profile-specific, in classpath)
  7. application.yml             (in classpath)
  8. application-{profile}.yml  (in config/ directory)
  9. application.yml             (in config/ directory — overrides classpath)
  10. @PropertySource             (explicit, lowest)
  11. Default values              (@Value("${prop:default}"))
```

---

## 10.9 — Spring Boot Profiles (Advanced)

### Profile Activation

```bash
# Startup:
java -Dspring.profiles.active=prod -jar app.jar
java --spring.profiles.active=prod -jar app.jar

# Environment variable:
SPRING_PROFILES_ACTIVE=prod java -jar app.jar

# Multiple profiles:
SPRING_PROFILES_ACTIVE=prod,eu-region java -jar app.jar
```

```yaml
# application.yml — always loaded
spring:
  profiles:
    active: dev  # default active profile (override at runtime)
    group:
      prod: [prod-db, prod-cache, prod-monitoring]  # profile groups (Spring Boot 2.4+)
      dev:  [dev-db, dev-cache]
```

### Profile-Specific Config Files

```
src/main/resources/
  application.yml               ← always loaded (base config)
  application-dev.yml           ← loaded when 'dev' profile active
  application-prod.yml          ← loaded when 'prod' profile active
  application-prod-db.yml       ← loaded when 'prod-db' profile active
```

Profile-specific files override the base file for same keys.

### Multi-Document YAML Files (Spring Boot 2.4+)

```yaml
# application.yml — all in one file using --- separators

spring:
  application:
    name: my-app
  datasource:
    url: jdbc:h2:mem:testdb  # default

---
spring:
  config:
    activate:
      on-profile: prod
  datasource:
    url: jdbc:postgresql://prod-db:5432/myapp
    username: ${DB_USER}
    password: ${DB_PASS}

---
spring:
  config:
    activate:
      on-profile: dev
  datasource:
    url: jdbc:postgresql://localhost:5432/myapp_dev
```

### `@Profile` on Beans vs `@ConditionalOnProperty`

```java
// @Profile: binary — bean exists or not based on active profile
@Bean
@Profile("prod")
public EmailService realEmailService() { return new SmtpEmailService(); }

@Bean
@Profile("!prod")
public EmailService mockEmailService() { return new NoOpEmailService(); }

// @ConditionalOnProperty: fine-grained control via properties
@Bean
@ConditionalOnProperty("email.service.enabled")
public EmailService emailService() { return new SmtpEmailService(); }
```

**Use `@Profile` for:** environment/deployment tier (dev/test/prod).
**Use `@ConditionalOnProperty` for:** feature flags, optional modules, implementation selection.

---

## 10.10 — Spring Boot Actuator

Actuator exposes production-ready endpoints for monitoring and management.

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

### Endpoints

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,loggers,env,beans,mappings,threaddump,heapdump
        # include: "*"  (expose all — careful in production!)
  endpoint:
    health:
      show-details: always   # or: when-authorized
    shutdown:
      enabled: true          # POST /actuator/shutdown — stop the app
  server:
    port: 8081               # expose actuator on separate port
```

### Key Endpoints

```
GET /actuator/health
  Shows application health:
  {
    "status": "UP",
    "components": {
      "db":    { "status": "UP", "details": {"database": "PostgreSQL"} },
      "redis": { "status": "UP" },
      "disk":  { "status": "UP", "details": {"free": 104857600, "threshold": 10485760} }
    }
  }

GET /actuator/info
  Shows application info (from build, git, etc.):
  { "app": { "name": "my-service", "version": "1.0.0" } }
  Configure with: info.app.name=@project.name@

GET /actuator/metrics
  Lists all available metric names

GET /actuator/metrics/jvm.memory.used
  { "name": "jvm.memory.used", "measurements": [{"statistic":"VALUE","value":1234567890}] }

GET /actuator/metrics/http.server.requests
  Per-endpoint request count, latency, error rate

GET /actuator/env
  All properties and their sources
  WARNING: exposes sensitive values — secure this endpoint!

GET /actuator/beans
  All beans in the ApplicationContext (class, dependencies, scope)

GET /actuator/mappings
  All @RequestMapping routes

GET /actuator/loggers
  Current log levels
POST /actuator/loggers/com.example
  { "configuredLevel": "DEBUG" }
  → Change log level at runtime without restart!

GET /actuator/threaddump
  Thread dump (like jstack)

GET /actuator/heapdump
  Downloads heap dump file

GET /actuator/conditions
  Which auto-configurations matched/didn't and why
  (Critical for debugging auto-config)

GET /actuator/scheduledtasks
  All @Scheduled tasks

GET /actuator/caches
  Cache contents summary

POST /actuator/shutdown
  Graceful shutdown (requires enable above)
```

### Custom Health Indicator

```java
@Component
public class PaymentGatewayHealthIndicator implements HealthIndicator {

    @Autowired
    private PaymentClient paymentClient;

    @Override
    public Health health() {
        try {
            boolean reachable = paymentClient.ping();
            if (reachable) {
                return Health.up()
                    .withDetail("responseTime", "45ms")
                    .build();
            }
            return Health.down()
                .withDetail("error", "Payment gateway unreachable")
                .build();
        } catch (Exception e) {
            return Health.down(e).build();
        }
    }
}
```

### Custom Info Contributor

```java
@Component
public class BuildInfoContributor implements InfoContributor {

    @Override
    public void contribute(Info.Builder builder) {
        builder.withDetail("build", Map.of(
            "time", LocalDateTime.now(),
            "version", "1.0.0",
            "commit", System.getenv("GIT_COMMIT")
        ));
    }
}
```

### Securing Actuator

```java
@Configuration
public class ActuatorSecurityConfig {

    @Bean
    public SecurityFilterChain actuatorSecurity(HttpSecurity http) throws Exception {
        http
            .requestMatcher(EndpointRequest.toAnyEndpoint())
            .authorizeRequests()
                .requestMatchers(EndpointRequest.to("health", "info")).permitAll()
                .anyRequest().hasRole("ADMIN")
            .and()
            .httpBasic();
        return http.build();
    }
}
```

---

## 10.11 — Complete Spring Boot Annotation Reference

### Core Application Annotations

```java
@SpringBootApplication
// Composed of: @SpringBootConfiguration + @EnableAutoConfiguration + @ComponentScan
// Place on the main class. Starting point for everything.
// Use: ALWAYS on main class, never on other classes.

@SpringBootConfiguration
// = @Configuration, marks the Spring Boot primary config source
// Use: only if you need to split the main class for testing

@EnableAutoConfiguration
// Triggers auto-configuration loading from META-INF/spring/
// Use: implicit in @SpringBootApplication. Explicit only if not using @SBA.

@ImportAutoConfiguration
// Manually import specific auto-configuration classes (for testing)
// Use: @SpringBootTest slices, custom test configs
```

### Bean Declaration Annotations

```java
@Component
// Generic Spring-managed bean. Base of the stereotype hierarchy.
// Use: utility classes, helpers that don't fit a more specific stereotype.

@Service
// Business logic layer. Semantically: "I contain business operations."
// Use: Service classes containing domain/business logic.
// Note: functionally identical to @Component — the distinction is semantic.

@Repository
// Data access layer. Adds exception translation:
//   JDBC/JPA exceptions → Spring's DataAccessException hierarchy.
// Use: DAO/Repository classes. Always use for data access code.

@Controller
// Spring MVC controller. Returns view names (for templates).
// Use: when rendering HTML views (Thymeleaf, FreeMarker).

@RestController
// = @Controller + @ResponseBody on every method.
// Use: REST APIs that return JSON/XML (most common in modern apps).

@ControllerAdvice / @RestControllerAdvice
// Cross-cutting controller concerns: exception handling, model binding.
// @RestControllerAdvice = @ControllerAdvice + @ResponseBody.
// Use: global exception handlers, global model attributes.

@Configuration
// Contains @Bean factory methods. CGLIB proxied (Chapter 9).
// Use: programmatic bean configuration, infrastructure setup.

@Configuration(proxyBeanMethods = false)
// Not CGLIB proxied. @Bean methods are plain Java methods.
// Use: configuration classes where @Bean methods never call each other.
//      Faster startup, less bytecode generation.

@Bean
// Declares a method as a factory for a Spring bean.
// Use: when @Component scanning doesn't work (3rd party classes, conditional beans).
// Always inside a @Configuration class.

@Import
// Import additional @Configuration classes into the current context.
// Use: modular configuration. Auto-configuration uses this internally.

@ImportResource
// Import XML bean configuration files.
// Use: migrating from XML to Java config (legacy support).
```

### Dependency Injection Annotations

```java
@Autowired
// Inject a dependency by type.
// Use: constructor (preferred), setter, or field injection.
// @Autowired(required = false): inject if bean exists, null otherwise.

@Qualifier("beanName")
// Disambiguate when multiple beans of same type exist.
// Use: with @Autowired when @Primary is insufficient.

@Primary
// Mark bean as the default when multiple candidates exist.
// Use: on the "main" implementation when multiple implementations of same type.

@Resource(name = "beanName")
// JSR-250. Inject by name first, then by type.
// Use: when you need name-based injection without @Qualifier.

@Inject
// JSR-330 equivalent of @Autowired (no required=false option).
// Use: when writing portable code not tied to Spring API.

@Lazy
// Lazy initialization — create only on first use.
// Use: heavy beans that may not always be needed; break circular dependencies.

@Value("${property:default}")
// Inject a property value or SpEL expression.
// Use: single configuration values, environment variables.
// Prefer @ConfigurationProperties for multiple related values.

@Scope("prototype")
// Control bean scope.
// Values: singleton (default), prototype, request, session, application
// Use: prototype for stateful per-use beans; request/session for web scopes.
```

### Web Layer Annotations

```java
@RequestMapping(path = "/api/orders", method = RequestMethod.GET)
// Map HTTP requests to handler methods/classes.
// Use: on class (base path) and method (specific path + method).

// Shortcut annotations (all equivalent to @RequestMapping with method specified):
@GetMapping("/path")      // GET
@PostMapping("/path")     // POST
@PutMapping("/path")      // PUT
@PatchMapping("/path")    // PATCH
@DeleteMapping("/path")   // DELETE

@PathVariable("id")
// Extract URI template variable {id} from path.
// Use: GET /orders/{id} → @PathVariable Long id

@RequestParam("page")
// Extract query parameter or form field.
// @RequestParam(defaultValue = "0") int page
// Use: GET /orders?page=2&size=10

@RequestBody
// Deserialize HTTP request body via HttpMessageConverter.
// Use: POST/PUT with JSON/XML request body.

@ResponseBody
// Serialize return value to HTTP response body.
// Auto-applied by @RestController on all methods.

@ResponseStatus(HttpStatus.CREATED)
// Set HTTP status code for a method or exception class.
// Use: indicate 201 Created on POST, 204 No Content on DELETE.

@RequestHeader("Authorization")
// Extract HTTP header value.
// Use: read Authorization, Accept-Language, X-Request-Id headers.

@CookieValue("sessionId")
// Extract cookie value.
// Use: read authentication cookies.

@ModelAttribute
// Bind request params to a model object, or add to model.
// Use: form submission binding; populate model before controllers run.

@SessionAttributes("cart")
// Store model attributes in session between requests.
// Use: multi-step forms, shopping cart across requests.

@CrossOrigin(origins = "https://frontend.example.com")
// Enable CORS for specific controllers or methods.
// Use: when frontend and backend are on different origins.
// Prefer WebMvcConfigurer.addCorsMappings() for global config.

@ExceptionHandler(UserNotFoundException.class)
// Handle specific exception in a controller or @ControllerAdvice.
// Use: translate exceptions to HTTP responses.

@InitBinder
// Customize data binding for a controller.
// Use: register custom editors/validators, restrict bindable fields.

@Valid / @Validated
// Trigger Bean Validation on method parameters.
// @Valid: standard JSR-380.
// @Validated: Spring's extension (supports validation groups).
// Use: validate @RequestBody, @ModelAttribute, @PathVariable, @RequestParam.
```

### Data + Transaction Annotations

```java
@Transactional
// Wrap method/class in a database transaction.
// Use: service methods that modify data.
// Default rollback: RuntimeException and Error only.
// See Chapter 9 for full details.

@Transactional(readOnly = true)
// Optimize for read-only operations.
// Use: all query methods (getX, findX, listX).

@PersistenceContext
// Inject JPA EntityManager.
// Use: in repositories that need direct EntityManager access.

@Entity
// Mark class as JPA entity (mapped to a table).
// Use: on all database entity classes.

@Table(name = "orders")
// Specify table name (if different from class name).

@Id
// Mark the primary key field.

@GeneratedValue(strategy = GenerationType.IDENTITY)
// Auto-generate primary key.
// IDENTITY: DB auto-increment.
// SEQUENCE: DB sequence (better for Hibernate batch inserts).
// AUTO: JPA chooses.
// TABLE: JPA-managed sequence table (slow — avoid).

@Column(name = "created_at", nullable = false, updatable = false)
// Map field to column with constraints.

@OneToMany(mappedBy = "order", fetch = FetchType.LAZY, cascade = CascadeType.ALL)
// One-to-many relationship.
// LAZY: don't load collection until accessed (default for @OneToMany).
// cascade = ALL: persist/delete children with parent.

@ManyToOne(fetch = FetchType.LAZY)
// Many-to-one relationship. LAZY prevents N+1 problems.

@ManyToMany(fetch = FetchType.LAZY)
// Many-to-many via join table.

@JoinColumn(name = "user_id")
// Define foreign key column.

@Version
// Optimistic locking. Incremented on every update.
// Use: prevent lost updates under concurrency.

@CreationTimestamp
// Hibernate-specific: auto-set on insert.
@UpdateTimestamp
// Hibernate-specific: auto-set on insert and update.

// Spring Data Repository annotations:
@Repository
// Marks as repository (enables exception translation).

@Query("SELECT u FROM User u WHERE u.email = :email")
// Custom JPQL or native SQL query.
// @Query(value = "...", nativeQuery = true) for native SQL.

@Modifying
// Required with @Query for UPDATE/DELETE operations.
// @Modifying(clearAutomatically = true): clear persistence context after.

@Param("email")
// Bind method parameter to named query parameter.

@EntityGraph(attributePaths = {"orders", "orders.items"})
// Eagerly load specified associations (avoids N+1 without changing mapping).
// Use: when you always need the associations in a specific repository method.

@Lock(LockModeType.PESSIMISTIC_WRITE)
// Apply pessimistic lock on query result.
// Use: critical sections where optimistic locking isn't sufficient.
```

### AOP + Interception Annotations

```java
@Aspect
// Mark class as an aspect (contains pointcuts and advice).
// Must also be a @Component.

@Pointcut("execution(* com.example.service.*.*(..))")
// Declare a reusable pointcut expression.
// Use: define once, reference in multiple advice methods.

@Before("pointcutMethod()")
// Run before the matched method.
@After("pointcutMethod()")
// Run after, regardless of outcome (like finally).
@AfterReturning(pointcut = "...", returning = "result")
// Run after successful return.
@AfterThrowing(pointcut = "...", throwing = "ex")
// Run after exception.
@Around("pointcutMethod()")
// Wraps the method — most powerful.

@EnableAspectJAutoProxy
// Enable @Aspect processing.
// Auto-enabled by spring-boot-autoconfigure when spring-aspects is on classpath.
```

### Scheduling Annotations

```java
@EnableScheduling
// Enable @Scheduled annotation processing.
// Use: on a @Configuration class. Auto-enabled in Spring Boot with property.

@Scheduled(fixedDelay = 5000)
// Run 5 seconds AFTER previous execution completes.
// Use: tasks where rate should adapt to execution time.

@Scheduled(fixedRate = 5000)
// Run every 5 seconds from start time.
// Use: tasks that must fire at regular wall-clock intervals.

@Scheduled(initialDelay = 10000, fixedRate = 5000)
// Wait 10 seconds before first execution, then every 5 seconds.
// Use: give app time to initialize before first run.

@Scheduled(cron = "0 0 2 * * ?")
// Cron expression: seconds minutes hours day month weekday
// "0 0 2 * * ?" = every day at 2:00:00 AM
// Use: calendar-based scheduling (nightly, weekly, monthly).
// Use: https://crontab.guru to validate expressions.

// Cron format: sec min hour day month weekday
// 0/5 * * * * ?   = every 5 seconds
// 0 */10 * * * ?  = every 10 minutes
// 0 0 9-17 * * MON-FRI = 9-5 on weekdays

@EnableAsync / @Async
// See Chapter 9.
```

### Caching Annotations

```java
@EnableCaching
// Enable @Cacheable/@CacheEvict/@CachePut processing.
// Use: on @Configuration class.

@Cacheable(value = "products", key = "#id")
// Cache method result. Don't call method on cache hit.
// Use: expensive read methods (DB, HTTP calls).
// key: SpEL expression. Default: all params.
// condition: only cache if SpEL is true.
// unless: don't cache if SpEL is true (applied after method runs).
// sync = true: single-thread execution on cache miss (prevents stampede).

@CachePut(value = "products", key = "#result.id")
// Always execute method, update cache with result.
// Use: update methods — keep cache fresh without eviction.

@CacheEvict(value = "products", key = "#id")
// Execute method, evict cache entry after.
// allEntries = true: evict entire cache.
// beforeInvocation = true: evict BEFORE method (even on exception).
// Use: delete methods.

@Caching
// Apply multiple cache operations on one method:
@Caching(
    evict = { @CacheEvict("products"), @CacheEvict(value = "categories", key = "#product.categoryId") },
    put = { @CachePut(value = "product-v2", key = "#result.id") }
)
public Product updateProduct(Product product) { ... }
```

### Testing Annotations

```java
@SpringBootTest
// Load the full ApplicationContext for integration tests.
// webEnvironment = MOCK (default), RANDOM_PORT, DEFINED_PORT, NONE.
// Use: full integration tests.

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// Starts real embedded server on random port.
// Use: full HTTP integration tests with TestRestTemplate or WebTestClient.

@WebMvcTest(UserController.class)
// Load ONLY the web layer (controllers, filters, MockMvc).
// Mocks the service layer.
// Use: unit test controllers in isolation from service/repository.

@DataJpaTest
// Load ONLY JPA layer (entities, repositories, in-memory DB).
// Mocks web/service layer.
// Use: test repository queries in isolation.

@DataRedisTest
// Load only Redis components.

@JsonTest
// Load only JSON serialization/deserialization components.
// Use: test Jackson @JsonProperty, @JsonIgnore, etc.

@MockBean
// Create a Mockito mock and add it to the Spring context.
// Replaces existing bean if present.
// Use: mock dependencies in @WebMvcTest, @DataJpaTest slices.

@SpyBean
// Spy on a real Spring bean (partial mock).
// Use: when you need real behavior but want to verify calls.

@TestConfiguration
// @Configuration class only loaded during tests.
// Use: test-specific beans that shouldn't exist in production.

@DirtiesContext
// Force context reload after the test.
// Use: when a test modifies shared state in the context.
// Expensive — use sparingly.

@ActiveProfiles("test")
// Activate specific profiles for the test.

@TestPropertySource(properties = "payment.timeout=100")
// Override properties for a test.

@AutoConfigureMockMvc
// Auto-configure MockMvc in @SpringBootTest.
// Use: when you want MockMvc in a full context test.

@AutoConfigureTestDatabase(replace = Replace.ANY)
// Replace DataSource with in-memory H2 for testing.
// replace = NONE: keep configured DataSource.
```

### Event-Driven Annotations

```java
@EventListener
// Handle Spring application events (ApplicationEvent subclasses).
// Use: decouple components via events.
// Can return a new event to chain event publishing.

@EventListener(condition = "#event.order.amount > 1000")
// Conditional event handling with SpEL.

@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
// Handle event only after the current transaction commits.
// phase options: AFTER_COMMIT (default), AFTER_ROLLBACK, AFTER_COMPLETION, BEFORE_COMMIT
// Use: send notifications only after data is persisted.

@ApplicationListener<ContextRefreshedEvent>
// Implement ApplicationListener interface (older alternative to @EventListener).
// Use: @EventListener is preferred in modern code.
```

### Security Annotations (Spring Security)

```java
@EnableWebSecurity
// Enable Spring Security's web security support.
// Auto-applied by SecurityAutoConfiguration in Spring Boot.

@EnableMethodSecurity
// Enable method-level security (@PreAuthorize, @PostAuthorize).
// Replaces @EnableGlobalMethodSecurity in Spring Security 5.6+.

@PreAuthorize("hasRole('ADMIN') or #userId == authentication.principal.id")
// Check authorization BEFORE method executes.
// Use: most common method security annotation.
// SpEL expression: can access method params and authentication.

@PostAuthorize("returnObject.userId == authentication.principal.id")
// Check authorization AFTER method executes (access return value).
// Use: verify that returned data belongs to current user.

@Secured({"ROLE_ADMIN", "ROLE_MODERATOR"})
// Simple role check (no SpEL).
// Use: when simple role checks are sufficient.

@RolesAllowed("ADMIN")
// JSR-250 equivalent of @Secured.
// Use: for JSR-250 compliance.

@PreFilter("filterObject.userId == authentication.principal.id")
// Filter collection input before method executes.
@PostFilter("filterObject.userId == authentication.principal.id")
// Filter collection return value after method executes.
```

### Validation Annotations (JSR-380 / Bean Validation)

```java
// On entities and DTOs:
@NotNull                    // must not be null
@NotBlank                   // must not be null, empty, or whitespace (String)
@NotEmpty                   // must not be null or empty (String, Collection, Map, Array)
@Size(min = 2, max = 50)    // size within range
@Min(0) @Max(150)           // numeric range
@Positive / @PositiveOrZero // > 0 or >= 0
@Negative / @NegativeOrZero
@Email                      // valid email format
@Pattern(regexp = "\\d{10}") // regex match
@Future / @FutureOrPresent  // date in the future
@Past / @PastOrPresent      // date in the past
@Digits(integer=5, fraction=2) // decimal digits
@DecimalMin("0.0") @DecimalMax("999.99")

// On method parameters:
@Valid          // cascade validation into nested objects
@Validated      // Spring's @Valid + group support

// Custom validator:
@Constraint(validatedBy = PhoneNumberValidator.class)
@Retention(RUNTIME) @Target({FIELD, PARAMETER})
public @interface ValidPhone {
    String message() default "Invalid phone number";
    Class<?>[] groups() default {};
    Class<? extends Payload>[] payload() default {};
}
```

### Lombok Annotations (Commonly Used in Spring Projects)

```java
@Data               // @Getter + @Setter + @EqualsAndHashCode + @ToString + @RequiredArgsConstructor
@Getter / @Setter   // generate getters/setters
@NoArgsConstructor  // generate no-arg constructor (required by JPA)
@AllArgsConstructor // generate all-args constructor
@RequiredArgsConstructor  // constructor for final/non-null fields (Spring-compatible!)
@Builder            // builder pattern
@Value              // immutable @Data (like a record but mutable-friendly)
@ToString           // generate toString()
@EqualsAndHashCode  // generate equals() and hashCode()
@Slf4j              // private static final Logger log = LoggerFactory.getLogger(...)
@NonNull            // null check in constructor/setter

// Spring Boot + Lombok best practice:
@Service
@RequiredArgsConstructor  // generates constructor for final fields
public class OrderService {
    private final PaymentService paymentService;  // auto-injected by Spring!
    private final InventoryService inventoryService;
    // No need to write constructor or @Autowired
}
```

---

## 10.12 — `ApplicationRunner` and `CommandLineRunner`

Run code after the context is fully started but before `ApplicationReadyEvent`:

```java
@Component
@Order(1)  // execution order
public class DatabaseInitializer implements ApplicationRunner {

    @Autowired
    private UserRepository userRepository;

    @Override
    public void run(ApplicationArguments args) throws Exception {
        // ApplicationArguments provides access to:
        // --name=value options: args.getOptionValues("name")
        // non-option args: args.getNonOptionArgs()

        if (userRepository.count() == 0) {
            userRepository.save(new User("admin@example.com"));
            log.info("Admin user created");
        }

        // Check for specific command-line args:
        if (args.containsOption("seed-data")) {
            seedTestData();
        }
    }
}

@Component
@Order(2)
public class CacheWarmer implements CommandLineRunner {

    @Override
    public void run(String... args) throws Exception {
        // Simpler: just receives raw String[] args
        productService.warmCache();
    }
}
```

**When to use which:**
- `ApplicationRunner`: when you need structured access to command-line arguments
- `CommandLineRunner`: simple cases, raw String args
- Both: initialization tasks (seed data, cache warm-up, connection validation)
- **Do NOT use `@PostConstruct`** for things that need the full context — by `@PostConstruct` time, not all beans are necessarily initialized

---

## 10.13 — Spring Boot Auto-Configuration Debug

### See What Was and Wasn't Configured

```bash
# Endpoint (runtime):
curl http://localhost:8080/actuator/conditions

# Log level (startup):
--debug flag: java --debug -jar app.jar

# Produces "CONDITIONS EVALUATION REPORT":
============================
CONDITIONS EVALUATION REPORT
============================

Positive matches:
-----------------
   DataSourceAutoConfiguration matched:
      - @ConditionalOnClass found required class 'com.zaxxer.hikari.HikariDataSource'
      - @ConditionalOnMissingBean (DataSource) did not find any beans

Negative matches:
-----------------
   MongoAutoConfiguration:
      Did not match:
         - @ConditionalOnClass did not find required class 'com.mongodb.MongoClient'

Exclusions:
-----------
   None

Unconditional classes:
----------------------
   org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
```

### Excluding Auto-Configuration

```java
@SpringBootApplication(
    exclude = {
        DataSourceAutoConfiguration.class,
        SecurityAutoConfiguration.class
    }
)
public class Application { }
```

Or via properties:
```yaml
spring:
  autoconfigure:
    exclude:
      - org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration
```

---

## 10.14 — The `ApplicationContext` Hierarchy in Spring Boot

Spring Boot creates a two-level context hierarchy for web apps:

```
Bootstrap Context (optional, Spring Cloud)
    │
    ▼
Root ApplicationContext (parent)
    ├── @Service beans
    ├── @Repository beans
    ├── DataSource, TransactionManager
    ├── Auto-configured infrastructure beans
    └── Application-level beans

    ▼  (is parent of)

Servlet WebApplicationContext (child)
    ├── @Controller beans
    ├── HandlerMappings
    ├── ViewResolvers
    ├── DispatcherServlet
    └── Web-specific beans

Child can see parent's beans.
Parent CANNOT see child's beans.
```

In Spring Boot (embedded server), these are merged into one context:
`AnnotationConfigServletWebServerApplicationContext`.

---

## 10.15 — Graceful Shutdown

```yaml
server:
  shutdown: graceful  # default: immediate

spring:
  lifecycle:
    timeout-per-shutdown-phase: 30s  # wait up to 30s for in-flight requests
```

```
SIGTERM received (or actuator /shutdown)
    │
    ▼
Tomcat: stop accepting new connections
    │
    ▼
Wait for in-flight requests to complete (up to timeout)
    │
    ▼
ApplicationContext.close()
    │
    ▼
@PreDestroy methods called
DisposableBean.destroy() called
    │
    ▼
Thread pools shut down
DB connections returned to pool
    │
    ▼
Process exits with code 0
```

---

## 10.16 — Experiments To Run

### Experiment 1: Debug auto-configuration

```bash
java --debug -jar your-app.jar 2>&1 | grep -A 3 "DataSourceAutoConfiguration"
```

See why `DataSourceAutoConfiguration` matched or didn't.

### Experiment 2: See condition evaluation via Actuator

```bash
curl http://localhost:8080/actuator/conditions | jq '.positiveMatches | keys'
curl http://localhost:8080/actuator/conditions | jq '.negativeMatches | keys'
```

### Experiment 3: Override auto-configuration

```java
@Bean
public DataSource myCustomDataSource() {
    // Define your own DataSource
    return new EmbeddedDatabaseBuilder()
        .setType(EmbeddedDatabaseType.H2).build();
}
```

Add `--debug` and check the log: `DataSourceAutoConfiguration` → `@ConditionalOnMissingBean (DataSource) did not find bean...` → it skips!

### Experiment 4: Measure startup time by phase

```java
@SpringBootApplication
public class Application {
    public static void main(String[] args) {
        System.setProperty("spring.jmx.enabled", "false"); // reduce overhead
        SpringApplication app = new SpringApplication(Application.class);
        app.addListeners(new ApplicationStartingEvent() -> {
            // Observe each phase
        });
        app.run(args);
    }
}
```

Or use `spring.startup.stepId` with Spring Boot 2.4+ startup actuator endpoint.

### Experiment 5: Create your own @ConditionalOn annotation

```java
// 1. Create condition:
public class OnFeatureFlagCondition extends SpringBootCondition {
    @Override
    public ConditionOutcome getMatchOutcome(ConditionContext ctx, AnnotatedTypeMetadata meta) {
        String flag = ctx.getEnvironment().getProperty("feature.my-flag");
        return "true".equals(flag)
            ? ConditionOutcome.match("Feature flag enabled")
            : ConditionOutcome.noMatch("Feature flag disabled");
    }
}

// 2. Create annotation:
@Conditional(OnFeatureFlagCondition.class)
public @interface ConditionalOnMyFeature { }

// 3. Use:
@Bean
@ConditionalOnMyFeature
public FeatureService featureService() { return new FeatureServiceImpl(); }
```

---

## 10.17 — Mental Model

```
Spring Boot Startup:
  SpringApplication.run()
      → Determine web type (SERVLET / REACTIVE / NONE)
      → Load environment + properties
      → Print banner
      → Create ApplicationContext
      → Load BeanDefinitions:
            @ComponentScan → your beans
            @EnableAutoConfiguration → auto-config beans
                (each filtered by @Conditional)
      → refresh() → instantiate all singletons
                  → start embedded Tomcat
      → ApplicationRunner / CommandLineRunner
      → ApplicationReadyEvent

Auto-configuration:
  Reads 150+ config class names from META-INF/spring/*.imports
  For each: evaluates @Conditional → skips or applies
  Key pattern: @ConditionalOnMissingBean → "create default, yield to user override"

Annotations decision tree:
  Bean in Spring container?       → @Component / @Service / @Repository / @Bean
  REST endpoint?                  → @RestController + @GetMapping etc.
  Database entity?                → @Entity + @Id + @GeneratedValue
  Properties group?               → @ConfigurationProperties
  Single property?                → @Value
  Environment-specific bean?      → @Profile
  Feature toggle bean?            → @ConditionalOnProperty
  Run code at startup?            → ApplicationRunner
  Schedule recurring task?        → @Scheduled
  Transaction?                    → @Transactional
  Cache result?                   → @Cacheable
  Run async?                      → @Async
  Validate input?                 → @Valid + constraint annotations
```

---

## 10.18 — Important Rules

1. **Always put `@SpringBootApplication` main class in the root package.** `@ComponentScan` uses it as the base.
2. **`@ConditionalOnMissingBean` is the auto-config extension point.** Define your own bean to override any Spring Boot default.
3. **Use `@ConfigurationProperties` for groups of related properties**, `@Value` for single values.
4. **Profiles are for environments. `@ConditionalOnProperty` is for feature flags.** Don't conflate them.
5. **`--debug` flag prints the conditions evaluation report.** Use it to diagnose auto-configuration problems.
6. **`@MockBean` replaces real beans in the Spring test context.** Creates a Mockito mock AND registers it as a Spring bean.
7. **Use test slices (`@WebMvcTest`, `@DataJpaTest`) for focused tests.** Full `@SpringBootTest` is slow.
8. **`ApplicationRunner` and `CommandLineRunner` run after the context is ready.** Use for initialization, cache warm-up.
9. **Configure `server.shutdown=graceful`** in production — allows in-flight requests to complete.
10. **`@Scheduled` default thread pool has only 1 thread.** If tasks overlap or hang, all other scheduled tasks wait. Configure `spring.task.scheduling.pool.size`.
11. **`@Async` default executor is `SimpleAsyncTaskExecutor`** — creates new thread per task. Always configure `ThreadPoolTaskExecutor`.
12. **Auto-configuration classes are loaded lazily** — they're evaluated at startup but only create beans when conditions match.

---

## 10.19 — Failure Modes

| Failure | Root Cause | Diagnosis | Fix |
|---------|------------|-----------|-----|
| `BeanDefinitionOverrideException` | Two beans with same name | Read exception, identify duplicates | Rename one or set `spring.main.allow-bean-definition-overriding=true` |
| Auto-config not applying | `@ConditionalOnMissingBean` already satisfied | `--debug` or `/actuator/conditions` | Remove competing bean or exclude auto-config |
| Properties not injected | Property key typo, wrong prefix | `/actuator/env` to see resolved props | Fix key, add `@ConfigurationPropertiesScan` |
| `@Value` returns `${key}` literal | PropertySource not loaded | Check `@PropertySource` / `application.properties` location | Verify classpath, check config file loaded |
| Circular dependency | Constructor injection cycle | `BeanCurrentlyInCreationException` message | Refactor; extract shared service |
| App starts but does nothing | `CommandLineRunner` not `@Component` | No error — check bean registration | Add `@Component` |
| Startup OOM | Too many beans, eager load | Heap dump at startup | Increase `-Xmx`; use `@Lazy` |
| Scheduled task never runs | `@EnableScheduling` missing | No error | Add `@EnableScheduling` |
| Async method runs synchronously | `@EnableAsync` missing | No error | Add `@EnableAsync` |
| Cache not working | `@EnableCaching` missing | No error | Add `@EnableCaching` |

---

## 10.20 — Interview Questions

1. **What is Spring Boot? What does it add on top of Spring Framework?**
2. **Walk me through what happens when `SpringApplication.run()` is called.**
3. **What is auto-configuration? How does it know what beans to create?**
4. **Where does Spring Boot read auto-configuration class names from?**
5. **What is `@ConditionalOnMissingBean`? Why is it the key to overriding auto-config?**
6. **What is the difference between `@ConditionalOnClass` and `@ConditionalOnBean`?**
7. **What is a Spring Boot starter? What does `spring-boot-starter-web` include?**
8. **How does Spring Boot start Tomcat? Is it a separate process?**
9. **What is the difference between `@ConfigurationProperties` and `@Value`?**
10. **What is relaxed binding? Give three examples.**
11. **What is the property resolution order in Spring Boot?**
12. **What is the difference between `@Profile` and `@ConditionalOnProperty`?**
13. **What is Spring Boot Actuator? Name 6 key endpoints and what they return.**
14. **How would you change the log level of a class at runtime without restart?**
15. **What is `/actuator/conditions`? When would you use it?**
16. **What is the difference between `ApplicationRunner` and `CommandLineRunner`?**
17. **What is `@SpringBootApplication` made of?**
18. **What is `proxyBeanMethods = false` on `@Configuration`? When would you use it?**
19. **What is `@WebMvcTest`? What does it load and what does it mock?**
20. **What is `@MockBean`? How is it different from `@Mock` (plain Mockito)?**
21. **What is graceful shutdown? How do you enable it in Spring Boot?**
22. **What is `@TransactionalEventListener`? When does it fire?**
23. **Why does `@Scheduled` stop working if one task hangs?**
24. **What does `@EnableAutoConfiguration(exclude = ...)` do?**
25. **How do you write your own Spring Boot starter?**

---

## 10.21 — Trade-offs

| Choice | Benefit | Cost |
|--------|---------|------|
| Auto-configuration | Zero boilerplate | Magic — must know @Conditional to debug |
| Custom starter | Reusable across projects | More complexity, versioning |
| Embedded Tomcat | Single JAR, simple deployment | Can't share Tomcat config across apps |
| `@ConfigurationProperties` | Type-safe, validated, IDE support | More files than `@Value` |
| Profiles for config | Simple, explicit | Doesn't compose well for many environments |
| `--debug` flag | See all condition decisions | Very verbose output |
| `@WebMvcTest` slice | Fast, focused | Doesn't test service/repo integration |
| `@SpringBootTest` | Full integration | Slow startup per test class |
| `server.shutdown=graceful` | Zero request loss on redeploy | Slightly slower deploys |

---

## What's Next

You now understand:
- Every phase of `SpringApplication.run()` from OS process to first HTTP response
- How auto-configuration works — reading class names, evaluating 10+ `@Conditional` annotations
- Every annotation in the Spring Boot ecosystem with precise use cases
- How embedded Tomcat starts inside the JAR
- `@ConfigurationProperties`, property binding, profiles
- Actuator and production observability
- When to use each test annotation

**Chapter 11** — Persistence + Transactions: JDBC, HikariCP connection pool internals, JPA and Hibernate from first principles, the persistence context, N+1 problem and all fixes, transaction propagation in depth, optimistic vs pessimistic locking, Spring Data JPA, and database connection pool exhaustion as a production failure mode.

---

*Experiments to complete before moving on:*
- [ ] Run `java --debug -jar app.jar` — read the conditions evaluation report
- [ ] Hit `/actuator/conditions` — categorize which auto-configs matched vs not
- [ ] Define your own `DataSource` bean — verify `DataSourceAutoConfiguration` is skipped
- [ ] Create a `@ConditionalOnProperty` feature flag bean — toggle it with a property
- [ ] Change a log level at runtime via `POST /actuator/loggers/com.example`
