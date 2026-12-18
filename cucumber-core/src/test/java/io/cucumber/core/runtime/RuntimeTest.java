package io.cucumber.core.runtime;

import io.cucumber.core.backend.Backend;
import io.cucumber.core.backend.CucumberBackendException;
import io.cucumber.core.backend.Glue;
import io.cucumber.core.backend.HookDefinition;
import io.cucumber.core.backend.ParameterInfo;
import io.cucumber.core.backend.ParameterTypeDefinition;
import io.cucumber.core.backend.ScenarioScoped;
import io.cucumber.core.backend.StaticHookDefinition;
import io.cucumber.core.backend.StubHookDefinition;
import io.cucumber.core.backend.StubPendingException;
import io.cucumber.core.backend.StubStepDefinition;
import io.cucumber.core.backend.TestCaseState;
import io.cucumber.core.backend.discovery.GlueDiscoveryRequest;
import io.cucumber.core.exception.CompositeCucumberException;
import io.cucumber.core.feature.TestFeatureParser;
import io.cucumber.core.gherkin.Feature;
import io.cucumber.core.gherkin.FeatureParserException;
import io.cucumber.core.options.RuntimeOptionsBuilder;
import io.cucumber.core.runner.StepDurationTimeService;
import io.cucumber.core.runner.TestBackendSupplier;
import io.cucumber.cucumberexpressions.ParameterType;
import io.cucumber.cucumberexpressions.Transformer;
import io.cucumber.messages.types.Envelope;
import io.cucumber.messages.types.Meta;
import io.cucumber.plugin.ConcurrentEventListener;
import io.cucumber.plugin.EventListener;
import io.cucumber.plugin.Plugin;
import io.cucumber.plugin.event.EventPublisher;
import io.cucumber.plugin.event.StepDefinedEvent;
import io.cucumber.plugin.event.StepDefinition;
import io.cucumber.plugin.event.TestCaseFinished;
import io.cucumber.plugin.event.TestCaseStarted;
import io.cucumber.plugin.event.TestRunFinished;
import io.cucumber.plugin.event.TestRunStarted;
import io.cucumber.plugin.event.TestStepFinished;
import io.cucumber.plugin.event.TestStepStarted;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.opentest4j.AssertionFailedError;
import org.opentest4j.TestAbortedException;

import java.lang.reflect.InvocationTargetException;
import java.time.Clock;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.function.Function;

