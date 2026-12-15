package com.flashftc.runtime.dashboard

import android.content.Context
import com.flashftc.protocol.FlashManifest
import com.flashftc.runtime.ChildFirstFilterClassLoader
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.ref.WeakReference
import java.net.URLClassLoader
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Thorough unit tests for [FtcDashboardAdapter] using real dynamically compiled mirror classes
 * matching upstream `com.acmerobotics.dashboard:dashboard` (`0.4.17` / `0.5.1` / `0.6.0`) exact
 * class/method/field signatures, paired with real child-first [URLClassLoader] generations to
 * prove live field rebinding, thread safety, rollback, and zero ClassLoader retention.
 */
class FtcDashboardAdapterTest {

    private val syncExecutor = Executor { it.run() }

    private fun allocateStubContext(): Context {
        val unsafeField = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        unsafeField.isAccessible = true
        val unsafe = unsafeField.get(null)
        val allocateMethod = unsafe.javaClass.getMethod("allocateInstance", Class::class.java)
        return allocateMethod.invoke(unsafe, android.content.ContextWrapper::class.java) as Context
    }

    private fun sampleManifest(
        hotReloadPackages: List<String> = listOf("org.firstinspires.ftc.teamcode"),
        pinnedClasses: List<String> = emptyList(),
        ftcDashClasses: List<String> = emptyList(),
    ): FlashManifest = FlashManifest(
        generationId = "gen-test",
        sha256 = "0123456789abcdef",
        dexSizeBytes = 1024L,
        classCount = 10,
        buildTimestampMs = 1L,
        hotReloadPackages = hotReloadPackages,
        pinnedClasses = pinnedClasses,
        ftcDashboardConfigClasses = ftcDashClasses,
        preIndexed = true,
    )

    private class ChildFirstTestClassLoader(
        classesDir: File,
        parent: ClassLoader,
        private val childFirstPrefixes: List<String>,
    ) : URLClassLoader(arrayOf(classesDir.toURI().toURL()), parent) {
        override fun loadClass(name: String, resolve: Boolean): Class<*> {
            synchronized(this) {
                findLoadedClass(name)?.let { loaded ->
                    if (resolve) resolveClass(loaded)
                    return loaded
                }
                val childFirst = childFirstPrefixes.any { name.startsWith(it) }
                if (childFirst) {
                    val found = try {
                        findClass(name)
                    } catch (_: ClassNotFoundException) {
                        null
                    }
                    if (found != null) {
                        if (resolve) resolveClass(found)
                        return found
                    }
                }
                return super.loadClass(name, resolve)
            }
        }
    }

    private fun compileJavaSources(
        outputDir: File,
        sources: Map<String, String>,
        classpathDirs: List<File> = emptyList(),
    ) {
        val srcDir = File(outputDir.parentFile, "${outputDir.name}-src").apply { mkdirs() }
        outputDir.mkdirs()

        val javaFiles = sources.map { (fqcn, code) ->
            val relPath = fqcn.replace('.', File.separatorChar) + ".java"
            File(srcDir, relPath).apply {
                parentFile?.mkdirs()
                writeText(code)
            }
        }

        val toolProviderCls = Class.forName("javax.tools.ToolProvider")
        val javaCompilerCls = Class.forName("javax.tools.JavaCompiler")
        val stdFileManagerCls = Class.forName("javax.tools.StandardJavaFileManager")
        val compilationTaskCls = Class.forName("javax.tools.JavaCompiler\$CompilationTask")
        val compiler = toolProviderCls.getMethod("getSystemJavaCompiler").invoke(null)
            ?: error("System Java compiler is required for FtcDashboardAdapterTest")

        val options = mutableListOf("-d", outputDir.absolutePath)
        if (classpathDirs.isNotEmpty()) {
            options.add("-cp")
            options.add(classpathDirs.joinToString(File.pathSeparator) { it.absolutePath })
        }

        val diagListenerCls = Class.forName("javax.tools.DiagnosticListener")
        val fileManagerCls = Class.forName("javax.tools.JavaFileManager")
        val getStdFmMethod = javaCompilerCls.getMethod(
            "getStandardFileManager",
            diagListenerCls,
            java.util.Locale::class.java,
            java.nio.charset.Charset::class.java,
        )
        val fileManager = getStdFmMethod.invoke(compiler, null, null, null) as java.io.Closeable
        fileManager.use { fm ->
            val getUnitsMethod = stdFileManagerCls.getMethod("getJavaFileObjectsFromFiles", Iterable::class.java)
            val units = getUnitsMethod.invoke(fm, javaFiles)
            val errors = StringBuilder()
            val diagProxy = java.lang.reflect.Proxy.newProxyInstance(
                diagListenerCls.classLoader,
                arrayOf(diagListenerCls),
            ) { _, method, args ->
                if (method.name == "report" && args != null && args.isNotEmpty()) {
                    errors.append(args[0].toString()).append('\n')
                }
                null
            }
            val getTaskMethod = javaCompilerCls.getMethod(
                "getTask",
                java.io.Writer::class.java,
                fileManagerCls,
                diagListenerCls,
                Iterable::class.java,
                Iterable::class.java,
                Iterable::class.java,
            )
            val task = getTaskMethod.invoke(compiler, null, fm, diagProxy, options, null, units)
            val ok = compilationTaskCls.getMethod("call").invoke(task) as Boolean
            assertTrue(ok, "Java compilation failed:\n$errors")
        }
    }

