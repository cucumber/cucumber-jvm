package io.cucumber.plugin.event;

import org.apiguardian.api.API;

import java.time.Instant;
import java.util.Objects;

/**
 * Cucumber sends this event for each test step, including steps skipped
 * because an earlier step failed. A step can be a {@link PickleStepTestStep}
 * or a {@link HookTestStep}.
 * <p>
 * Each {@link TestStepStarted} event is followed by a {@link TestStepFinished}
 * event for the same step. To determine whether the step was skipped, check
 * whether {@code event.getResult().getStatus() == Status.SKIPPED} on the
 * matching {@link TestStepFinished} event.
 * <p>
 * The events occur in the following order:
 *
 * <pre>
 *     [before hook,]* [[before step hook,]* test step, [after step hook,]*]+, [after hook,]*
 * </pre>
 *
 * @see PickleStepTestStep
 * @see HookTestStep
 */

@API(status = API.Status.STABLE)
public final class TestStepStarted extends TestCaseEvent {

    private final TestStep testStep;

    public TestStepStarted(Instant timeInstant, TestCase testCase, TestStep testStep) {
        super(timeInstant, testCase);
        this.testStep = Objects.requireNonNull(testStep);
    }

    public TestStep getTestStep() {
        return testStep;
    }

}
