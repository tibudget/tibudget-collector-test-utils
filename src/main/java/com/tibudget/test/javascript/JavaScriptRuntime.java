package com.tibudget.test.javascript;

import com.dokar.quickjs.QuickJs;
import com.dokar.quickjs.QuickJs_jniKt;
import com.dokar.quickjs.binding.AsyncFunctionBinding;
import com.dokar.quickjs.binding.FunctionBinding;
import kotlin.Unit;
import kotlin.ResultKt;
import kotlin.coroutines.Continuation;
import kotlin.coroutines.CoroutineContext;
import kotlin.coroutines.intrinsics.IntrinsicsKt;
import kotlinx.coroutines.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Keeps QuickJS JNI access on one daemon thread, using the published SDK and its bundled DOM parser.
 */
final class JavaScriptRuntime implements AutoCloseable {
    private final ExecutorCoroutineDispatcher dispatcher = ExecutorsKt.from(Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "tibu-javascript");
        thread.setDaemon(true);
        return thread;
    }));
    private final QuickJs engine;
    private final Map<Long, String> responses = new HashMap<>();

    JavaScriptRuntime(JavaScriptHostBridge bridge, AtomicBoolean stopRequested) throws Exception {
        engine = onThread(() -> {
            QuickJs runtime = QuickJs.Companion.create(dispatcher);
            runtime.setMemoryLimit(64L * 1024 * 1024);
            runtime.setMaxStackSize(512L * 1024);
            // quickjs-kt 1.0.5 retains string arguments passed to an async promise resolver.
            // Resolve with null, then transfer the response through a synchronous return value.
            runtime.defineBinding("__tibuHostCallStart", (AsyncFunctionBinding<Object>) (args, continuation) -> {
                if (args.length != 2 || !(args[0] instanceof Number id) || !(args[1] instanceof String request)) {
                    throw new IllegalArgumentException("Invalid collector provider call");
                }
                Continuation<String> completed = new Continuation<>() {
                    @Override
                    public CoroutineContext getContext() {
                        return continuation.getContext();
                    }

                    @Override
                    public void resumeWith(Object result) {
                        try {
                            ResultKt.throwOnFailure(result);
                            responses.put(id.longValue(), (String) result);
                            continuation.resumeWith(null);
                        } catch (Throwable failure) {
                            continuation.resumeWith(ResultKt.createFailure(failure));
                        }
                    }
                };
                Object result = bridge.call(request, completed);
                if (result == IntrinsicsKt.getCOROUTINE_SUSPENDED()) return result;
                responses.put(id.longValue(), (String) result);
                return null;
            });
            runtime.defineBinding("__tibuHostCallResult", (FunctionBinding<String>) args -> {
                if (args.length != 1 || !(args[0] instanceof Number id)) {
                    throw new IllegalArgumentException("Invalid collector response reference");
                }
                String response = responses.remove(id.longValue());
                if (response == null) throw new IllegalStateException("Collector response is unavailable");
                return response;
            });
            runtime.defineBinding("__tibuShouldStop", (FunctionBinding<Boolean>) args -> stopRequested.get());
            return runtime;
        });
        try {
            evaluate("""
                    {
                      let nextCall = 0;
                      globalThis.__tibuHostCall = async request => {
                        const id = ++nextCall;
                        await __tibuHostCallStart(id, request);
                        return __tibuHostCallResult(id);
                      };
                    }
                    """, "tibu-host-bridge.js", false);
            evaluate(resource("tibu-collector-sdk.js"), "tibu-collector-sdk.js", false);
            addModule("tibu", """
                    const errors = globalThis.__tibuRuntime.errors;
                    export const CollectError = errors.CollectError;
                    export const AccessDeny = errors.AccessDeny;
                    export const ConnectionFailure = errors.ConnectionFailure;
                    export const TemporaryUnavailable = errors.TemporaryUnavailable;
                    export const ParameterError = errors.ParameterError;
                    const utilities = globalThis.__tibuRuntime.utilities;
                    export const SDK_VERSION = globalThis.__tibuRuntime.SDK_VERSION;
                    export const CollectorUtils = utilities.CollectorUtils;
                    export const NextJSUtils = utilities.NextJSUtils;
                    export const DOMParser = utilities.DOMParser;
                    export const parseHTML = utilities.parseHTML;
                    // Keep the helper imports supported by earlier simulator versions.
                    export const md5 = CollectorUtils.md5.bind(CollectorUtils);
                    export const hash = CollectorUtils.hash.bind(CollectorUtils);
                    export const nameUUIDFromString = CollectorUtils.nameUUIDFromString.bind(CollectorUtils);
                    export const maskEmail = CollectorUtils.maskEmail.bind(CollectorUtils);
                    export const encodeForm = CollectorUtils.encodeForm.bind(CollectorUtils);
                    """);
            // Keep existing collectors working while new collectors import the DOM exports from tibu.
            addModule("linkedom", """
                    export const DOMParser = globalThis.__tibuRuntime.utilities.DOMParser;
                    export const parseHTML = globalThis.__tibuRuntime.utilities.parseHTML;
                    """);
        } catch (Exception | Error failure) {
            close();
            throw failure;
        }
    }

    /**
     * Evaluates source directly: this QuickJS binding cannot safely reload imported module bytecode.
     * An explicit nullable Kotlin type also accepts side-effect-only scripts that return undefined.
     */
    Object evaluate(String source, String filename, boolean module) throws InterruptedException {
        return BuildersKt.runBlocking(dispatcher, (scope, continuation) -> {
            try {
                return QuickJs_jniKt.evaluate(engine, source, kotlin.jvm.internal.Reflection.nullableTypeOf(Object.class), filename, module, continuation);
            } catch (com.dokar.quickjs.QuickJsException failure) {
                throw new IllegalStateException("JavaScript execution failed", failure);
            }
        });
    }

    private void addModule(String name, String source) throws Exception {
        onThread(() -> {
            engine.addModule(name, source);
            return Unit.INSTANCE;
        });
    }

    private <T> T onThread(java.util.concurrent.Callable<T> operation) throws Exception {
        return BuildersKt.runBlocking(dispatcher, (scope, continuation) -> {
            try {
                return operation.call();
            } catch (Exception failure) {
                throw new IllegalStateException("JavaScript runtime operation failed", failure);
            }
        });
    }

    private static String resource(String name) throws IOException {
        try (var stream = Objects.requireNonNull(JavaScriptRuntime.class.getResourceAsStream("/javascript/" + name), "Missing JavaScript runtime resource")) {
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Override
    public void close() {
        try {
            onThread(() -> {
                engine.close();
                responses.clear();
                return Unit.INSTANCE;
            });
        } catch (Exception failure) {
            throw new IllegalStateException("Cannot close JavaScript runtime", failure);
        } finally {
            dispatcher.close();
        }
    }
}