    /**
     * Exact-signature mirror of upstream `acmerobotics/ftc-dashboard` (`0.4.17` / `0.5.1` / `0.6.0`)
     * plus `com.qualcomm.robotcore.eventloop.opmode.Disabled` for isolated JVM unit testing.
     */
    private fun ftcDashboardMirrorSources(): Map<String, String> = mapOf(
        "com.qualcomm.robotcore.eventloop.opmode.Disabled" to """
            package com.qualcomm.robotcore.eventloop.opmode;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE)
            public @interface Disabled {}
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.Config" to """
            package com.acmerobotics.dashboard.config;
            import java.lang.annotation.*;
            @Retention(RetentionPolicy.RUNTIME)
            @Target(ElementType.TYPE)
            public @interface Config {
                String value() default "";
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.ValueProvider" to """
            package com.acmerobotics.dashboard.config;
            public interface ValueProvider<T> {
                T get();
                void set(T value);
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.ConstantProvider" to """
            package com.acmerobotics.dashboard.config;
            public class ConstantProvider<T> implements ValueProvider<T> {
                private final T value;
                public ConstantProvider(T value) { this.value = value; }
                @Override public T get() { return value; }
                @Override public void set(T value) {}
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.variable.VariableType" to """
            package com.acmerobotics.dashboard.config.variable;
            public enum VariableType {
                BOOLEAN, INT, LONG, FLOAT, DOUBLE, STRING, ENUM, CUSTOM;
                public static VariableType fromClass(Class<?> c) {
                    if (c == Boolean.class || c == boolean.class) return BOOLEAN;
                    if (c == Integer.class || c == int.class) return INT;
                    if (c == Long.class || c == long.class) return LONG;
                    if (c == Float.class || c == float.class) return FLOAT;
                    if (c == Double.class || c == double.class) return DOUBLE;
                    if (c == String.class) return STRING;
                    if (c.isEnum()) return ENUM;
                    return CUSTOM;
                }
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.variable.ConfigVariable" to """
            package com.acmerobotics.dashboard.config.variable;
            import java.util.*;
            public abstract class ConfigVariable<T> {
                public static final String TYPE_KEY = "__type";
                public static final String VALUE_KEY = "__value";
                public static final String ENUM_CLASS_KEY = "__enumClass";
                public static final String ENUM_VALUES_KEY = "__enumValues";
                private static final Set<String> RESERVED_KEYS = new HashSet<>(
                    Arrays.asList(TYPE_KEY, VALUE_KEY, ENUM_CLASS_KEY, ENUM_VALUES_KEY)
                );
                public static boolean isReserved(String s) { return RESERVED_KEYS.contains(s); }
                public abstract VariableType getType();
                public abstract T getValue();
                public abstract void update(ConfigVariable<T> newVariable);
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.variable.BasicVariable" to """
            package com.acmerobotics.dashboard.config.variable;
            import com.acmerobotics.dashboard.config.ValueProvider;
            public class BasicVariable<T> extends ConfigVariable<T> {
                private VariableType type;
                private ValueProvider<T> provider;
                public BasicVariable(ValueProvider<T> provider) {
                    this(VariableType.fromClass(provider.get().getClass()), provider);
                }
                public BasicVariable(VariableType type, ValueProvider<T> provider) {
                    this.type = type;
                    this.provider = provider;
                }
                @Override public VariableType getType() { return type; }
                @Override public T getValue() { return provider.get(); }
                @Override public void update(ConfigVariable<T> newVariable) {
                    provider.set(newVariable.getValue());
                }
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.variable.CustomVariable" to """
            package com.acmerobotics.dashboard.config.variable;
            import java.util.*;
            public class CustomVariable extends ConfigVariable<Object> {
                private Map<String, ConfigVariable> variables;
                public CustomVariable(Map<String, ConfigVariable> variables) {
                    this.variables = variables;
                }
                public CustomVariable() {
                    this(new HashMap<>());
                }
                public void putVariable(String name, ConfigVariable variable) {
                    if (isReserved(name)) {
                        throw new RuntimeException("Reserved key: " + name);
                    }
                    variables.put(name, variable);
                }
                public void removeVariable(String name) {
                    variables.remove(name);
                }
                public ConfigVariable<?> getVariable(String name) {
                    return variables.get(name);
                }
                public int size() {
                    return variables.size();
                }
                public Set<Map.Entry<String, ConfigVariable>> entrySet() {
                    return variables.entrySet();
                }
                @Override public VariableType getType() { return VariableType.CUSTOM; }
                @Override public Object getValue() { return variables; }
                @SuppressWarnings("unchecked")
                @Override public void update(ConfigVariable<Object> newVariable) {
                    if (newVariable instanceof CustomVariable) {
                        CustomVariable other = (CustomVariable) newVariable;
                        for (Map.Entry<String, ConfigVariable> entry : other.variables.entrySet()) {
                            ConfigVariable newChild = other.getVariable(entry.getKey());
                            ((ConfigVariable) getVariable(entry.getKey())).update(newChild);
                        }
                    } else {
                        throw new RuntimeException("Expected CustomVariable");
                    }
                }
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.reflection.FieldProvider" to """
            package com.acmerobotics.dashboard.config.reflection;
            import com.acmerobotics.dashboard.config.ValueProvider;
            import java.lang.reflect.Field;
            public class FieldProvider<T> implements ValueProvider<T> {
                private final Field field;
                private final Object parent;
                public FieldProvider(Field field, Object parent) {
                    this.field = field;
                    this.parent = parent;
                }
                @SuppressWarnings("unchecked")
                @Override public T get() {
                    try { return (T) field.get(parent); }
                    catch (IllegalAccessException e) { throw new RuntimeException(e); }
                }
                @Override public void set(T value) {
                    try { field.set(parent, value); }
                    catch (IllegalAccessException e) { throw new RuntimeException(e); }
                }
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.reflection.ArrayProvider" to """
            package com.acmerobotics.dashboard.config.reflection;
            import com.acmerobotics.dashboard.config.ValueProvider;
            import java.lang.reflect.Array;
            import java.lang.reflect.Field;
            public class ArrayProvider<T> implements ValueProvider<T> {
                private final Field field;
                private final Object parent;
                private final int[] indices;
                public ArrayProvider(Field field, Object parent, int... indices) {
                    this.field = field;
                    this.parent = parent;
                    this.indices = indices;
                }
                @SuppressWarnings("unchecked")
                @Override public T get() {
                    try { return (T) getArrayRecursive(field.get(parent), indices); }
                    catch (IllegalAccessException e) { throw new RuntimeException(e); }
                }
                @Override public void set(T value) {
                    try { setArrayRecursive(field.get(parent), value, indices); }
                    catch (IllegalAccessException e) { throw new RuntimeException(e); }
                }
                public static Object getArrayRecursive(Object object, int[] indices) {
                    for (int index : indices) { object = Array.get(object, index); }
                    return object;
                }
                public static void setArrayRecursive(Object object, Object value, int[] indices) {
                    for (int i = 0; i < indices.length - 1; i++) { object = Array.get(object, indices[i]); }
                    Array.set(object, indices[indices.length - 1], value);
                }
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.config.reflection.ReflectionConfig" to """
            package com.acmerobotics.dashboard.config.reflection;
            import com.acmerobotics.dashboard.config.variable.*;
            import java.lang.reflect.*;
            import java.util.Arrays;
            public class ReflectionConfig {
                private ReflectionConfig() {}
                public static CustomVariable createVariableFromClass(Class<?> configClass) {
                    CustomVariable customVariable = new CustomVariable();
                    for (Field field : configClass.getFields()) {
                        if (!Modifier.isStatic(field.getModifiers()) || Modifier.isFinal(field.getModifiers())) {
                            continue;
                        }
                        customVariable.putVariable(field.getName(), createVariableFromField(field, null));
                    }
                    return customVariable;
                }
                private static ConfigVariable<?> createVariableFromArrayField(
                        Field field, Class<?> fieldClass, Object parent, int[] indices) {
                    VariableType type = VariableType.fromClass(fieldClass);
                    if (type != VariableType.CUSTOM) {
                        return new BasicVariable<>(type, new ArrayProvider<>(field, parent, Arrays.copyOf(indices, indices.length)));
                    }
                    try {
                        Object value = ArrayProvider.getArrayRecursive(field.get(parent), indices);
                        if (value == null) return new CustomVariable(null);
                        CustomVariable cv = new CustomVariable();
                        if (fieldClass.isArray()) {
                            int[] next = Arrays.copyOf(indices, indices.length + 1);
                            for (int i = 0; i < Array.getLength(value); i++) {
                                next[next.length - 1] = i;
                                cv.putVariable(Integer.toString(i),
                                    createVariableFromArrayField(field, fieldClass.getComponentType(), parent, next));
                            }
                        } else {
                            for (Field nested : fieldClass.getFields()) {
                                if (Modifier.isFinal(field.getModifiers()) || Modifier.isStatic(nested.getModifiers())) continue;
                                cv.putVariable(nested.getName(), createVariableFromField(nested, value));
                            }
                        }
                        return cv;
                    } catch (IllegalAccessException e) {
                        throw new RuntimeException(e);
                    }
                }
                private static ConfigVariable<?> createVariableFromField(Field field, Object parent) {
                    Class<?> fieldClass = field.getType();
                    VariableType type = VariableType.fromClass(fieldClass);
                    if (type != VariableType.CUSTOM) {
                        return new BasicVariable<>(type, new FieldProvider<>(field, parent));
                    }
                    try {
                        Object value = field.get(parent);
                        if (value == null) return new CustomVariable(null);
                        CustomVariable cv = new CustomVariable();
                        if (fieldClass.isArray()) {
                            for (int i = 0; i < Array.getLength(value); i++) {
                                cv.putVariable(Integer.toString(i),
                                    createVariableFromArrayField(field, fieldClass.getComponentType(), parent, new int[]{i}));
                            }
                        } else {
                            for (Field nested : fieldClass.getFields()) {
                                if (Modifier.isFinal(field.getModifiers()) || Modifier.isStatic(nested.getModifiers())) continue;
                                cv.putVariable(nested.getName(), createVariableFromField(nested, value));
                            }
                        }
                        return cv;
                    } catch (IllegalAccessException e) {
                        throw new RuntimeException(e);
                    }
                }
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.CustomVariableConsumer" to """
            package com.acmerobotics.dashboard;
            import com.acmerobotics.dashboard.config.variable.CustomVariable;
            public interface CustomVariableConsumer {
                void accept(CustomVariable configRoot);
            }
        """.trimIndent(),

        "com.acmerobotics.dashboard.FtcDashboard" to """
            package com.acmerobotics.dashboard;
            import com.acmerobotics.dashboard.config.Config;
            import com.acmerobotics.dashboard.config.ValueProvider;
            import com.acmerobotics.dashboard.config.reflection.ReflectionConfig;
            import com.acmerobotics.dashboard.config.variable.*;
            import com.qualcomm.robotcore.eventloop.opmode.Disabled;
            import java.util.*;
            public class FtcDashboard {
                private static FtcDashboard instance;
                private final CustomVariable configRoot = new CustomVariable();
                public int updateConfigCalls = 0;
                public int withConfigRootCalls = 0;
                public int listOpModesRuns = 0;
                public boolean lockHeldDuringConsumer = false;

                private FtcDashboard() {}

                public static FtcDashboard getInstance() { return instance; }

                public static FtcDashboard startForTest(Class<?>... initialConfigClasses) {
                    FtcDashboard dash = new FtcDashboard();
                    for (Class<?> cls : initialConfigClasses) {
                        if (!cls.isAnnotationPresent(Config.class) || cls.isAnnotationPresent(Disabled.class)) {
                            continue;
                        }
                        String name = cls.getSimpleName();
                        String alt = cls.getAnnotation(Config.class).value();
                        if (!alt.isEmpty()) name = alt;
                        dash.configRoot.putVariable(name, ReflectionConfig.createVariableFromClass(cls));
                    }
                    instance = dash;
                    return dash;
                }

                public static void stopForTest() { instance = null; }

                public void withConfigRoot(CustomVariableConsumer function) {
                    synchronized (configRoot) {
                        withConfigRootCalls++;
                        lockHeldDuringConsumer = Thread.holdsLock(configRoot);
                        function.accept(configRoot);
                    }
                    updateConfig();
                }

                public void updateConfig() {
                    synchronized (configRoot) {
                        updateConfigCalls++;
                    }
                }

                public <T> void addConfigVariable(String category, String name, ValueProvider<T> provider) {
                    synchronized (configRoot) {
                        CustomVariable catVar = (CustomVariable) configRoot.getVariable(category);
                        if (catVar == null) {
                            catVar = new CustomVariable();
                            configRoot.putVariable(category, catVar);
                        }
                        catVar.putVariable(name, new BasicVariable<>(provider));
                    }
                    updateConfig();
                }

                public CustomVariable getConfigRootForTest() {
                    synchronized (configRoot) { return configRoot; }
                }

                private class ListOpModesRunnable implements Runnable {
                    private ListOpModesRunnable() {}
                    @Override public void run() {
                        listOpModesRuns++;
                    }
                }
            }
        """.trimIndent(),
    )

    private fun baseAppSources(): Map<String, String> = mapOf(
        "com.external.sdk.FakePid" to """
            package com.external.sdk;
            public class FakePid {
                public double p;
                public FakePid(double p) { this.p = p; }
            }
        """.trimIndent(),

        "com.acmerobotics.roadrunner.LibConfig" to """
            package com.acmerobotics.roadrunner;
            import com.acmerobotics.dashboard.config.Config;
            @Config
            public class LibConfig {
                public static double trackWidth = 14.5;
            }
        """.trimIndent(),

        "org.firstinspires.ftc.teamcode.DriveConstants" to """
            package org.firstinspires.ftc.teamcode;
            import com.acmerobotics.dashboard.config.Config;
            @Config
            public class DriveConstants {
                public static double kP = 1.0;
                public static double[] gains = new double[]{0.1, 0.2};
            }
        """.trimIndent(),

        "org.firstinspires.ftc.teamcode.LiftConstants" to """
            package org.firstinspires.ftc.teamcode;
            import com.acmerobotics.dashboard.config.Config;
            @Config("CustomLift")
            public class LiftConstants {
                public static int maxTicks = 1000;
            }
        """.trimIndent(),

        "org.firstinspires.ftc.teamcode.NullFieldConfig" to """
            package org.firstinspires.ftc.teamcode;
            import com.acmerobotics.dashboard.config.Config;
            @Config
            public class NullFieldConfig {
                public static com.external.sdk.FakePid nullablePid = null;
            }
        """.trimIndent(),

        "org.firstinspires.ftc.teamcode.PidOnlyConfig" to """
            package org.firstinspires.ftc.teamcode;
            import com.acmerobotics.dashboard.config.Config;
            import com.external.sdk.FakePid;
            @Config
            public class PidOnlyConfig {
                public static FakePid pid = new FakePid(1.5);
            }
        """.trimIndent(),

        "org.firstinspires.ftc.teamcode.PinnedConfig" to """
            package org.firstinspires.ftc.teamcode;
            import com.acmerobotics.dashboard.config.Config;
            @Config
            public class PinnedConfig {
                public static double persistedHeading = 45.0;
            }
        """.trimIndent(),
    )

    private fun readConfigCategories(dashboard: Any): Set<String> {
        val root = dashboard.javaClass.getMethod("getConfigRootForTest").invoke(dashboard)
        @Suppress("UNCHECKED_CAST")
        val entries = root.javaClass.getMethod("entrySet").invoke(root) as Set<Map.Entry<String, Any>>
        return entries.map { it.key }.toSet()
    }

    private fun readBasicFieldValue(dashboard: Any, category: String, field: String): Any? {
        val root = dashboard.javaClass.getMethod("getConfigRootForTest").invoke(dashboard)
        val catVar = root.javaClass.getMethod("getVariable", String::class.java).invoke(root, category)
            ?: return null
        val fieldVar = catVar.javaClass.getMethod("getVariable", String::class.java).invoke(catVar, field)
            ?: return null
        return fieldVar.javaClass.getMethod("getValue").invoke(fieldVar)
    }

    private fun readNestedFieldValue(
        dashboard: Any,
        category: String,
        subKey: String,
        leafKey: String,
    ): Any? {
        val root = dashboard.javaClass.getMethod("getConfigRootForTest").invoke(dashboard)
        val catVar = root.javaClass.getMethod("getVariable", String::class.java).invoke(root, category)
            ?: return null
        val subVar = catVar.javaClass.getMethod("getVariable", String::class.java).invoke(catVar, subKey)
            ?: return null
        val leafVar = subVar.javaClass.getMethod("getVariable", String::class.java).invoke(subVar, leafKey)
            ?: return null
        return leafVar.javaClass.getMethod("getValue").invoke(leafVar)
    }

    /**
     * Simulates an incoming browser WebSocket `SaveConfig` diff calling
     * `configRoot.update(diffCustomVariable)` inside `FtcDashboard.withConfigRoot`.
     */
    private fun simulateBrowserSaveConfig(
        baseLoader: ClassLoader,
        dashboard: Any,
        category: String,
        field: String,
        newValue: Any,
    ) {
        val customVarCls = baseLoader.loadClass("com.acmerobotics.dashboard.config.variable.CustomVariable")
        val configVarCls = baseLoader.loadClass("com.acmerobotics.dashboard.config.variable.ConfigVariable")
        val basicVarCls = baseLoader.loadClass("com.acmerobotics.dashboard.config.variable.BasicVariable")
        val constProvCls = baseLoader.loadClass("com.acmerobotics.dashboard.config.ConstantProvider")
        val valProvCls = baseLoader.loadClass("com.acmerobotics.dashboard.config.ValueProvider")

        val provider = constProvCls.getConstructor(Any::class.java).newInstance(newValue)
        val leafDiff = basicVarCls.getConstructor(valProvCls).newInstance(provider)

        val catDiff = customVarCls.getConstructor().newInstance()
        customVarCls.getMethod("putVariable", String::class.java, configVarCls).invoke(catDiff, field, leafDiff)

        val rootDiff = customVarCls.getConstructor().newInstance()
        customVarCls.getMethod("putVariable", String::class.java, configVarCls).invoke(rootDiff, category, catDiff)

        val consumerCls = baseLoader.loadClass("com.acmerobotics.dashboard.CustomVariableConsumer")
        val consumerProxy = java.lang.reflect.Proxy.newProxyInstance(
            baseLoader,
            arrayOf(consumerCls),
        ) { _, method, args ->
            if (method.name == "accept" && args != null && args.isNotEmpty()) {
                customVarCls.getMethod("update", configVarCls).invoke(args[0], rootDiff)
            }
            null
        }
        dashboard.javaClass.getMethod("withConfigRoot", consumerCls).invoke(dashboard, consumerProxy)
    }

    private val classArrayType: Class<*> = emptyArray<Class<*>>().javaClass

    private fun startDashboard(dashCls: Class<*>, vararg initialConfigClasses: Class<*>): Any {
        return requireNotNull(
            dashCls.getMethod("startForTest", classArrayType)
                .invoke(null, initialConfigClasses as Any),
        )
    }

    private fun setupBaseEnvironment(tmp: File): Pair<File, URLClassLoader> {
        val baseDir = File(tmp, "base-classes")
        compileJavaSources(baseDir, ftcDashboardMirrorSources() + baseAppSources())
        val baseLoader = URLClassLoader(arrayOf(baseDir.toURI().toURL()), this::class.java.classLoader)
        return baseDir to baseLoader
    }

    @Test
    fun `isAvailable handles absent classpath and lazy null FtcDashboard instance cleanly`(@TempDir tmp: File) {
        val adapter = FtcDashboardAdapter(opModeRefreshExecutor = syncExecutor)
        val ctx = allocateStubContext()

        // 1. Completely absent FTC Dashboard on classpath
        val emptyDir = File(tmp, "empty").apply { mkdirs() }
        val absentLoader = URLClassLoader(arrayOf(emptyDir.toURI().toURL()), null)
        assertFalse(adapter.isAvailable(absentLoader))
        val absentRes = adapter.onHotReload(
            DashboardRefreshContext(
                appContext = ctx,
                classLoader = absentLoader,
                manifest = sampleManifest(),
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                loadedClassesByName = emptyMap(),
                panelsClasses = emptyList(),
                pedroTunerClasses = emptyList(),
                ftcDashboardClasses = emptyList(),
            ),
        )
        assertEquals("FtcDashboard", absentRes.adapterName)
        assertEquals(0, absentRes.refreshedCount)
        adapter.onClear(ctx, absentLoader, listOf("org.firstinspires.ftc.teamcode"))

        // 2. FTC Dashboard on classpath, but FtcDashboard.getInstance() is still null (lazy init)
        val (_, baseLoader) = setupBaseEnvironment(tmp)
        baseLoader.use { loader ->
            assertTrue(adapter.isAvailable(loader))
            val lazyRes = adapter.onHotReload(
                DashboardRefreshContext(
                    appContext = ctx,
                    classLoader = loader,
                    manifest = sampleManifest(),
                    hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                    loadedClassesByName = emptyMap(),
                    panelsClasses = emptyList(),
                    pedroTunerClasses = emptyList(),
                    ftcDashboardClasses = emptyList(),
                ),
            )
            assertEquals(0, lazyRes.refreshedCount)
            assertTrue(lazyRes.details.orEmpty().contains("not initialized"))
            // onClear also no-ops gracefully while getInstance() == null
            adapter.onClear(ctx, loader, listOf("org.firstinspires.ftc.teamcode"))
        }
    }

    @Test
    fun `hot-reload rebinds @Config default and custom names, skips @Disabled, mutates NEW class, preserves externals, and rolls back on onClear`(@TempDir tmp: File) {
        val (baseDir, baseLoader) = setupBaseEnvironment(tmp)
        baseLoader.use { loader ->
            val dashCls = loader.loadClass("com.acmerobotics.dashboard.FtcDashboard")
            val customVarCls = loader.loadClass("com.acmerobotics.dashboard.config.variable.CustomVariable")
            val configVarCls = loader.loadClass("com.acmerobotics.dashboard.config.variable.ConfigVariable")
            val constProvCls = loader.loadClass("com.acmerobotics.dashboard.config.ConstantProvider")
            val valProvCls = loader.loadClass("com.acmerobotics.dashboard.config.ValueProvider")

            val baseDriveCls = loader.loadClass("org.firstinspires.ftc.teamcode.DriveConstants")
            val baseLiftCls = loader.loadClass("org.firstinspires.ftc.teamcode.LiftConstants")
            val baseNullCls = loader.loadClass("org.firstinspires.ftc.teamcode.NullFieldConfig")
            val basePidOnlyCls = loader.loadClass("org.firstinspires.ftc.teamcode.PidOnlyConfig")
            val basePinnedCls = loader.loadClass("org.firstinspires.ftc.teamcode.PinnedConfig")
            val extLibCls = loader.loadClass("com.acmerobotics.roadrunner.LibConfig")

            val dashboard = startDashboard(
                dashCls,
                baseDriveCls,
                baseLiftCls,
                baseNullCls,
                basePidOnlyCls,
                basePinnedCls,
                extLibCls,
            )

            // Populate FTC Dashboard 0.5/0.6 built-in "__hardware__" category and a manual external config var
            val root = dashCls.getMethod("getConfigRootForTest").invoke(dashboard)
            val hwTree = customVarCls.getConstructor().newInstance()
            customVarCls.getMethod("putVariable", String::class.java, configVarCls)
                .invoke(root, "__hardware__", hwTree)
            val manualProvider = constProvCls.getConstructor(Any::class.java).newInstance("manual-ok")
            dashCls.getMethod("addConfigVariable", String::class.java, String::class.java, valProvCls)
                .invoke(dashboard, "ManualExternal", "status", manualProvider)

            val adapter = FtcDashboardAdapter(opModeRefreshExecutor = syncExecutor)
            val ctx = allocateStubContext()
            assertTrue(adapter.isAvailable(loader))

            // Compile Gen 1 hot-reload classes:
            // - DriveConstants edited (kP = 2.5, new kD = 0.05, gains = {0.5, 0.6})
            // - LiftConstants renamed via @Config("RenamedLift")
            // - Brand-new FlashDashProbe added
            // - DisabledProbe marked @Disabled (must be skipped!)
            // - NullFieldConfig & PidOnlyConfig DELETED (must disappear!)
            // - PinnedConfig pinned in manifest (must stay untouched!)
            val gen1Dir = File(tmp, "gen1-classes")
            compileJavaSources(
                outputDir = gen1Dir,
                classpathDirs = listOf(baseDir),
                sources = mapOf(
                    "org.firstinspires.ftc.teamcode.DriveConstants" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class DriveConstants {
                            public static double kP = 2.5;
                            public static double kD = 0.05;
                            public static double[] gains = new double[]{0.5, 0.6};
                        }
                    """.trimIndent(),
                    "org.firstinspires.ftc.teamcode.LiftConstants" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config("RenamedLift")
                        public class LiftConstants {
                            public static int maxTicks = 2500;
                        }
                    """.trimIndent(),
                    "org.firstinspires.ftc.teamcode.FlashDashProbe" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class FlashDashProbe {
                            public static double probe = 1.25;
                            public static String label = "gen1";
                        }
                    """.trimIndent(),
                    "org.firstinspires.ftc.teamcode.DisabledProbe" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        import com.qualcomm.robotcore.eventloop.opmode.Disabled;
                        @Config
                        @Disabled
                        public class DisabledProbe {
                            public static double ignored = 99.0;
                        }
                    """.trimIndent(),
                ),
            )

            val gen1Loader = ChildFirstTestClassLoader(
                classesDir = gen1Dir,
                parent = loader,
                childFirstPrefixes = listOf("org.firstinspires.ftc.teamcode."),
            )
            gen1Loader.use { hot1 ->
                val hotDrive1 = hot1.loadClass("org.firstinspires.ftc.teamcode.DriveConstants")
                val hotLift1 = hot1.loadClass("org.firstinspires.ftc.teamcode.LiftConstants")
                val hotProbe1 = hot1.loadClass("org.firstinspires.ftc.teamcode.FlashDashProbe")
                val hotDisabled1 = hot1.loadClass("org.firstinspires.ftc.teamcode.DisabledProbe")

                val res1 = adapter.onHotReload(
                    DashboardRefreshContext(
                        appContext = ctx,
                        classLoader = hot1,
                        manifest = sampleManifest(
                            pinnedClasses = listOf("org.firstinspires.ftc.teamcode.PinnedConfig"),
                            ftcDashClasses = listOf(
                                hotDrive1.name,
                                hotLift1.name,
                                hotProbe1.name,
                                hotDisabled1.name,
                            ),
                        ),
                        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                        loadedClassesByName = mapOf(
                            hotDrive1.name to hotDrive1,
                            hotLift1.name to hotLift1,
                            hotProbe1.name to hotProbe1,
                            hotDisabled1.name to hotDisabled1,
                        ),
                        panelsClasses = emptyList(),
                        pedroTunerClasses = emptyList(),
                        ftcDashboardClasses = listOf(hotDrive1, hotLift1, hotProbe1, hotDisabled1),
                    ),
                )

                assertEquals("FtcDashboard", res1.adapterName)
                assertEquals(3, res1.refreshedCount)
                assertTrue(dashCls.getField("lockHeldDuringConsumer").getBoolean(dashboard))
                assertTrue(dashCls.getField("updateConfigCalls").getInt(dashboard) >= 1)
                assertEquals(1, dashCls.getField("listOpModesRuns").getInt(dashboard))

                // Verify exact live categories
                val categories1 = readConfigCategories(dashboard)
                assertEquals(
                    setOf(
                        "DriveConstants",
                        "RenamedLift",
                        "FlashDashProbe",
                        "PinnedConfig",
                        "LibConfig",
                        "__hardware__",
                        "ManualExternal",
                    ),
                    categories1,
                )
                assertFalse("CustomLift" in categories1)
                assertFalse("NullFieldConfig" in categories1)
                assertFalse("PidOnlyConfig" in categories1)
                assertFalse("DisabledProbe" in categories1)

                // Verify live values come from Gen 1 hot-loaded classes
                assertEquals(2.5, readBasicFieldValue(dashboard, "DriveConstants", "kP"))
                assertEquals(0.05, readBasicFieldValue(dashboard, "DriveConstants", "kD"))
                assertEquals(0.5, readNestedFieldValue(dashboard, "DriveConstants", "gains", "0"))
                assertEquals(2500, readBasicFieldValue(dashboard, "RenamedLift", "maxTicks"))
                assertEquals(1.25, readBasicFieldValue(dashboard, "FlashDashProbe", "probe"))
                assertEquals("gen1", readBasicFieldValue(dashboard, "FlashDashProbe", "label"))
                assertEquals(14.5, readBasicFieldValue(dashboard, "LibConfig", "trackWidth"))
                assertEquals(45.0, readBasicFieldValue(dashboard, "PinnedConfig", "persistedHeading"))
                assertEquals("manual-ok", readBasicFieldValue(dashboard, "ManualExternal", "status"))

                // LIVE MUTATION PROOF: Editing via browser SaveConfig mutates NEW hot-loaded class ONLY!
                simulateBrowserSaveConfig(loader, dashboard, "DriveConstants", "kP", 9.99)
                simulateBrowserSaveConfig(loader, dashboard, "FlashDashProbe", "probe", 42.0)

                assertEquals(9.99, hotDrive1.getField("kP").getDouble(null), 1e-9)
                assertEquals(1.0, baseDriveCls.getField("kP").getDouble(null), 1e-9)
                assertEquals(42.0, hotProbe1.getField("probe").getDouble(null), 1e-9)
            }

            // Perform onClear() rollback!
            val updateCallsBeforeClear = dashCls.getField("updateConfigCalls").getInt(dashboard)
            val listRunsBeforeClear = dashCls.getField("listOpModesRuns").getInt(dashboard)
            adapter.onClear(ctx, loader, listOf("org.firstinspires.ftc.teamcode"))

            assertTrue(dashCls.getField("updateConfigCalls").getInt(dashboard) > updateCallsBeforeClear)
            assertEquals(listRunsBeforeClear + 1, dashCls.getField("listOpModesRuns").getInt(dashboard))

            // Verify ALL original base-APK categories restored and hot categories evicted!
            val categoriesAfterClear = readConfigCategories(dashboard)
            assertEquals(
                setOf(
                    "DriveConstants",
                    "CustomLift",
                    "NullFieldConfig",
                    "PidOnlyConfig",
                    "PinnedConfig",
                    "LibConfig",
                    "__hardware__",
                    "ManualExternal",
                ),
                categoriesAfterClear,
            )
            assertEquals(1.0, readBasicFieldValue(dashboard, "DriveConstants", "kP"))
            assertNull(readBasicFieldValue(dashboard, "DriveConstants", "kD"))
            assertEquals(1000, readBasicFieldValue(dashboard, "CustomLift", "maxTicks"))
            assertEquals(1.5, readNestedFieldValue(dashboard, "PidOnlyConfig", "pid", "p"))

            // Mutating restored DriveConstants hits base-APK DriveConstants again!
            simulateBrowserSaveConfig(loader, dashboard, "DriveConstants", "kP", 3.33)
            assertEquals(3.33, baseDriveCls.getField("kP").getDouble(null), 1e-9)

            // Verify a subsequent hot-reload AFTER onClear() still cleanly swaps base categories!
            val gen2Dir = File(tmp, "gen2-after-clear")
            compileJavaSources(
                outputDir = gen2Dir,
                classpathDirs = listOf(baseDir),
                sources = mapOf(
                    "org.firstinspires.ftc.teamcode.AfterClearConfig" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class AfterClearConfig {
                            public static double fresh = 7.5;
                        }
                    """.trimIndent(),
                ),
            )
            ChildFirstTestClassLoader(
                classesDir = gen2Dir,
                parent = loader,
                childFirstPrefixes = listOf("org.firstinspires.ftc.teamcode."),
            ).use { hotAfterClear ->
                val freshCls = hotAfterClear.loadClass("org.firstinspires.ftc.teamcode.AfterClearConfig")
                val resAfterClear = adapter.onHotReload(
                    DashboardRefreshContext(
                        appContext = ctx,
                        classLoader = hotAfterClear,
                        manifest = sampleManifest(
                            pinnedClasses = listOf("org.firstinspires.ftc.teamcode.PinnedConfig"),
                            ftcDashClasses = listOf(freshCls.name),
                        ),
                        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                        loadedClassesByName = mapOf(freshCls.name to freshCls),
                        panelsClasses = emptyList(),
                        pedroTunerClasses = emptyList(),
                        ftcDashboardClasses = listOf(freshCls),
                    ),
                )
                assertEquals(1, resAfterClear.refreshedCount)
                val cats = readConfigCategories(dashboard)
                assertTrue("AfterClearConfig" in cats)
                assertFalse("DriveConstants" in cats)
                assertFalse("CustomLift" in cats)
                assertTrue("LibConfig" in cats)
            }

            dashCls.getMethod("stopForTest").invoke(null)
        }
    }

    @Test
    fun `shadowed external categories are restored when colliding team @Config is removed or cleared`(@TempDir tmp: File) {
        val (baseDir, baseLoader) = setupBaseEnvironment(tmp)
        baseLoader.use { loader ->
            val dashCls = loader.loadClass("com.acmerobotics.dashboard.FtcDashboard")
            val extLibCls = loader.loadClass("com.acmerobotics.roadrunner.LibConfig")
            val dashboard = startDashboard(dashCls, extLibCls)

            val adapter = FtcDashboardAdapter(opModeRefreshExecutor = syncExecutor)
            val ctx = allocateStubContext()

            // Gen 1: team adds @Config("LibConfig") colliding with external RoadRunner LibConfig
            val gen1Dir = File(tmp, "shadow-gen1")
            compileJavaSources(
                outputDir = gen1Dir,
                classpathDirs = listOf(baseDir),
                sources = mapOf(
                    "org.firstinspires.ftc.teamcode.ShadowLib" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config("LibConfig")
                        public class ShadowLib {
                            public static double overrideVal = 3.14;
                        }
                    """.trimIndent(),
                ),
            )
            ChildFirstTestClassLoader(
                classesDir = gen1Dir,
                parent = loader,
                childFirstPrefixes = listOf("org.firstinspires.ftc.teamcode."),
            ).use { hot1 ->
                val shadowCls = hot1.loadClass("org.firstinspires.ftc.teamcode.ShadowLib")
                adapter.onHotReload(
                    DashboardRefreshContext(
                        appContext = ctx,
                        classLoader = hot1,
                        manifest = sampleManifest(ftcDashClasses = listOf(shadowCls.name)),
                        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                        loadedClassesByName = mapOf(shadowCls.name to shadowCls),
                        panelsClasses = emptyList(),
                        pedroTunerClasses = emptyList(),
                        ftcDashboardClasses = listOf(shadowCls),
                    ),
                )
                assertEquals(3.14, readBasicFieldValue(dashboard, "LibConfig", "overrideVal"))
                assertNull(readBasicFieldValue(dashboard, "LibConfig", "trackWidth"))
            }

            // Gen 2: team deletes ShadowLib -> original external LibConfig must automatically return!
            val emptyGen2 = File(tmp, "shadow-gen2").apply { mkdirs() }
            ChildFirstTestClassLoader(
                classesDir = emptyGen2,
                parent = loader,
                childFirstPrefixes = listOf("org.firstinspires.ftc.teamcode."),
            ).use { hot2 ->
                adapter.onHotReload(
                    DashboardRefreshContext(
                        appContext = ctx,
                        classLoader = hot2,
                        manifest = sampleManifest(),
                        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                        loadedClassesByName = emptyMap(),
                        panelsClasses = emptyList(),
                        pedroTunerClasses = emptyList(),
                        ftcDashboardClasses = emptyList(),
                    ),
                )
                assertEquals(14.5, readBasicFieldValue(dashboard, "LibConfig", "trackWidth"))
                assertNull(readBasicFieldValue(dashboard, "LibConfig", "overrideVal"))
            }

            dashCls.getMethod("stopForTest").invoke(null)
        }
    }

    @Test
    fun `broken @Config class and reserved category names are isolated without failing valid configs`(@TempDir tmp: File) {
        val (baseDir, baseLoader) = setupBaseEnvironment(tmp)
        baseLoader.use { loader ->
            val dashCls = loader.loadClass("com.acmerobotics.dashboard.FtcDashboard")
            val dashboard = startDashboard(dashCls)

            val warnings = AtomicInteger(0)
            val adapter = FtcDashboardAdapter(
                opModeRefreshExecutor = syncExecutor,
                logWarn = { _, _ -> warnings.incrementAndGet() },
            )
            val ctx = allocateStubContext()

            val genDir = File(tmp, "fault-gen")
            compileJavaSources(
                outputDir = genDir,
                classpathDirs = listOf(baseDir),
                sources = mapOf(
                    "org.firstinspires.ftc.teamcode.ExplodingConfig" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class ExplodingConfig {
                            public static Object broken = explode();
                            private static Object explode() { throw new IllegalStateException("boom"); }
                        }
                    """.trimIndent(),
                    "org.firstinspires.ftc.teamcode.ReservedNameConfig" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config("__type")
                        public class ReservedNameConfig {
                            public static double x = 1.0;
                        }
                    """.trimIndent(),
                    "org.firstinspires.ftc.teamcode.HealthyConfig" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class HealthyConfig {
                            public static double ok = 8.5;
                        }
                    """.trimIndent(),
                ),
            )

            ChildFirstTestClassLoader(
                classesDir = genDir,
                parent = loader,
                childFirstPrefixes = listOf("org.firstinspires.ftc.teamcode."),
            ).use { hot ->
                val exploding = Class.forName("org.firstinspires.ftc.teamcode.ExplodingConfig", false, hot)
                val reserved = Class.forName("org.firstinspires.ftc.teamcode.ReservedNameConfig", false, hot)
                val healthy = Class.forName("org.firstinspires.ftc.teamcode.HealthyConfig", false, hot)

                val result = adapter.onHotReload(
                    DashboardRefreshContext(
                        appContext = ctx,
                        classLoader = hot,
                        manifest = sampleManifest(ftcDashClasses = listOf(exploding.name, reserved.name, healthy.name)),
                        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                        loadedClassesByName = mapOf(
                            exploding.name to exploding,
                            reserved.name to reserved,
                            healthy.name to healthy,
                        ),
                        panelsClasses = emptyList(),
                        pedroTunerClasses = emptyList(),
                        ftcDashboardClasses = listOf(exploding, reserved, healthy),
                    ),
                )

                assertEquals(1, result.refreshedCount)
                assertTrue(warnings.get() >= 1)
                assertEquals(setOf("HealthyConfig"), readConfigCategories(dashboard))
                assertEquals(8.5, readBasicFieldValue(dashboard, "HealthyConfig", "ok"))
            }

            dashCls.getMethod("stopForTest").invoke(null)
        }
    }

    @Test
    fun `zero ClassLoader leak after subsequent hot-reload and after onClear`(@TempDir tmp: File) {
        val (baseDir, baseLoader) = setupBaseEnvironment(tmp)
        baseLoader.use { loader ->
            val dashCls = loader.loadClass("com.acmerobotics.dashboard.FtcDashboard")
            val baseDriveCls = loader.loadClass("org.firstinspires.ftc.teamcode.DriveConstants")
            val dashboard = startDashboard(dashCls, baseDriveCls)

            val adapter = FtcDashboardAdapter(opModeRefreshExecutor = syncExecutor)
            val ctx = allocateStubContext()

            val gen1Dir = File(tmp, "leak-gen1")
            compileJavaSources(
                outputDir = gen1Dir,
                classpathDirs = listOf(baseDir),
                sources = mapOf(
                    "org.firstinspires.ftc.teamcode.DriveConstants" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class DriveConstants {
                            public static double kP = 11.0;
                        }
                    """.trimIndent(),
                    "org.firstinspires.ftc.teamcode.EphemeralGen1" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class EphemeralGen1 {
                            public static int gen = 1;
                        }
                    """.trimIndent(),
                ),
            )

            val gen2Dir = File(tmp, "leak-gen2")
            compileJavaSources(
                outputDir = gen2Dir,
                classpathDirs = listOf(baseDir),
                sources = mapOf(
                    "org.firstinspires.ftc.teamcode.DriveConstants" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class DriveConstants {
                            public static double kP = 22.0;
                        }
                    """.trimIndent(),
                ),
            )

            // Apply Gen 1 in a dedicated non-inline method frame so no stack slot retains hot1
            val gen1WeakRef = applyGenInIsolatedFrame(
                adapter = adapter,
                ctx = ctx,
                dashboard = dashboard,
                baseLoader = loader,
                genDir = gen1Dir,
                classNames = listOf(
                    "org.firstinspires.ftc.teamcode.DriveConstants",
                    "org.firstinspires.ftc.teamcode.EphemeralGen1",
                ),
                expectedCount = 2,
                expectedKp = 11.0,
            )

            // Apply Gen 2 — MUST evict all Gen 1 references from configRoot AND adapter state!
            val gen2WeakRef = applyGenInIsolatedFrame(
                adapter = adapter,
                ctx = ctx,
                dashboard = dashboard,
                baseLoader = loader,
                genDir = gen2Dir,
                classNames = listOf("org.firstinspires.ftc.teamcode.DriveConstants"),
                expectedCount = 1,
                expectedKp = 22.0,
            )
            assertFalse("EphemeralGen1" in readConfigCategories(dashboard))

            // Force GC and verify Gen 1 ClassLoader was completely collected!
            assertTrue(
                awaitGcCollection(gen1WeakRef),
                "Gen 1 ClassLoader was leaked by FtcDashboardAdapter or configRoot after Gen 2 reload!",
            )

            // Now run onClear() — MUST evict all Gen 2 references too!
            adapter.onClear(ctx, loader, listOf("org.firstinspires.ftc.teamcode"))
            assertEquals(1.0, readBasicFieldValue(dashboard, "DriveConstants", "kP"))

            assertTrue(
                awaitGcCollection(gen2WeakRef),
                "Gen 2 ClassLoader was leaked by FtcDashboardAdapter or configRoot after onClear()!",
            )

            dashCls.getMethod("stopForTest").invoke(null)
        }
    }

    private fun applyGenInIsolatedFrame(
        adapter: FtcDashboardAdapter,
        ctx: Context,
        dashboard: Any,
        baseLoader: ClassLoader,
        genDir: File,
        classNames: List<String>,
        expectedCount: Int,
        expectedKp: Double,
    ): WeakReference<ClassLoader> {
        val hotLoader = ChildFirstTestClassLoader(
            classesDir = genDir,
            parent = baseLoader,
            childFirstPrefixes = listOf("org.firstinspires.ftc.teamcode."),
        )
        val loaded = classNames.map { hotLoader.loadClass(it) }
        val result = adapter.onHotReload(
            DashboardRefreshContext(
                appContext = ctx,
                classLoader = hotLoader,
                manifest = sampleManifest(ftcDashClasses = classNames),
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                loadedClassesByName = loaded.associateBy { it.name },
                panelsClasses = emptyList(),
                pedroTunerClasses = emptyList(),
                ftcDashboardClasses = loaded,
            ),
        )
        assertEquals(expectedCount, result.refreshedCount)
        assertEquals(expectedKp, readBasicFieldValue(dashboard, "DriveConstants", "kP"))
        hotLoader.close()
        return WeakReference<ClassLoader>(hotLoader)
    }

    @Test
    fun `re-snapshots cleanly if FtcDashboard singleton instance is restarted`(@TempDir tmp: File) {
        val (baseDir, baseLoader) = setupBaseEnvironment(tmp)
        baseLoader.use { loader ->
            val dashCls = loader.loadClass("com.acmerobotics.dashboard.FtcDashboard")
            val baseDriveCls = loader.loadClass("org.firstinspires.ftc.teamcode.DriveConstants")
            val adapter = FtcDashboardAdapter(opModeRefreshExecutor = syncExecutor)
            val ctx = allocateStubContext()

            val genDir = File(tmp, "restart-gen")
            compileJavaSources(
                outputDir = genDir,
                classpathDirs = listOf(baseDir),
                sources = mapOf(
                    "org.firstinspires.ftc.teamcode.ProbeRestart" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class ProbeRestart {
                            public static double v = 9.0;
                        }
                    """.trimIndent(),
                ),
            )

            // First FtcDashboard lifecycle
            val dash1 = startDashboard(dashCls, baseDriveCls)
            ChildFirstTestClassLoader(
                classesDir = genDir,
                parent = loader,
                childFirstPrefixes = listOf("org.firstinspires.ftc.teamcode."),
            ).use { hot ->
                val probe = hot.loadClass("org.firstinspires.ftc.teamcode.ProbeRestart")
                adapter.onHotReload(
                    DashboardRefreshContext(
                        appContext = ctx,
                        classLoader = hot,
                        manifest = sampleManifest(ftcDashClasses = listOf(probe.name)),
                        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                        loadedClassesByName = mapOf(probe.name to probe),
                        panelsClasses = emptyList(),
                        pedroTunerClasses = emptyList(),
                        ftcDashboardClasses = listOf(probe),
                    ),
                )
                assertEquals(setOf("ProbeRestart"), readConfigCategories(dash1))
            }

            // Simulate FtcDashboard stop + restart (brand-new singleton instance!)
            dashCls.getMethod("stopForTest").invoke(null)
            val dash2 = startDashboard(dashCls, baseDriveCls)

            ChildFirstTestClassLoader(
                classesDir = genDir,
                parent = loader,
                childFirstPrefixes = listOf("org.firstinspires.ftc.teamcode."),
            ).use { hot2 ->
                val probe2 = hot2.loadClass("org.firstinspires.ftc.teamcode.ProbeRestart")
                adapter.onHotReload(
                    DashboardRefreshContext(
                        appContext = ctx,
                        classLoader = hot2,
                        manifest = sampleManifest(ftcDashClasses = listOf(probe2.name)),
                        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                        loadedClassesByName = mapOf(probe2.name to probe2),
                        panelsClasses = emptyList(),
                        pedroTunerClasses = emptyList(),
                        ftcDashboardClasses = listOf(probe2),
                    ),
                )
                assertEquals(setOf("ProbeRestart"), readConfigCategories(dash2))
            }

            // Clearing on dash2 restores dash2's snapshotted baseDriveCls!
            adapter.onClear(ctx, loader, listOf("org.firstinspires.ftc.teamcode"))
            assertEquals(setOf("DriveConstants"), readConfigCategories(dash2))
            assertNotNull(readBasicFieldValue(dash2, "DriveConstants", "kP"))

            dashCls.getMethod("stopForTest").invoke(null)
        }
    }

    @Test
    fun `concurrent withConfigRoot WebSocket edits and onHotReload stay thread-safe`(@TempDir tmp: File) {
        val (baseDir, baseLoader) = setupBaseEnvironment(tmp)
        baseLoader.use { loader ->
            val dashCls = loader.loadClass("com.acmerobotics.dashboard.FtcDashboard")
            val baseDriveCls = loader.loadClass("org.firstinspires.ftc.teamcode.DriveConstants")
            val extLibCls = loader.loadClass("com.acmerobotics.roadrunner.LibConfig")
            val dashboard = startDashboard(dashCls, baseDriveCls, extLibCls)

            val adapter = FtcDashboardAdapter(opModeRefreshExecutor = syncExecutor)
            val ctx = allocateStubContext()

            val genDir = File(tmp, "concurrent-gen")
            compileJavaSources(
                outputDir = genDir,
                classpathDirs = listOf(baseDir),
                sources = mapOf(
                    "org.firstinspires.ftc.teamcode.DriveConstants" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        @Config
                        public class DriveConstants {
                            public static double kP = 5.0;
                        }
                    """.trimIndent(),
                ),
            )

            val running = AtomicBoolean(true)
            val failure = AtomicInteger(0)
            val readerThread = Thread {
                while (running.get()) {
                    try {
                        // Simulate concurrent WebSocket SaveConfig on external category under configRoot lock
                        simulateBrowserSaveConfig(loader, dashboard, "LibConfig", "trackWidth", 15.0)
                    } catch (_: Throwable) {
                        failure.incrementAndGet()
                    }
                }
            }
            readerThread.start()

            try {
                repeat(20) {
                    ChildFirstTestClassLoader(
                        classesDir = genDir,
                        parent = loader,
                        childFirstPrefixes = listOf("org.firstinspires.ftc.teamcode."),
                    ).use { hot ->
                        val d = hot.loadClass("org.firstinspires.ftc.teamcode.DriveConstants")
                        val res = adapter.onHotReload(
                            DashboardRefreshContext(
                                appContext = ctx,
                                classLoader = hot,
                                manifest = sampleManifest(ftcDashClasses = listOf(d.name)),
                                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                                loadedClassesByName = mapOf(d.name to d),
                                panelsClasses = emptyList(),
                                pedroTunerClasses = emptyList(),
                                ftcDashboardClasses = listOf(d),
                            ),
                        )
                        assertEquals(1, res.refreshedCount)
                    }
                }
            } finally {
                running.set(false)
                readerThread.join(5_000L)
            }

            assertEquals(0, failure.get(), "Concurrent WebSocket edits threw during hot-reload")
            assertEquals(15.0, readBasicFieldValue(dashboard, "LibConfig", "trackWidth"))

            dashCls.getMethod("stopForTest").invoke(null)
        }
    }

    @Test
    fun `API 26+ ChildFirstFilterClassLoader parent unwraps cleanly for Pass 2 and 3 base lookup and hits handle cache`(@TempDir tmp: File) {
        val baseDir = File(tmp, "api26-base-classes")
        val sources = ftcDashboardMirrorSources() + baseAppSources() + mapOf(
            "org.firstinspires.ftc.teamcode.CustomPidOnly" to """
                package org.firstinspires.ftc.teamcode;
                import com.acmerobotics.dashboard.config.Config;
                import com.external.sdk.FakePid;
                @Config("OldPidCustom")
                public class CustomPidOnly {
                    public static FakePid pid = new FakePid(1.5);
                }
            """.trimIndent(),
        )
        compileJavaSources(baseDir, sources)

        URLClassLoader(arrayOf(baseDir.toURI().toURL()), this::class.java.classLoader).use { baseLoader ->
            val dashCls = baseLoader.loadClass("com.acmerobotics.dashboard.FtcDashboard")
            val baseCustomPidCls = baseLoader.loadClass("org.firstinspires.ftc.teamcode.CustomPidOnly")
            val baseNullCls = baseLoader.loadClass("org.firstinspires.ftc.teamcode.NullFieldConfig")
            val extLibCls = baseLoader.loadClass("com.acmerobotics.roadrunner.LibConfig")
            val dashboard = startDashboard(dashCls, baseCustomPidCls, baseNullCls, extLibCls)

            val adapter = FtcDashboardAdapter(opModeRefreshExecutor = syncExecutor)
            val ctx = allocateStubContext()

            // Initial availability probe populates handle cache on baseLoader (probe count == 1).
            assertTrue(adapter.isAvailable(baseLoader))
            assertEquals(1, adapter.handleProbeCount.get())

            // Compile Gen 1: rename CustomPidOnly ("OldPidCustom" -> "NewPidCustom") and delete NullFieldConfig.
            val gen1Dir = File(tmp, "api26-gen1")
            compileJavaSources(
                outputDir = gen1Dir,
                classpathDirs = listOf(baseDir),
                sources = mapOf(
                    "org.firstinspires.ftc.teamcode.CustomPidOnly" to """
                        package org.firstinspires.ftc.teamcode;
                        import com.acmerobotics.dashboard.config.Config;
                        import com.external.sdk.FakePid;
                        @Config("NewPidCustom")
                        public class CustomPidOnly {
                            public static FakePid pid = new FakePid(9.5);
                        }
                    """.trimIndent(),
                ),
            )

            // Mirror Android API 26+ InMemoryDexClassLoader(buffers, ChildFirstFilterClassLoader(baseLoader)):
            // ChildFirstFilterClassLoader intercepts CustomPidOnly & NullFieldConfig (throws CNFE!).
            val filterParent = ChildFirstFilterClassLoader(
                parent = baseLoader,
                hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                childDefinedClasses = setOf(
                    "org.firstinspires.ftc.teamcode.CustomPidOnly",
                    "org.firstinspires.ftc.teamcode.NullFieldConfig",
                ),
            )

            URLClassLoader(arrayOf(gen1Dir.toURI().toURL()), filterParent).use { api26HotLoader ->
                val hotPidCls = api26HotLoader.loadClass("org.firstinspires.ftc.teamcode.CustomPidOnly")
                assertTrue(hotPidCls !== baseCustomPidCls, "Expected child-first class under ChildFirstFilterClassLoader")

                val res = adapter.onHotReload(
                    DashboardRefreshContext(
                        appContext = ctx,
                        classLoader = api26HotLoader,
                        manifest = sampleManifest(ftcDashClasses = listOf(hotPidCls.name)),
                        hotReloadPackages = listOf("org.firstinspires.ftc.teamcode"),
                        loadedClassesByName = mapOf(hotPidCls.name to hotPidCls),
                        panelsClasses = emptyList(),
                        pedroTunerClasses = emptyList(),
                        ftcDashboardClasses = listOf(hotPidCls),
                    ),
                )

                assertEquals(1, res.refreshedCount)
                // Handle cache MUST hit across the 2-hop chain (api26HotLoader -> filterParent -> baseLoader)!
                assertEquals(1, adapter.handleProbeCount.get())

                // Pass 2 unwrapped filterParent -> found base CustomPidOnly ("OldPidCustom") & evicted it!
                // Pass 3 unwrapped filterParent -> found base NullFieldConfig & evicted it!
                val categories = readConfigCategories(dashboard)
                assertEquals(setOf("NewPidCustom", "LibConfig"), categories)
                assertEquals(9.5, readNestedFieldValue(dashboard, "NewPidCustom", "pid", "p"))
            }

            // onClear must restore BOTH Pass 2 ("OldPidCustom") and Pass 3 ("NullFieldConfig") base configs
            // while still hitting the handle cache (probe count stays 1)!
            adapter.onClear(ctx, baseLoader, listOf("org.firstinspires.ftc.teamcode"))
            assertEquals(1, adapter.handleProbeCount.get())
            assertEquals(setOf("OldPidCustom", "NullFieldConfig", "LibConfig"), readConfigCategories(dashboard))
            assertEquals(1.5, readNestedFieldValue(dashboard, "OldPidCustom", "pid", "p"))

            dashCls.getMethod("stopForTest").invoke(null)
        }
    }

    private fun awaitGcCollection(ref: WeakReference<ClassLoader>): Boolean {
        repeat(40) {
            if (ref.get() == null) return true
            System.gc()
            Thread.sleep(25L)
        }
        return ref.get() == null
    }
}