import static java.time.Duration.ZERO;
import static java.time.Instant.EPOCH;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static java.util.concurrent.TimeUnit.HOURS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.arrayWithSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.core.Is.is;
import static org.hamcrest.core.IsEqual.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RuntimeTest {

    @Test
    void with_passed_scenarios() {
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given first step
                        When second step
                        Then third step
                    """);
        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier(
                    new StubStepDefinition("first step"),
                    new StubStepDefinition("second step"),
                    new StubStepDefinition("third step")))
                .build();
        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x0)));
    }

    @Test
    void with_undefined_scenarios() {
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given undefined step
                    """);
        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier())
                .build();
        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x1)));
    }

    @Test
    void with_pending_scenarios() {
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given a pending step
                    """);
        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier(
                    new StubStepDefinition("a pending step", new StubPendingException())))
                .build();
        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x1)));
    }

    @Test
    void with_skipped_scenarios() {
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given a skipped step
                    """);
        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier(
                    new StubStepDefinition("a skipped step", new TestAbortedException())))
                .build();
        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x0)));
    }

    @Test
    void with_failed_scenarios() {
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given a failed step
                    """);
        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier(
                    new StubStepDefinition("a failed step", new AssertionFailedError())))
                .build();
        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x1)));
    }

    @Test
    void publishes_step_events_for_steps_skipped_after_a_failure() {
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given a failing step
                        Then a skipped step
                    """);
        var events = new ArrayList<String>();
        ConcurrentEventListener listener = publisher -> {
            publisher.registerHandlerFor(TestStepStarted.class, event -> events.add("started"));
            publisher.registerHandlerFor(TestStepFinished.class,
                event -> events.add("finished " + event.getResult().getStatus()));
        };
        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier(
                    new StubStepDefinition("a failing step", new AssertionFailedError()),
                    new StubStepDefinition("a skipped step")))
                .withAdditionalPlugins(listener)
                .build();
        runtime.run();

        assertThat(events, is(asList("started", "finished FAILED", "started", "finished SKIPPED")));
    }

    @Test
    void with_ambiguous_scenarios() {
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given an ambiguous step
                    """);
        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier(
                    new StubStepDefinition("an (.*) step"),
                    new StubStepDefinition("an ambiguous (.*)")))
                .build();
        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x1)));
    }

    @Test
    void with_parse_error() {
        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(() -> {
                    throw new FeatureParserException("oops");
                })
                .build();

        assertThrows(FeatureParserException.class, runtime::run);
    }

    @Test
    void should_pass_if_no_features_are_found() {
        Runtime runtime = Runtime.builder()
                .build();

        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x0)));
    }

    @Test
    void should_fail_if_no_features_are_found_with_fail_if_no_tests() {
        Runtime runtime = Runtime.builder()
                .withRuntimeOptions(new RuntimeOptionsBuilder().setFailIfNoTests(true).build())
                .build();

        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x2)));
    }

    @Test
    void should_pass_if_scenarios_are_run_with_fail_if_no_tests() {
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given first step
                    """);

        Runtime runtime = Runtime.builder()
                .withRuntimeOptions(new RuntimeOptionsBuilder().setFailIfNoTests(true).build())
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier(new StubStepDefinition("first step")))
                .build();

        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x0)));
    }

    @Test
    void should_make_scenario_name_available_to_hooks() {
        final Feature feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given first step
                        When second step
                        Then third step
                    """);
        final HookDefinition beforeHook = mock(HookDefinition.class);
        when(beforeHook.getLocation()).thenReturn("");
        when(beforeHook.getTagExpression()).thenReturn("");

        FeatureSupplier featureSupplier = new StubFeatureSupplier(feature);

        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(featureSupplier)
                .withBackendSupplier(new StubBackendSupplier(
                    singletonList(beforeHook),
                    asList(
                        new StubStepDefinition("first step"),
                        new StubStepDefinition("second step"),
                        new StubStepDefinition("third step")),
                    emptyList()))
                .build();
        runtime.run();

        ArgumentCaptor<TestCaseState> capturedScenario = ArgumentCaptor.forClass(TestCaseState.class);
        verify(beforeHook).execute(capturedScenario.capture());
        assertThat(capturedScenario.getValue().getName(), is(equalTo("scenario name")));
    }

    @Test
    void should_call_formatter_for_two_scenarios_with_background() {
        Feature feature = TestFeatureParser.parse("path/test.feature", """
                Feature: feature name
                  Background: background
                    Given first step
                  Scenario: scenario_1 name
                    When second step
                    Then third step
                  Scenario: scenario_2 name
                    Then second step
                """);

        FormatterSpy formatterSpy = new FormatterSpy();
        Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withAdditionalPlugins(formatterSpy)
                .withBackendSupplier(new StubBackendSupplier(
                    new StubStepDefinition("first step"),
                    new StubStepDefinition("second step"),
                    new StubStepDefinition("third step")))
                .build()
                .run();

        assertThat(formatterSpy.toString(),
            is(equalTo("""
                    TestRun started
                      TestCase started
                        TestStep started
                        TestStep finished
                        TestStep started
                        TestStep finished
                        TestStep started
                        TestStep finished
                      TestCase finished
                      TestCase started
                        TestStep started
                        TestStep finished
                        TestStep started
                        TestStep finished
                      TestCase finished
                    TestRun finished
                    """)));
    }

    @Test
    void should_call_formatter_for_scenario_outline_with_two_examples_table_and_background() {
        Feature feature = TestFeatureParser.parse("path/test.feature", """
                Feature: feature name
                  Background: background
                    Given first step
                  Scenario Outline: scenario outline name
                    When <x> step
                    Then <y> step
                    Examples: examples 1 name
                      |   x    |   y   |
                      | second | third |
                      | second | third |
                    Examples: examples 2 name
                      |   x    |   y   |
                      | second | third |
                """);

        FormatterSpy formatterSpy = new FormatterSpy();
        Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withAdditionalPlugins(formatterSpy)
                .withEventBus(new TimeServiceEventBus(Clock.fixed(EPOCH, ZoneId.of("UTC")), UUID::randomUUID))
                .withBackendSupplier(new StubBackendSupplier(
                    new StubStepDefinition("first step"),
                    new StubStepDefinition("second step"),
                    new StubStepDefinition("third step")))
                .build()
                .run();

        assertThat(formatterSpy.toString(),
            is(equalTo("""
                    TestRun started
                      TestCase started
                        TestStep started
                        TestStep finished
                        TestStep started
                        TestStep finished
                        TestStep started
                        TestStep finished
                      TestCase finished
                      TestCase started
                        TestStep started
                        TestStep finished
                        TestStep started
                        TestStep finished
                        TestStep started
                        TestStep finished
                      TestCase finished
                      TestCase started
                        TestStep started
                        TestStep finished
                        TestStep started
                        TestStep finished
                        TestStep started
                        TestStep finished
                      TestCase finished
                    TestRun finished
                    """)));
    }

    @Test
    void should_call_formatter_with_correct_sequence_of_events_when_running_in_parallel() {
        Feature feature1 = TestFeatureParser.parse("path/test.feature", """
                Feature: feature name 1
                  Scenario: scenario_1 name
                    Given first step
                  Scenario: scenario_2 name
                    Given first step
                """);

        Feature feature2 = TestFeatureParser.parse("path/test2.feature", """
                Feature: feature name 2
                  Scenario: scenario_2 name
                    Given first step
                """);

        Feature feature3 = TestFeatureParser.parse("path/test3.feature", """
                Feature: feature name 3
                  Scenario: scenario_3 name
                    Given first step
                """);

        FormatterSpy formatterSpy = new FormatterSpy();
        Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature1, feature2, feature3))
                .withAdditionalPlugins(formatterSpy)
                .withBackendSupplier(new StubBackendSupplier(
                    new StubStepDefinition("first step")))
                .withRuntimeOptions(new RuntimeOptionsBuilder().setThreads(3).build())
                .build()
                .run();

        String formatterOutput = formatterSpy.toString();

        assertThat(formatterOutput,
            is(equalTo("""
                    TestRun started
                      TestCase started
                        TestStep started
                        TestStep finished
                      TestCase finished
                      TestCase started
                        TestStep started
                        TestStep finished
                      TestCase finished
                      TestCase started
                        TestStep started
                        TestStep finished
                      TestCase finished
                      TestCase started
                        TestStep started
                        TestStep finished
                      TestCase finished
                    TestRun finished
                    """)));
    }

    @Test
    void should_fail_on_event_listener_exception_when_running_in_parallel() {
        Feature feature1 = TestFeatureParser.parse("path/test.feature", """
                Feature: feature name 1
                  Scenario: scenario_1 name
                    Given first step
                  Scenario: scenario_2 name
                    Given first step
                """);

        Feature feature2 = TestFeatureParser.parse("path/test2.feature", """
                Feature: feature name 2
                  Scenario: scenario_2 name
                    Given first step
                """);

        var expectedException = new RuntimeException("This exception is expected");
        var brokenEventListener = new BrokenEventListener(expectedException, Envelope::getTestStepFinished);

        Executable testMethod = () -> Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature1, feature2))
                .withAdditionalPlugins(brokenEventListener)
                .withRuntimeOptions(new RuntimeOptionsBuilder().setThreads(2).build())
                .build()
                .run();
        CompositeCucumberException actualThrown = assertThrows(CompositeCucumberException.class, testMethod);
        assertThat(actualThrown.getMessage(),
            is(equalTo("There were 3 exceptions. The details are in the stacktrace below.")));
        assertThat(actualThrown.getSuppressed(), is(arrayWithSize(3)));
    }

    @Test
    void should_fail_on_event_listener_exception_at_failing_after_all_hook() {
        var expectedListenerException = new RuntimeException("This exception is expected");
        var expectedHookException = new RuntimeException("This exception is expected");
        var brokenEventListener = new BrokenEventListener(expectedListenerException, Envelope::getTestRunHookFinished);

        Executable testMethod = () -> Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier())
                .withBackendSupplier(new StubBackendSupplier(
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    singletonList(new MockedStaticHookDefinition(() -> {
                        throw expectedHookException;
                    }))))
                .withAdditionalPlugins(brokenEventListener)
                .build()
                .run();
        var actualThrown = assertThrows(RuntimeException.class, testMethod);
        assertThat(actualThrown, equalTo(expectedListenerException));
        assertThat(actualThrown.getSuppressed()[0], equalTo(expectedHookException));
    }

    static List<String> should_fail_on_event_listener_exception() {
        return List.of(
            "Attachment",
            // "ExternalAttachment", // Not implemented
            "GherkinDocument",
            "Hook",
            "Meta",
            "ParameterType",
            // "ParseError", // Fails the test run
            "Pickle",
            // "Suggestion", // Fails the test run
            "Source",
            "StepDefinition",
            "TestCase",
            "TestCaseFinished",
            "TestCaseStarted",
            "TestRunFinished",
            "TestRunStarted",
            "TestStepFinished",
            "TestStepStarted",
            "TestRunHookStarted",
            "TestRunHookFinished"
        // "UndefinedParameterType" // Fails the test run
        );
    }

    @ParameterizedTest
    @MethodSource
    void should_fail_on_event_listener_exception(String thrownIfPresent) {
        var expectedException = new RuntimeException("This exception is expected");
        var brokenEventListener = new BrokenEventListener(expectedException, thrownIfPresent);

        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given first step
                    """);
        var runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(() -> List.of(new MockBackendWithParameterType(),
                    new StubBackendSupplier(
                        singletonList(new MockedStaticHookDefinition()),
                        singletonList(new StubHookDefinition()),
                        emptyList(),
                        singletonList(new StubStepDefinition("first step")),
                        emptyList(),
                        singletonList(new StubHookDefinition(testCaseState -> testCaseState.log("Hello world"))),
                        singletonList(new MockedStaticHookDefinition()))))
                .withAdditionalPlugins(brokenEventListener)
                .build();

        Throwable thrown = null;
        try {
            runtime.run();
        } catch (Throwable t) {
            thrown = t;
        }

        var exitStatus = runtime.exitStatus();
        var exceptionsMatch = doExceptionsMatch(thrown, expectedException);
        assertTrue(exceptionsMatch ^ exitStatus != 0,
            "Must either throw (%s) or have a failed exit status (%s)".formatted(thrown, exitStatus));
    }

    private static boolean doExceptionsMatch(@Nullable Throwable actual, RuntimeException expected) {
        var exceptionsMatch = false;
        if (actual instanceof CompositeCucumberException composite) {
            Throwable[] suppressed = composite.getSuppressed();
            for (Throwable throwable : suppressed) {
                exceptionsMatch = expected.equals(throwable);
                if (!exceptionsMatch) {
                    break;
                }
            }
        } else {
            exceptionsMatch = expected.equals(actual);
        }
        return exceptionsMatch;
    }

    @Test
    void does_execute_scenarios_with_failing_after_all_hook() {
        var expectedException = new RuntimeException("This exception is expected");
        var backendException = new CucumberBackendException("failed", expectedException);
        var formatterSpy = new FormatterSpy();
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given first step
                    """);
        var runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier(
                    emptyList(),
                    emptyList(),
                    emptyList(),
                    singletonList(new StubStepDefinition("first step")),
                    emptyList(),
                    emptyList(),
                    singletonList(new MockedStaticHookDefinition(() -> {
                        throw backendException;
                    }))))
                .withAdditionalPlugins(formatterSpy)
                .build();
        runtime.run();

        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x1)));
        assertThat(formatterSpy.toString(), equalTo("""
                TestRun started
                  TestCase started
                    TestStep started
                    TestStep finished
                  TestCase finished
                TestRun finished
                """));
    }

    @Test
    void does_not_execute_scenarios_with_failing_before_all_hook() {
        var expectedException = new RuntimeException("This exception is expected");
        var backendException = new CucumberBackendException("failed", expectedException);
        var formatterSpy = new FormatterSpy();
        var feature = TestFeatureParser.parse("path/test.feature",
            """
                    Feature: feature name
                      Scenario: scenario name
                        Given first step
                    """);
        Runtime runtime = Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature))
                .withBackendSupplier(new StubBackendSupplier(
                    singletonList(new MockedStaticHookDefinition(() -> {
                        throw backendException;
                    })),
                    emptyList(),
                    emptyList(),
                    singletonList(new StubStepDefinition("first step")),
                    emptyList(),
                    emptyList(),
                    emptyList()

                ))
                .withAdditionalPlugins(formatterSpy)
                .build();
        runtime.run();
        assertThat(runtime.exitStatus(), is(equalTo((byte) 0x1)));
        assertThat(formatterSpy.toString(), equalTo("""
                TestRun started
                TestRun finished
                """));
    }

    @Test
    void should_interrupt_waiting_plugins() throws InterruptedException {
        final Feature feature1 = TestFeatureParser.parse("path/test.feature", """
                Feature: feature name 1
                  Scenario: scenario_1 name
                    Given first step
                  Scenario: scenario_2 name
                    Given first step
                """);

        final Feature feature2 = TestFeatureParser.parse("path/test2.feature", """
                Feature: feature name 2
                  Scenario: scenario_2 name
                    Given first step
                """);

        final CountDownLatch threadBlocked = new CountDownLatch(1);
        final CountDownLatch interruptHit = new CountDownLatch(1);

        final ConcurrentEventListener brokenEventListener = publisher -> publisher
                .registerHandlerFor(TestStepFinished.class, (TestStepFinished event) -> {
                    try {
                        threadBlocked.countDown();
                        HOURS.sleep(1);
                    } catch (InterruptedException ignored) {
                        interruptHit.countDown();
                    }
                });

        Thread thread = new Thread(() -> Runtime.builder()
                .withFeatureSupplier(new StubFeatureSupplier(feature1, feature2))
                .withAdditionalPlugins(brokenEventListener)
                .withRuntimeOptions(new RuntimeOptionsBuilder().setThreads(2).build())
                .build()
                .run());

        thread.start();
        threadBlocked.await(1, SECONDS);
        thread.interrupt();
        interruptHit.await(1, SECONDS);
        assertThat(interruptHit.getCount(), is(equalTo(0L)));
    }

    @Test
    void generates_events_for_glue_and_scenario_scoped_glue() {
        final Feature feature = TestFeatureParser.parse("test.feature", """
                Feature: feature name
                  Scenario: Run a scenario once
                    Given global scoped
                    And scenario scoped
                  Scenario: Then do it again
                    Given global scoped
                    And scenario scoped
                """);

        final List<StepDefinition> stepDefinedEvents = new ArrayList<>();

        Plugin eventListener = (EventListener) publisher -> publisher.registerHandlerFor(StepDefinedEvent.class,
            (StepDefinedEvent event) -> {
                stepDefinedEvents.add(event.getStepDefinition());
            });

        final MockedStepDefinition mockedStepDefinition = new MockedStepDefinition();
        final MockedScenarioScopedStepDefinition mockedScenarioScopedStepDefinition = new MockedScenarioScopedStepDefinition();

        BackendSupplier backendSupplier = new TestBackendSupplier() {

            private @Nullable Glue glue;

            @Override
            public void loadGlue(Glue glue, GlueDiscoveryRequest request) {
                this.glue = glue;
                glue.addStepDefinition(mockedStepDefinition);
            }

            @Override
            public void buildWorld() {
                Objects.requireNonNull(glue);
                glue.addStepDefinition(mockedScenarioScopedStepDefinition);
            }
        };

        FeatureSupplier featureSupplier = new StubFeatureSupplier(feature);
        Runtime.builder()
                .withBackendSupplier(backendSupplier)
                .withAdditionalPlugins(eventListener)
                .withEventBus(new TimeServiceEventBus(new StepDurationTimeService(ZERO), UUID::randomUUID))
                .withFeatureSupplier(featureSupplier)
                .build()
                .run();

        assertThat(stepDefinedEvents.get(0).getPattern(), is(mockedStepDefinition.getPattern()));
        assertThat(stepDefinedEvents.get(1).getPattern(), is(mockedScenarioScopedStepDefinition.getPattern()));
        // Twice, once for each scenario
        assertThat(stepDefinedEvents.get(2).getPattern(), is(mockedStepDefinition.getPattern()));
        assertThat(stepDefinedEvents.get(3).getPattern(), is(mockedScenarioScopedStepDefinition.getPattern()));
        assertThat(stepDefinedEvents.size(), is(4));
    }

    @Test
    void emits_a_meta_message() {
        List<Envelope> messages = new ArrayList<>();
        EventListener listener = publisher -> publisher.registerHandlerFor(Envelope.class, messages::add);
        Runtime.builder()
                .withAdditionalPlugins(listener)
                .build()
                .run();

        Meta meta = messages.get(0).getMeta().get();
        assertThat(meta.getProtocolVersion(), matchesPattern("\\d+\\.\\d+\\.\\d+(-M\\d+|-RC\\d+)?(-SNAPSHOT)?"));
        assertThat(meta.getImplementation().getName(), is("cucumber-jvm"));
        assertThat(meta.getImplementation().getVersion().get(),
            matchesPattern("\\d+\\.\\d+\\.\\d+(-M\\d+|-RC\\d+)?(-SNAPSHOT)?"));
        assertThat(meta.getOs().getName(), matchesPattern(".+"));
        assertThat(meta.getCpu().getName(), matchesPattern(".+"));
    }

    private static final class MockedStepDefinition implements io.cucumber.core.backend.StepDefinition {

        @Override
        public void execute(Object[] args) {

        }

        @Override
        public List<ParameterInfo> parameterInfos() {
            return emptyList();
        }

        @Override
        public String getPattern() {
            return "global scoped";
        }

        @Override
        public boolean isDefinedAt(StackTraceElement stackTraceElement) {
            return false;
        }

        @Override
        public String getLocation() {
            return "mocked step definition";
        }

    }

    @SuppressWarnings("deprecation")
    private static final class MockedScenarioScopedStepDefinition
            implements ScenarioScoped, io.cucumber.core.backend.StepDefinition {

        @Override
        public void execute(Object[] args) {

        }

        @Override
        public List<ParameterInfo> parameterInfos() {
            return emptyList();
        }

        @Override
        public String getPattern() {
            return "scenario scoped";
        }

        @Override
        public boolean isDefinedAt(StackTraceElement stackTraceElement) {
            return false;
        }

        @Override
        public String getLocation() {
            return "mocked scenario scoped step definition";
        }

    }

    private final static class MockedStaticHookDefinition implements StaticHookDefinition {

        private final Runnable runnable;

        private MockedStaticHookDefinition() {
            this(() -> {
                /* no-op */
            });
        }

        private MockedStaticHookDefinition(Runnable runnable) {
            this.runnable = runnable;
        }

        @Override
        public void execute() {
            runnable.run();
        }

        @Override
        public int getOrder() {
            return 0;
        }

        @Override
        public boolean isDefinedAt(StackTraceElement stackTraceElement) {
            return false;
        }

        @Override
        public String getLocation() {
            return "mocked hook definition definition";
        }
    }

    private static final class FormatterSpy implements EventListener {

        private final StringBuilder calls = new StringBuilder();

        @Override
        public void setEventPublisher(EventPublisher publisher) {
            publisher.registerHandlerFor(TestRunStarted.class, event -> calls.append("TestRun started\n"));
            publisher.registerHandlerFor(TestCaseStarted.class, event -> calls.append("  TestCase started\n"));
            publisher.registerHandlerFor(TestCaseFinished.class, event -> calls.append("  TestCase finished\n"));
            publisher.registerHandlerFor(TestStepStarted.class, event -> calls.append("    TestStep started\n"));
            publisher.registerHandlerFor(TestStepFinished.class, event -> calls.append("    TestStep finished\n"));
            publisher.registerHandlerFor(TestRunFinished.class, event -> calls.append("TestRun finished\n"));
        }

        @Override
        public String toString() {
            return calls.toString();
        }

    }

    static final class BrokenEventListener implements ConcurrentEventListener {
        private final RuntimeException exception;
        private final Function<Envelope, Optional<?>> throwExceptionIf;

        BrokenEventListener(RuntimeException exception, String thrownIfPresent) {
            this(exception, getMethod(thrownIfPresent));
        }

        private static Function<Envelope, Optional<?>> getMethod(String thrownIfPresent) {
            return envelope -> {
                try {
                    var method = envelope.getClass().getDeclaredMethod("get" + thrownIfPresent);
                    return (Optional<?>) method.invoke(envelope);
                } catch (NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
                    throw new RuntimeException(e);
                }
            };
        }

        BrokenEventListener(RuntimeException exception, Function<Envelope, Optional<?>> thrownIfPresent) {
            this.exception = exception;
            this.throwExceptionIf = thrownIfPresent;
        }

        @Override
        public void setEventPublisher(EventPublisher publisher) {
            publisher.registerHandlerFor(Envelope.class, event -> {
                if (throwExceptionIf.apply(event).isPresent()) {
                    throw exception;
                }
            });
        }
    }

    static final class MockBackendWithParameterType implements Backend {
        @Override
        public void loadGlue(Glue glue, GlueDiscoveryRequest request) {
            glue.addParameterType(new ParameterTypeDefinition() {
                @Override
                public ParameterType<?> parameterType() {
                    return new ParameterType<>("name", List.of(".*"), Object.class,
                        (Transformer<Object>) arg -> new Object());
                }

                @Override
                public boolean isDefinedAt(StackTraceElement stackTraceElement) {
                    return false;
                }

                @Override
                public String getLocation() {
                    return "";
                }
            });
        }
    }
}
