package com.sqlmanager.common.driver;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;

/**
 * JDBC 驱动的 child-first 隔离装载器。
 *
 * <p>驱动包可能自带与宿主应用不同版本的日志/JSON 库；这些共享框架必须交给父加载器，避免
 * 覆盖 Spring Boot 的类。JDK 类型（java.* / javax.* / sun.*）始终父加载。</p>
 */
final class DriverClassLoader extends URLClassLoader {

    private static final String[] PARENT_FIRST_PREFIXES = new String[]{
            "java.", "javax.", "jdk.", "sun.", "com.sun.",
            "org.slf4j.", "ch.qos.logback.", "org.apache.logging.",
            "org.springframework.", "com.fasterxml.jackson."
    };

    DriverClassLoader(URL[] urls, ClassLoader parent) {
        super(urls, parent);
    }

    static boolean isParentFirst(String className) {
        if (className == null) return true;
        for (String prefix : PARENT_FIRST_PREFIXES) {
            if (className.startsWith(prefix)) return true;
        }
        return false;
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
        synchronized (getClassLoadingLock(name)) {
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                if (isParentFirst(name)) {
                    loaded = super.loadClass(name, false);
                } else {
                    try {
                        loaded = findClass(name);
                    } catch (ClassNotFoundException notInDriverJar) {
                        loaded = super.loadClass(name, false);
                    }
                }
            }
            if (resolve) resolveClass(loaded);
            return loaded;
        }
    }

    @Override
    public void close() throws IOException {
        super.close();
    }
}
