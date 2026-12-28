package io.github.hyperpill.hook;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;

/** Keep the JVM call descriptor typed. Kotlin in this module emits Object[] for invoke(). */
final class ClockScrubInvoker {
    private final MethodHandle notifyClock;

    ClockScrubInvoker(Method method) throws IllegalAccessException {
        notifyClock = MethodHandles.lookup().unreflect(method).asType(
                MethodType.methodType(void.class, Object.class, float.class, boolean.class, Object.class));
    }

    void dispatch(Object container, float y, Object changeType) throws Throwable {
        notifyClock.invokeExact(container, y, true, changeType);
    }
}
