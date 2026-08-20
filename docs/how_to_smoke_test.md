# How to Write a Smoke Test

Smoke tests launch a **real application in its own JVM**, attached to your built `-javaagent`, and assert on what its tracer actually sends over the agent protocol.
This guide covers the JUnit 5 smoke test framework in `:dd-smoke-tests`.

## When to write a smoke test

A smoke test is the only test type that exercises the agent the way a customer runs it: a separate process, a real `premain`, real bytecode transformation at class-load time, and real payloads serialized onto the wire, with **everything loaded at once**.
An instrumentation test exercises one instrumentation on its own, so it cannot see the failures that only appear in a real application:

- **Instrumentations interacting with each other.**
  Two instrumentations advising the same class, competing for the same context, or applying in an order that only occurs when both are present.
  Each one passes its own test; together they break.
- **Instrumentations interacting across a real stack.**
  Context propagation through a framework, a client, a broker and back — the seams between integrations, which no single integration's test covers.
- **Products interacting.**
  Tracing, AppSec, IAST, profiling and telemetry all active in the same JVM, competing for the same classes and the same start-up budget.

A smoke test is also how you verify what an instrumentation *does* to a running application, as opposed to what spans it emits: that the app still starts, still behaves correctly, and is not degraded or broken by being instrumented.

