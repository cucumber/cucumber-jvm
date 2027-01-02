package io.cucumber.core.runtime;

import io.cucumber.core.exception.CucumberException;
import io.cucumber.core.options.RuntimeOptions;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.util.function.Supplier;

import static java.util.Collections.emptyList;
import static org.hamcrest.CoreMatchers.notNullValue;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.core.Is.is;
import static org.hamcrest.core.IsEqual.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BackendServiceLoaderTest {

    final RuntimeOptions runtimeOptions = RuntimeOptions.defaultOptions();
    final Supplier<ClassLoader> classLoaderSupplier = this.getClass()::getClassLoader;
    final ObjectFactoryServiceLoader objectFactoryServiceLoader = new ObjectFactoryServiceLoader(classLoaderSupplier,
        runtimeOptions);
    final ObjectFactorySupplier objectFactory = new SingletonObjectFactorySupplier(objectFactoryServiceLoader);

    @Disabled // TODO: Rewrite SPI related tests
    @Test
    void should_create_a_backend() {
        BackendSupplier backendSupplier = new BackendServiceLoader(classLoaderSupplier, objectFactory);
        assertThat(backendSupplier.get().iterator().next(), is(notNullValue()));
    }

    @Test
    void should_throw_an_exception_when_no_backend_could_be_found() {
        BackendServiceLoader backendSupplier = new BackendServiceLoader(classLoaderSupplier, objectFactory);

        CucumberException actualThrown = assertThrows(CucumberException.class, () -> backendSupplier.get(emptyList()));
        assertThat("Unexpected exception message", actualThrown.getMessage(), is(equalTo(
            "No backends were found. Add a backend for your step definitions to the runtime classpath. "
                + "For Java step definitions, add io.cucumber:cucumber-java.\n\n"
                + "cucumber-core runs Cucumber. A backend lets you declare step definitions. "
                + "You can optionally add a dependency injection container or a test framework integration "
                + "such as JUnit or TestNG.")));
    }

}
