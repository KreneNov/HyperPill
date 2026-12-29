package io.github.hyperpill.ui;

import java.lang.reflect.Method;

/** A fixed invocation. Java passes the original argument array directly to Method.invoke. */
final class GlassCall {
    private final Method method;
    private final Object[] arguments;

    GlassCall(Method method, Object... arguments) {
        this.method = method;
        this.arguments = arguments;
    }

    boolean apply(Object view) {
        if (method == null) return false;
        try {
            return !Boolean.FALSE.equals(method.invoke(view, arguments));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            return false;
        }
    }
}
