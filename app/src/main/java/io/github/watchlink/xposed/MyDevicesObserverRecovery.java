package io.github.watchlink.xposed;

import io.github.watchlink.BuildConfig;
import io.github.watchlink.compat.HostContract;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.ConcurrentHashMap;

/** MyDevices 17.25.30 classes.dex. Only the installation worker in the existing main process
 * looks up ContractFactory's host singletons. Never instantiate a scanner or replace an observer. */
final class MyDevicesObserverRecovery {
    static final String FACTORY = "com.heytap.mydevices.core.service.ContractFactory";
    static final String CONFIG = "com.oplus.mydevices.domain.ports.contract.IConfigurationManager";
    static final String AGENT = "com.oplus.mydevices.domain.ports.agent.IAppAgentManager";
    static final String DEVICES = "com.oplus.mydevices.domain.ports.contract.IDevicesManager";
    private final Object factory;
    private final ClassLoader loader;
    final Object configuration;

    MyDevicesObserverRecovery(ClassLoader loader, Class<?> expectedConfig) throws ReflectiveOperationException {
        this.loader = loader;
        Class<?> type = host(FACTORY);
        factory = uniqueField(type, type, true).get(null);
        configuration = expectedConfig.cast(contract(host(CONFIG)));
    }

    Object registered(Class<?> expectedAgent, Class<?> observer) throws ReflectiveOperationException {
        var agent = uniqueField(configuration.getClass(), host(AGENT), false).get(configuration);
        return findObserver(expectedAgent.cast(agent), observer);
    }

    // AppAgentManager.getDeviceAppObserver can wait 2s or restart the entire core on a miss.
    // Read only our key from the manager's observer map, identified by its value type.
    static Object findObserver(Object agent, Class<?> observer) throws ReflectiveOperationException {
        Object found = null;
        boolean hasMap = false;
        for (Field field : agent.getClass().getDeclaredFields()) {
            if (field.getType() != ConcurrentHashMap.class || !publicFinal(field, false)) continue;
            hasMap = true;
            Object value = ((ConcurrentHashMap<?, ?>) field.get(agent)).get(BuildConfig.APPLICATION_ID);
            if (!observer.isInstance(value)) continue;
            if (found != null) throw new NoSuchFieldException("Ambiguous observer");
            found = value;
        }
        if (!hasMap) throw new NoSuchFieldException("Unknown observer registry");
        return found;
    }

    // Same non-launch, package-scoped scan as AppAgentManager.f -> aa.zo.g/f.
    void rescan() throws ReflectiveOperationException {
        Class<?> type = host(DEVICES);
        Method scan = HostContract.instance(type, "scanDeviceApp", void.class, String.class, boolean.class);
        scan.invoke(contract(type), BuildConfig.APPLICATION_ID, false);
    }

    private Object contract(Class<?> type) throws ReflectiveOperationException {
        Method match = null;
        for (Method m : factory.getClass().getDeclaredMethods()) {
            if (m.getParameterCount() != 0 || m.getReturnType() != type
                    || Modifier.isStatic(m.getModifiers()) || !Modifier.isPublic(m.getModifiers())) continue;
            if (match != null) throw new NoSuchMethodException("Ambiguous contract");
            match = m;
        }
        if (match == null) throw new NoSuchMethodException(type.getName());
        Object value = match.invoke(factory);
        if (value == null || value.getClass().getClassLoader() != loader)
            throw new NoSuchMethodException("Missing host contract");
        return value;
    }

    private Class<?> host(String name) throws ClassNotFoundException {
        Class<?> type = Class.forName(name, false, loader);
        if (type.getClassLoader() != loader) throw new ClassNotFoundException(name);
        return type;
    }

    private static Field uniqueField(Class<?> owner, Class<?> type, boolean isStatic) throws NoSuchFieldException {
        Field match = null;
        for (var field : owner.getDeclaredFields()) {
            if (field.getType() != type || !publicFinal(field, isStatic)) continue;
            if (match != null) throw new NoSuchFieldException("Ambiguous host field");
            match = field;
        }
        if (match == null) throw new NoSuchFieldException(type.getName());
        return match;
    }

    private static boolean publicFinal(Field field, boolean isStatic) {
        int flags = field.getModifiers();
        return Modifier.isPublic(flags) && Modifier.isFinal(flags) && Modifier.isStatic(flags) == isStatic;
    }
}
