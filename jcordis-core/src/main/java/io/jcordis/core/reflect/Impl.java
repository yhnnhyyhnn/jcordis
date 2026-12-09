package io.jcordis.core.reflect;

import io.jcordis.core.fiber.Fiber;
import java.util.function.Predicate;

/**
 * A registered service implementation, mirroring Cordis's {@code Impl}.
 *
 * @param name the service name
 * @param value the service value (mutable via {@link #withValue})
 * @param fiber the fiber that provided the service
 * @param check an optional predicate guarding service availability
 * @param registration the identity of the provision registration across value updates
 */
public record Impl(
        String name, Object value, Fiber fiber, Predicate<Object> check, Object registration) {

    public Impl(String name, Object value, Fiber fiber, Predicate<Object> check) {
        this(name, value, fiber, check, new Object());
    }

    public Impl withValue(Object value) {
        return new Impl(name, value, fiber, check, registration);
    }
}
