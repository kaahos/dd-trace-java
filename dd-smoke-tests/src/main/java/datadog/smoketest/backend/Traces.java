package datadog.smoketest.backend;

import static java.util.function.UnaryOperator.identity;

import datadog.smoketest.trace.SmokeTraceAssertions;
import datadog.smoketest.trace.TraceMatcher;
import datadog.trace.test.agent.decoder.DecodedTrace;
import datadog.trace.test.util.PollingConditions;
import java.util.List;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Query facade over the traces a {@link AgentBackend} has received. It is backend-agnostic: it
 * reads a live snapshot of decoded traces, so the same assertions run against either backend.
 */
public final class Traces {
  /** Default time to wait for traces to arrive from a separately-launched app before giving up. */
  private static final double DEFAULT_TIMEOUT_SECONDS = 30;

  private final Supplier<List<DecodedTrace>> source;

  Traces(Supplier<List<DecodedTrace>> source) {
    this.source = source;
  }

  /**
   * Returns a snapshot of the traces received so far.
   *
   * @return The traces received so far.
   */
  public List<DecodedTrace> getTraces() {
    return this.source.get();
  }

  /**
   * Waits (up to the default timeout) until <em>at least</em> {@code count} traces have been
   * received. Traces arrive asynchronously from the app, so callers wait for the expected count
   * before asserting structure.
   *
   * @param count The minimum number of traces to wait for.
   * @return This facade, for chaining.
   */
  public Traces waitForTraceCount(int count) {
    return waitForTraceCount(count, DEFAULT_TIMEOUT_SECONDS);
  }

  /**
   * As {@link #waitForTraceCount(int)}, but overriding the timeout for this call.
   *
   * @param count The minimum number of traces to wait for.
   * @param timeoutSeconds How long to wait, in seconds.
   * @return This facade, for chaining.
   */
  public Traces waitForTraceCount(int count, double timeoutSeconds) {
    new PollingConditions(timeoutSeconds)
        .eventually(
            () -> {
              int actual = getTraces().size();
              if (actual < count) {
                throw new AssertionError(
                    "Expected at least " + count + " trace(s) but got " + actual);
              }
            });
    return this;
  }

  /**
   * Polls (up to the {@link #DEFAULT_TIMEOUT_SECONDS}) until the received traces satisfy the given
   * trace matchers, one {@link TraceMatcher} per expected trace (matched positionally,
   * count-exact).
   *
   * @param matchers The matchers to verify the received traces, one per expected trace.
   */
  public void waitForTraces(TraceMatcher... matchers) {
    waitForTraces(identity(), matchers);
  }

  /**
   * Polls (up to the {@link #DEFAULT_TIMEOUT_SECONDS}) until the received traces satisfy the given
   * trace matchers, one {@link TraceMatcher} per expected tracer, matched according the given
   * options as {@link SmokeTraceAssertions#UNORDERED}, {@link
   * SmokeTraceAssertions#IGNORE_ADDITIONAL_TRACES}, or {@link
   * SmokeTraceAssertions#SORT_BY_START_TIME}).
   *
   * @param options The options to configure the trace-collection matching.
   * @param matchers The matchers to verify the received traces, one per expected trace.
   */
  public void waitForTraces(
      UnaryOperator<SmokeTraceAssertions.Options> options, TraceMatcher... matchers) {
    waitForTraces(DEFAULT_TIMEOUT_SECONDS, options, matchers);
  }

  /**
   * Polls up to #timeoutSeconds until the received traces satisfy the given trace matchers, one
   * {@link TraceMatcher} per expected tracer, matched according the given options as {@link
   * SmokeTraceAssertions#UNORDERED}, {@link SmokeTraceAssertions#IGNORE_ADDITIONAL_TRACES}, or
   * {@link SmokeTraceAssertions#SORT_BY_START_TIME}).
   *
   * @param options The options to configure the trace-collection matching.
   * @param matchers The matchers to verify the received traces, one per expected trace.
   */
  public void waitForTraces(
      double timeoutSeconds,
      UnaryOperator<SmokeTraceAssertions.Options> options,
      TraceMatcher... matchers) {
    new PollingConditions(timeoutSeconds)
        .eventually(() -> SmokeTraceAssertions.assertTraces(getTraces(), options, matchers));
  }
}
