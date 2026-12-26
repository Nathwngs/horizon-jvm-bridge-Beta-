package net.fabricmc.fabric.api.event;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Function;
import net.minecraft.resources.Identifier;

public final class EventFactory {
    private EventFactory() {}

    public enum Behavior {
        INVOKE_ALL,
        FIRST_NON_NULL,
        STOP_ON_FALSE,
        STOP_ON_TRUE,
        ALL_TRUE,
        ANY_TRUE,
        CHAIN
    }

    public enum ExceptionHandling {
        PROPAGATE,
        SUPPRESS,
        SUPPRESS_AND_LOG,
        ADD_SUPPRESSED
    }

    public static <T> Event<T> create(Class<T> type) {
        return create(type, Behavior.INVOKE_ALL, ExceptionHandling.PROPAGATE);
    }

    public static <T> Event<T> create(Class<T> type, Behavior behavior) {
        return create(type, behavior, ExceptionHandling.PROPAGATE);
    }

    public static <T> Event<T> create(Class<T> type, Behavior behavior, ExceptionHandling exceptionHandling) {
        return createArrayBacked(type, invoker(type, behavior, exceptionHandling));
    }

    @SuppressWarnings("unchecked")
    public static <T> Function<T[], T> invoker(Class<T> type, Behavior behavior, ExceptionHandling exceptionHandling) {
        return callbacks -> (T) Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[]{type},
            (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return method.invoke(callbacks, args);
                }
                Class<?> ret = method.getReturnType();
                Object lastResult = defaultReturn(ret, behavior);
                for (T cb : callbacks) {
                    try {
                        Object r = method.invoke(cb, args);
                        switch (behavior) {
                            case INVOKE_ALL -> lastResult = r;
                            case FIRST_NON_NULL -> {
                                if (r != null) return r;
                            }
                            case STOP_ON_FALSE, ALL_TRUE -> {
                                if (Boolean.FALSE.equals(r)) return Boolean.FALSE;
                                lastResult = Boolean.TRUE;
                            }
                            case STOP_ON_TRUE, ANY_TRUE -> {
                                if (Boolean.TRUE.equals(r)) return Boolean.TRUE;
                                lastResult = Boolean.FALSE;
                            }
                            case CHAIN -> {
                                lastResult = r;
                                if (args != null && args.length > 0 && r != null) {
                                    args[0] = r;
                                }
                            }
                        }
                    } catch (InvocationTargetException ite) {
                        Throwable cause = ite.getTargetException();
                        if (exceptionHandling == ExceptionHandling.PROPAGATE) {
                            throw cause;
                        }
                    }
                }
                return lastResult;
            }
        );
    }

    @SuppressWarnings("unchecked")
    public static <T> Function<T[], T> invokerUntil(Class<T> type, Object defaultValue, ExceptionHandling exceptionHandling) {
        return callbacks -> (T) Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[]{type},
            (proxy, method, args) -> {
                if (method.getDeclaringClass() == Object.class) {
                    return method.invoke(callbacks, args);
                }
                for (T cb : callbacks) {
                    try {
                        Object r = method.invoke(cb, args);
                        if (!Objects.equals(r, defaultValue)) {
                            return r;
                        }
                    } catch (InvocationTargetException ite) {
                        Throwable cause = ite.getTargetException();
                        if (exceptionHandling == ExceptionHandling.PROPAGATE) {
                            throw cause;
                        }
                    }
                }
                return defaultValue;
            }
        );
    }

    private static Object defaultReturn(Class<?> ret, Behavior behavior) {
        if (ret == void.class) return null;
        if (ret == boolean.class) {
            return (behavior == Behavior.STOP_ON_FALSE || behavior == Behavior.ALL_TRUE)
                ? Boolean.TRUE
                : Boolean.FALSE;
        }
        if (ret == int.class) return 0;
        if (ret == long.class) return 0L;
        if (ret == float.class) return 0f;
        if (ret == double.class) return 0d;
        if (ret == byte.class) return (byte) 0;
        if (ret == short.class) return (short) 0;
        if (ret == char.class) return (char) 0;
        return null;
    }

    public static <T> Event<T> createArrayBacked(Class<? super T> type, Function<T[], T> invokerFactory) {
        return new ArrayBackedEvent<>(type, invokerFactory);
    }

    public static <T> Event<T> createArrayBacked(Class<T> type, T emptyInvoker, Function<T[], T> invokerFactory) {
        return new ArrayBackedEvent<>(type, emptyInvoker, invokerFactory);
    }

    public static <T> Event<T> createWithPhases(
        Class<? super T> type,
        Function<T[], T> invokerFactory,
        Identifier... defaultPhases
    ) {
        return new ArrayBackedEvent<>(type, invokerFactory);
    }

    public static String getHandlerName(Object handler) {
        return handler == null ? "null" : handler.getClass().getName();
    }

    public static boolean isProfilingEnabled() {
        return false;
    }

    public static void invalidate() {}

    @SuppressWarnings("unchecked")
    private static final class ArrayBackedEvent<T> extends Event<T> {
        private final Class<? super T> type;
        private final Function<T[], T> invokerFactory;
        private T[] handlers;

        ArrayBackedEvent(Class<? super T> type, Function<T[], T> invokerFactory) {
            this(type, null, invokerFactory);
        }

        ArrayBackedEvent(Class<? super T> type, T emptyInvoker, Function<T[], T> invokerFactory) {
            this.type = type;
            this.invokerFactory = invokerFactory;
            this.handlers = (T[]) Array.newInstance(type, 0);
            this.invoker = (emptyInvoker != null) ? emptyInvoker : invokerFactory.apply(this.handlers);
        }

        @Override
        public synchronized void register(T listener) {
            Objects.requireNonNull(listener, "Event listener cannot be null");
            T[] next = Arrays.copyOf(this.handlers, this.handlers.length + 1);
            next[this.handlers.length] = listener;
            this.handlers = next;
            this.invoker = invokerFactory.apply(next);
        }

        @Override
        public boolean hasListeners() {
            return this.handlers.length > 0;
        }
    }
}
