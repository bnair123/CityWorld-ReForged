// SPDX-License-Identifier: GPL-3.0-only
package me.daddychurchill.CityWorld.integration.mtr.bench;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Readback of the pinned MTR simulator's generated state, on the server thread. */
final class BenchView {
    private final Map<Class<?>, Map<String, Field>> fields = new HashMap<>();
    private final Map<Class<?>, Map<String, Method>> methods = new HashMap<>();
    private final Field main = field(Class.forName("org.mtr.MTR"), "main");

    BenchView() throws ReflectiveOperationException {}

    Object simulator(String dimension) throws ReflectiveOperationException {
        Object mtr = main.get(null);
        if (mtr != null)
            for (Object sim : list(get(mtr, "simulators")))
                if (dimension.equals(get(sim, "dimension")))
                    return sim;
        return null;
    }

    Object get(Object target, String key) throws ReflectiveOperationException {
        return field(target.getClass(), key).get(target);
    }

    Object call(Object target, String key) throws ReflectiveOperationException {
        var members = methods.computeIfAbsent(target.getClass(), type -> new HashMap<>());
        Method method = members.get(key);
        if (method == null) {
            method = target.getClass().getMethod(key);
            members.put(key, method);
        }
        return method.invoke(target);
    }

    Number number(Object target, String key) throws ReflectiveOperationException {
        return (Number) call(target, key);
    }

    Object byId(Object sim, String collection, long id) throws ReflectiveOperationException {
        for (Object element : (Collection<?>) get(sim, collection))
            if (number(element, "getId").longValue() == id)
                return element;
        throw new IllegalStateException("MTR " + collection + " missing id " + id);
    }

    List<Integer> position(Object position) throws ReflectiveOperationException {
        return List.of(number(position, "getX").intValue(), number(position, "getY").intValue(),
                number(position, "getZ").intValue());
    }

    static List<?> list(Object value) {
        return (List<?>) value;
    }

    private Field field(Class<?> type, String key) throws NoSuchFieldException {
        var members = fields.computeIfAbsent(type, ignored -> new HashMap<>());
        Field result = members.get(key);
        if (result != null)
            return result;
        for (Class<?> parent = type; parent != null; parent = parent.getSuperclass()) {
            try {
                result = parent.getDeclaredField(key);
            } catch (NoSuchFieldException ignored) {
                continue;
            }
            result.setAccessible(true);
            members.put(key, result);
            return result;
        }
        throw new NoSuchFieldException(type.getName() + "." + key);
    }
}