| Question                                                                                                              | Use                                                                                     |
|-----------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------|
| Do the instrumentation hooks fire, and does the resulting trace look right?                                           | An **instrumentation test** — see [How to Test With JUnit](./how_to_test_with_junit.md) |
| Does the instrumentation *behave* correctly in a real application, alongside every other instrumentation and product? | A **smoke test**                                                                        |
| Does the agent behave correctly *as an agent* (start-up, config, remote config, telemetry)?                           | A **smoke test**                                                                        |
| Does behaviour match across all Datadog tracer libraries?                                                             | A [**system test**](https://github.com/DataDog/system-tests)                            |

> [!TIP]
> The two are complements, not alternatives.
> Use an instrumentation test to pin the hooks and the trace shape; it is fast and precise.
> Use a smoke test to prove the instrumentation actually works in an application, where every other instrumentation is loaded too.

## Your first smoke test

A complete smoke test for a small web application serving two endpoints, with one test method per endpoint:

```java
package datadog.smoketest;

import static datadog.smoketest.backend.AgentBackend.testAgent;
import static datadog.smoketest.trace.SpanMatcher.span;
import static datadog.smoketest.trace.TraceMatcher.trace;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class MyServerSmokeTest {
  private static final String APPLICATION_JAR =
      System.getProperty("datadog.smoketest.shadowJar.path");

  @RegisterExtension
  static final SmokeServerApp app =
      SmokeServerApp.named("my-server")
          .jar(APPLICATION_JAR)
          .args("--server.port=${app.httpPort}")
          .backend(testAgent())
          .build();

  @Test
  void tracesASuccessfulRequest() {
    assertEquals(200, app.get("/success"));

    app.traces()
        .waitForTraces(
            trace(
                span()
                    .root()
                    .operationName("servlet.request")
                    .resourceName("GET /success")
                    .type("web")
                    .error(false)
                    .tag("http.status_code", "200"),
                span()
                    .operationName("spring.handler")
                    .resourceName("MyController.success")
                    .childOfPrevious()));
  }

  @Test
  void tracesAFailingRequest() {
    assertEquals(500, app.get("/failure"));

    app.traces()
        .waitForTraces(
            trace(
                span()
                    .root()
                    .operationName("servlet.request")
                    .resourceName("GET /failure")
                    .error(true)
                    .tag("http.status_code", "500"),
                span()
                    .operationName("spring.handler")
                    .resourceName("MyController.failure")
                    .childOfPrevious()));
  }
}
```

Declaring the smoke app as a `static @RegisterExtension` field is what wires it into JUnit: the framework launches the app (and its backend) before the class, resets state between each test methods, and tears everything down afterward.

Two things that example relies on, and that you get for free:

- **The port is allocated for you.**
  `SmokeServerApp` picks a free port and substitutes it into `${app.httpPort}` at launch, so parallel modules never collide.
  `app.get(path)` and `app.url()` both target it.
- **Each method sees only its own traces.**
  The backend is reset before every test method, which is why each test can assert a single trace without filtering out the other endpoint's.

Three system properties matter, and you only supply the last one:

| Property                                 | Set by                                              | Meaning                                                 |
|------------------------------------------|-----------------------------------------------------|---------------------------------------------------------|
| `datadog.smoketest.agent.shadowJar.path` | `dd-smoke-tests/build.gradle` (`subprojects` block) | The agent jar attached as `-javaagent`                  |
| `datadog.smoketest.builddir`             | `dd-smoke-tests/build.gradle` (`subprojects` block) | Module build dir; app logs land in `<builddir>/reports` |
| `datadog.smoketest.shadowJar.path`       | **your module's** `build.gradle`                    | The application fixture to launch                       |

Run it with:

```shell
./gradlew :dd-smoke-tests:my-module:test
```

## Choosing an app type

There are two app types, and the choice follows from how the application's lifetime relates to your test methods:

- A **server** starts and stays up.
  The test drives it: each method sends it work and asserts on what came back.
  The app outlives every method, and the test decides when anything happens.
- A **batch or CLI app** does its work and exits.
  Its own arguments drive it, not the test.
  By the  time the first method runs it may already have emitted everything it will ever emit.

That difference dictates three things the framework has to get right: when the app is ready, whether state can be reset between methods, and how you assert the run finished correctly.
Each type answers them differently.

### `SmokeServerApp`

For a long-running server.
It gives you:

- **A readiness gate.**
  Nothing runs until the app's port is open, so the first test method never races start-up.
- **A port, allocated for you.**
  The app binds a free port that the framework picks and substitutes into `${app.httpPort}` at launch, and modules run in parallel without colliding.
  Read it back with `httpPort()`, or `url()` for the base URL.
- **A way to drive it.**
  `app.get(path)` issues a GET request and returns the status code.
  For anything else like other verbs, headers, or bodies, point your own HTTP client at `app.url()`.
- **Per-method isolation.**
  Before each test method the owned backend and the captured logs are cleared, so a method sees only the traces and output its own requests produced.
- **A liveness check.**
  The process is asserted alive before and after each method, so a crash fails the method that caused it instead of surfacing later as an unexplained timeout.

```java
@RegisterExtension
static final SmokeServerApp app =
    SmokeServerApp.named("my-server")
        .jar(APPLICATION_JAR)
        .args("--server.port=${app.httpPort}")
        .backend(testAgent())
        .build();
```

### `SmokeCliApp`

For an app that runs to completion.
It gives you:

- **No readiness gate.**
  There is no port to wait for, so the app is launched and the test body starts immediately (your first assertion is what waits).
- **An exit assertion.**
  `assertCompletesWithValue(timeout, unit, exitCode)` waits for the process to terminate and checks its exit code.
  Pass a non-zero expected value for apps that are *supposed* to fail, such as a tool the agent deliberately aborts.
- **Accumulated traces.**
  The backend is *not* reset between methods.
- A batch app often emits everything during start-up, before the first method runs, and a per-method reset would throw those traces away (they accumulate for the whole class).
- **No per-method liveness check.**
  The process exiting is the expected outcome here, not a failure.

```java
@RegisterExtension
static final SmokeCliApp app =
    SmokeCliApp.named("my-batch")
        .jar(APPLICATION_JAR)
        .backend(testAgent())
        .build();

@Test
void runsToCompletion() {
  app.traces().waitForTraces(trace(span().root().operationName("Application.main")));
  app.assertCompletesWithValue(30, SECONDS, 0);
}
```

## Configuring the launched app

| Group            | Methods                                                                                   |
|------------------|-------------------------------------------------------------------------------------------|
| What to run      | `jar(path)`, `mainClass(fqcn)`, `classpath(cp)`, `args(…)`, `placeholder(name, supplier)` |
| JVM              | `jvmArgs(…)`, `startupTimeoutSeconds(n)`, `debugLogs()`, `skipMemoryTuning()`             |
| Environment      | `env(k, v)`, `workingDirectory(dir)`                                                      |
| Agent            | `javaAgent(path)`, `noAgent()`                                                            |
| Automatic checks | `skipErrorLogCheck()`, `allowedErrorLogs(…)`, `errorLogFilter(p)`, `skipTelemetryCheck()` |

Either `jar(…)` or `mainClass(…)` is required, as is `backend(…)` (see [Choosing a backend](#choosing-a-backend)); `build()` fails fast otherwise.

### Placeholders

`placeholder(name, supplier)` defers a value to **launch** time rather than builder time.
Use it for anything that does not exist while static fields initialize:

```java
.placeholder("rabbit.port", () -> String.valueOf(RABBIT_MQ_CONTAINER.getMappedPort(5672)))
.args("--spring.rabbitmq.port=${rabbit.port}")
```

Occurrences of `${name}` are substituted in both `args(…)` and `jvmArgs(…)`.

### Extension ordering

Two different orderings are at play, and confusing them is the most common way to get a `NullPointerException` or a wrong port in a smoke test:

- **Static field initialisation** is plain Java: initialisers run in source order, when the class loads.
  Everything a builder reads while it is being constructed must already exist at that point.
- **Extension callback order** (whose `beforeAll` runs first) is deterministic but deliberately unspecified by JUnit.
  Annotate the fields with `@Order` when it matters, for example to start the shared backend before the apps that report to it.

> [!WARNING]
> `@Testcontainers` starts `@Container` fields from *its own* `beforeAll`, which runs long after static initialisation.
> A mapped container port therefore does **not** exist while your builder is running, no matter how the fields are ordered.
> That is what `placeholder(…)` is for: it defers the value to launch time.

```java
@Container
private static final RabbitMQContainer RABBIT_MQ_CONTAINER = new RabbitMQContainer(/* … */);

@Order(1)
@RegisterExtension
static final TestAgentBackend agent = AgentBackend.testAgentBuilder().retainAcrossTests().build();

@Order(2)
@RegisterExtension
static final SmokeServerApp sender = /* … */;
```

## Choosing a backend

The backend is the agent stand-in the app reports to.
It exposes three capture surfaces: `traces()`, `telemetry()`, `remoteConfig()`, and the same test body works against either of the two implementations.

There are two implementations, and the choice comes down to who validates what the tracer sent:
  
### `testAgent()`

The tracer talks to a **real** agent, the [dd-apm-test-agent](https://github.com/DataDog/dd-apm-test-agent), so the payload has to be one a real agent accepts.
The agent parses the msgpack itself and rejects what it cannot read, and it runs the trace-invariant checks (`ENABLED_CHECKS`) over everything it receives.
This is the default, and **what every committed test should use**.

`testAgent()` resolves the environment automatically, by leveraging the CI agent instance when running on GitLab.
Because the shared CI agent serves every job, traces are scoped by an `X-Datadog-Test-Session-Token`.

### `mockAgent()`

An in-process HTTP test server (no Docker environement required) that should be **limited to local prototyping**.
It decodes the payload using our own `Decoder` implementation, has no trace-invariant chenks, and any unimplemented endpoint will silently succeed.
You should limit its usage to local prototyping only, then switch to `testAgent()` before the test lands.

### Backend builder

Use `AgentBackend.testAgentBuilder()` when the test agent defaults don't fit:

| Method                            | Purpose                                                                                   |
|-----------------------------------|-------------------------------------------------------------------------------------------|
| `image(String)`                   | Pin a container image (voids `external`)                                                  |
| `external(String host, int port)` | Talk to an already-running agent (voids `image`)                                          |
| `enabledChecks(String…)`          | Replace the default trace-invariant checks                                                |
| `retainAcrossTests()`             | Do **not** clear between test methods — required when assertions cover app-startup traces |
| `sessionToken(String)`            | Pin the session token instead of generating one                                           |

### Owned vs shared backends

Pass a backend to a single app with `.backend(…)` and that app owns it.
The app starts it, resets it between methods, and closes it.
Register the backend as its own `@RegisterExtension` and it becomes **shared**.
It drives its own lifecycle and several apps can report to it, which is how you capture one distributed trace spanning two JVMs.

## Asserting traces

`app.traces()` (or `backend.traces()`) returns the query facade:

| Method | Purpose |
|---|---|
| `waitForTraceCount(n)` / `(n, timeoutSeconds)` | Block until *at least* `n` traces arrived |
| `waitForTraces(matchers…)` | Poll until the received traces match, one matcher per expected trace |
| `waitForTraces(options, matchers…)` / `(timeoutSeconds, options, matchers…)` | Same, with matching options and/or a custom timeout |
| `getTraces()` | Snapshot of what has arrived, for ad-hoc assertions |

```java
app.traces()
    .waitForTraces(
        trace(
            span().root().operationName("servlet.request").resourceName("GET /greeting"),
            span().operationName("spring.handler").childOfPrevious()));
```

### Span matchers

Build spans with `span()`, then chain any of:

| Method                                                       | Matches                                                |
|--------------------------------------------------------------|--------------------------------------------------------|
| `service(String)`                                            | Service name                                           |
| `operationName(String \| Pattern)`                           | Operation name                                         |
| `resourceName(String \| Pattern \| Predicate<CharSequence>)` | Resource name                                          |
| `type(String)`                                               | Span type (e.g. `web`)                                 |
| `error(boolean)`                                             | Error flag                                             |
| `root()`                                                     | Span has no parent                                     |
| `childOf(long spanId)`                                       | Parent by span id                                      |
| `childOfIndex(int)`                                          | Parent by position in the same trace                   |
| `childOfPrevious()`                                          | Parent is the preceding matcher — chains a linear tree |
| `tag(name, String \| Matcher<String>)`                       | A `meta` tag                                           |
| `metric(name, Matcher<Number>)`                              | A `metrics` entry                                      |
| `metaStruct(name, Matcher<?>)`                               | A meta-struct entry                                    |

### Matching options

Spans within a trace, and traces within the collection, are matched **positionally and count-exact** by default.
Relax that with options:

| Option                                          | Effect                                       |
|-------------------------------------------------|----------------------------------------------|
| `SmokeTraceAssertions.UNORDERED`                | Each matcher matches any distinct trace      |
| `SmokeTraceAssertions.IGNORE_ADDITIONAL_TRACES` | Extra received traces are tolerated          |
| `SmokeTraceAssertions.SORT_BY_START_TIME`       | Sort traces by start time first              |
| `TraceMatcher.SORT_BY_START_TIME`               | Sort a trace's spans by start time           |
| `TraceMatcher.SORT_BY_ANCESTRY`                 | Sort a trace's spans parents-before-children |

Options compose, and per-trace options go on `trace(…)`:

```java
app.traces()
    .waitForTraces(
        options -> options.unorder().ignoreAdditionalTraces(),
        trace(SORT_BY_ANCESTRY, span().root().operationName("servlet.request"), /* … */));
```

> [!TIP]
> Prefer `SORT_BY_ANCESTRY` over `SORT_BY_START_TIME` for a deep parent → child chain: spans that start within the same tick race, which makes start-time order unstable across runs.

> [!IMPORTANT]
> These matchers are `datadog.smoketest.trace.*`.
> Instrumentation tests use a *different* API with the same class names, `datadog.trace.agent.test.assertions.*` as the smoke variant matches the decoded wire payload (`DecodedSpan`), not in-process spans.
> Check your imports.

## Asserting telemetry

`app.backend().telemetry()` (or `backend.telemetry()`) returns the query facade:

| Method                                                   | Purpose                                                                      |
|----------------------------------------------------------|------------------------------------------------------------------------------|
| `getMessages()`                                          | Raw messages, one per intake request                                         |
| `getFlatMessages()`                                      | Individual events, expanding each `message-batch` into its `payload` entries |
| `waitForCount(n)` / `(n, timeoutSeconds)`                | Block until `n` raw messages arrived                                         |
| `waitForFlat(predicate)` / `(predicate, timeoutSeconds)` | Block until a flattened event matches                                        |

Use `getFlatMessages()`/`waitForFlat(…)` for almost everything: the tracer batches events, so an `app-started` you are looking for usually arrives nested inside a `message-batch`.

One telemetry assertion runs at the first `afterEach` without you writing it; `assertTelemetryReceived()` checks that at least one message reached the backend.
It deliberately asserts only that *telemetry is flowing*, not that a specific event arrived.
Turn it off with `skipTelemetryCheck()` on the app builder, for apps that run with telemetry disabled.

## Asserting remote config

`app.backend().remoteConfig()` (or `backend.remoteConfig()`) returns the query facade:

| Method                                                      | Purpose                                                 |
|-------------------------------------------------------------|---------------------------------------------------------|
| `setConfig(path, config)`                                   | Serve a config on the tracer's next `/v0.7/config` poll |
| `requests()`                                                | Poll requests captured so far                           |
| `waitForRequest(predicate)` / `(predicate, timeoutSeconds)` | Block until a poll matches, and return it               |
| `RemoteConfig.products(request)` (static)                   | Products a poll subscribes to                           |
| `RemoteConfig.capabilities(request)` (static)               | Capability bitmask a poll advertises                    |


## Asserting application logs

| Method                    | Purpose                                                                                |
|---------------------------|----------------------------------------------------------------------------------------|
| `awaitLogLine(predicate)` | Block until a captured stdout/stderr line matches; returns `false` on timeout          |
| `assertNoErrorLogs()`     | Assert the captured log holds no error line; auto-invoked at teardown unless opted out |

`awaitLogLine` returns `false` on timeout rather than throwing, so wrap it in an assertion:

```java
assertTrue(
    app.awaitLogLine(line -> line.contains("REQUEST GET /ping")),
    "app logged the request");
```

Captured lines are cleared before each test method (`SmokeServerApp`), so a predicate only sees output the current test produced.

`assertNoErrorLogs()` runs at `afterAll`, without you writing it, over the whole log captured to check for error message since launch.
Call it explicitly to fail earlier, at the point in the test where the log should already be clean.

There are three ways to keep an expected error message from failing the build:

| Option                      | Use for                                                           |
|-----------------------------|-------------------------------------------------------------------|
| `allowedErrorLogs("…")`     | One test's known-noisy lines, matched by substring                |
| `errorLogFilter(predicate)` | Full control over what counts as an error; replaces the allowlist |
| `skipErrorLogCheck()`       | Tests that are *about* error cases                                |

Repository-wide known-flaky message  are excluded centrally in [`KnownLogExclusion`](../dd-smoke-tests/src/main/java/datadog/smoketest/KnownLogExclusion.java).

> [!IMPORTANT]
> Add to `KnownLogExclusion` only for issues affecting every suite; use `allowedErrorLogs(…)` for one test.

## Adding a new smoke-test module

1. Register it in `settings.gradle.kts` (the `:dd-smoke-tests:*` list).
2. Create `dd-smoke-tests/<name>/build.gradle` with the `application` and `com.gradleup.shadow` plugins, `testImplementation project(':dd-smoke-tests')`, and a `Test` task that publishes the app fixture:

   ```groovy tasks.withType(Test).configureEach {
     dependsOn 'shadowJar'
     def shadowJarTask = tasks.named('shadowJar', ShadowJar)
     jvmArgumentProviders.add(new CommandLineArgumentProvider() {
         @Override
         Iterable<String> asArguments() {
           return shadowJarTask.map { ["-Ddatadog.smoketest.shadowJar.path=${it.archiveFile.get()}"] }.get()
         }
       })
   } ```

3. Write the application fixture under `src/main/java`, and the test under `src/test/java`.
4. Refresh the module's `gradle.lockfile`.

The parent `dd-smoke-tests/build.gradle` already gives every subproject the agent jar, the build directory, and the `:dd-smoke-tests` framework — do not re-declare those.

## Running and debugging

```shell
./gradlew :dd-smoke-tests:<name>:test                        # the module
./gradlew :dd-smoke-tests:<name>:test --tests 'MyAppSmokeTest'  # one class
./gradlew :dd-smoke-tests:<name>:test -PtestJvm=11           # on another JVM
```

The launched app's stdout and stderr are written to `<name>/build/reports/smoke-app.<name>.<UTC-timestamp>.log`.
Add `.debugLogs()` to the builder to run the app with `debug` tracer and application log levels.
