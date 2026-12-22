// SPDX-License-Identifier: EPL-1.0

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** Reflection bridge for the DocFetcher 1.1.27 runtime bundled with the portable application. */
public class EngineBridge {

    static Class<?> cls(String s) throws ClassNotFoundException {
        return Class.forName(s);
    }

    static Object constant(String c, String field) throws Exception {
        return cls(c).getField(field).get(null);
    }

    static Object call(Object target, String name, Object... args) throws Exception {
        Class<?> c = target instanceof Class ? (Class<?>)target : target.getClass();
        outer: for (Method m : c.getMethods()) {
            if (!m.getName().equals(name) || m.getParameterTypes().length != args.length) continue;
            Class<?>[] types = m.getParameterTypes();
            for (int i = 0; i < args.length; i++) if (args[i] != null) {
                Class<?> t = types[i];
                if (t == int.class) t = Integer.class;
                if (t == boolean.class) t = Boolean.class;
                if (t == long.class) t = Long.class;
                if (!t.isInstance(args[i])) continue outer;
            }
            m.setAccessible(true);
            try {
                return m.invoke(target instanceof Class ? null : target, args);
            } catch (InvocationTargetException e) {
                throw new RuntimeException(e.getCause());
            }
        }
        throw new NoSuchMethodException(c.getName() + "." + name + "/" + args.length);
    }
}
