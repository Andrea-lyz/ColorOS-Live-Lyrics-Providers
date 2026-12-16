/*
 * Copyright 2026 Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.hook102

import io.github.andrealtb.coloroslyrics.provider.core.config.ProviderId
import io.github.andrealtb.coloroslyrics.provider.core.diagnostics.DiagnosticEvent
import io.github.andrealtb.coloroslyrics.provider.core.diagnostics.StructuredDiagnostics
import io.github.andrealtb.coloroslyrics.provider.core.mode.RuntimeModeResolver
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Base class for the single libxposed API 102 entry of each v4.1 Provider.
 *
 * Responsibilities:
 * 1. mark the module active on load and emit MODULE_LOADED to logcat plus the framework log;
 * 2. gate by package and process, then hook Application.attach for a one-time in-process
 *    bootstrap on the first accepted package;
 * 3. detach before any business hook is installed when the process can host none of the
 *    [processPolicy] packages, while skipping non-target packages loaded inside an eligible host
 *    process without detaching.
 *
 * Subclasses must keep a public no-argument constructor and be listed as the only line of the
 * module's META-INF/xposed/java_init.list.
 */
abstract class ProviderModuleEntry : XposedModule() {

    protected abstract val providerId: ProviderId

    /** Structured log component field, for example "provider/salt". */
    protected abstract val diagnosticsComponent: String

    protected abstract val processPolicy: ProviderProcessPolicy

    protected abstract fun createHookInstaller(): ProviderHookInstaller

    private val frameworkSink by lazy { FrameworkLogSink(this) }
    private val runtime by lazy { Api102HookRuntime(this, providerId.configKey) }
    private val bootstrap by lazy {
        ProviderApplicationBootstrap(
            entry = this,
            runtime = runtime,
            providerId = providerId,
            diagnosticsComponent = diagnosticsComponent,
            frameworkSink = frameworkSink,
            installer = createHookInstaller()
        )
    }

    @Volatile
    internal var loadedProcessName: String = ""

    /** Set once the first add-on package skipped in a retained process has been logged at INFO. */
    private val retainedSkipLogged = AtomicBoolean(false)

    final override fun onModuleLoaded(param: XposedModuleInterface.ModuleLoadedParam) {
        RuntimeModeResolver.notifyXposedHookActive()
        loadedProcessName = param.processName
        runCatching {
            io.github.andrealtb.coloroslyrics.provider.runtimediagnostics.ProviderRuntimeDiagnostics.initialize(
                moduleApplicationInfo.packageName, param.processName,
                io.github.andrealtb.coloroslyrics.provider.core.diagnostics.ProviderBuildIdentity.describe(javaClass),
                "$frameworkName / $frameworkVersion ($frameworkVersionCode)", apiVersion, frameworkProperties)
        }
        StructuredDiagnostics.addSink(frameworkSink)
        StructuredDiagnostics.logInfo(
            DiagnosticEvent(
                component = diagnosticsComponent,
                area = "bootstrap",
                event = "MODULE_LOADED",
                process = param.processName,
                reason = "framework=${frameworkName} api=${apiVersion} buildId=" +
                    io.github.andrealtb.coloroslyrics.provider.core.diagnostics.ProviderBuildIdentity.describe(javaClass)
            )
        )
    }

    final override fun onPackageReady(param: XposedModuleInterface.PackageReadyParam) {
        val packageName = param.packageName
        val processName = resolveCurrentProcessName().ifBlank { loadedProcessName }
        if (!processPolicy.accepts(packageName, processName)) {
            val shouldDetach = shouldDetachProcess(processName)
            val skipped = DiagnosticEvent(
                component = diagnosticsComponent,
                area = "bootstrap",
                event = "PROCESS_SKIPPED",
                process = processName.ifBlank { packageName },
                reason = "policy=${processPolicy.describe(packageName, processName)} package=$packageName detach=$shouldDetach"
            )
            // A retained host process keeps receiving a callback for every add-on package it
            // loads (OEM plugins, WebView, GMS modules). The first one stays at INFO as evidence
            // for plugin-before-host ordering; later ones only appear with debug enabled.
            if (shouldDetach || retainedSkipLogged.compareAndSet(false, true)) {
                StructuredDiagnostics.logInfo(skipped)
            } else {
                StructuredDiagnostics.logDebug(skipped)
            }
            if (shouldDetach) {
                detachFromProcess()
            }
            return
        }
        StructuredDiagnostics.logInfo(
            DiagnosticEvent(
                component = diagnosticsComponent,
                area = "bootstrap",
                event = "PROCESS_ACCEPTED",
                process = processName,
                reason = "policy=${processPolicy.describe(packageName, processName)} package=$packageName"
            )
        )
        scheduleBootstrap(param, processName)
    }

    /**
     * Stateless on purpose: the answer depends only on the policy and the process name, so the
     * order in which host and add-on package callbacks race on different threads cannot change it.
     */
    private fun shouldDetachProcess(processName: String): Boolean =
        processName.isNotBlank() && !processPolicy.acceptsProcess(processName)

    /** Overridable test seam for process name resolution in JVM/Robolectric unit tests. */
    internal open fun resolveCurrentProcessName(): String = ProviderProcessNames.currentProcessName()

    /** Overridable test seam so JVM unit tests can verify detach decisions without native LSPosed runtime. */
    internal open fun detachFromProcess() {
        runCatching { detach() }
    }

    /** Overridable test seam so JVM unit tests can observe bootstrap scheduling without native hooking. */
    internal open fun scheduleBootstrap(
        param: XposedModuleInterface.PackageReadyParam,
        processName: String
    ) {
        bootstrap.schedule(param, processName)
    }
}

/** Installs all business hooks for one accepted host process. */
fun interface ProviderHookInstaller {
    fun install(context: ProviderHookContext)
}
