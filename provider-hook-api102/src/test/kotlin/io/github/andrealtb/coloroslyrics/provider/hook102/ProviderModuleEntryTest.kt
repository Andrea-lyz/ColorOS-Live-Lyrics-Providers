/*
 * Copyright 2026 Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.hook102

import android.content.pm.ApplicationInfo
import io.github.andrealtb.coloroslyrics.provider.core.config.ProviderId
import io.github.andrealtb.coloroslyrics.provider.core.diagnostics.DiagnosticSink
import io.github.andrealtb.coloroslyrics.provider.core.diagnostics.StructuredDiagnostics
import io.github.libxposed.api.XposedModuleInterface
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ProviderModuleEntryTest {

    private class FakeProviderModuleEntry(
        override val processPolicy: ProviderProcessPolicy,
        var currentProcessName: String,
        override val providerId: ProviderId = ProviderId.NETEASE,
        override val diagnosticsComponent: String = "provider/netease"
    ) : ProviderModuleEntry() {
        val detachCount = AtomicInteger(0)
        val scheduledPackages = CopyOnWriteArrayList<Pair<String, String>>()

        override fun createHookInstaller(): ProviderHookInstaller = ProviderHookInstaller { }

        override fun resolveCurrentProcessName(): String = currentProcessName

        override fun detachFromProcess() {
            detachCount.incrementAndGet()
        }

        override fun scheduleBootstrap(
            param: XposedModuleInterface.PackageReadyParam,
            processName: String
        ) {
            scheduledPackages.add(param.packageName to processName)
        }
    }

    private fun neteaseLikePolicy(): ProviderProcessPolicy = object : ProviderProcessPolicy {
        override val packages: Set<String> = setOf("com.netease.cloudmusic")

        override fun accepts(packageName: String, processName: String): Boolean =
            packageName == "com.netease.cloudmusic" &&
                (processName == "com.netease.cloudmusic" || processName == "com.netease.cloudmusic:play")

        override fun describe(packageName: String, processName: String): String =
            if (accepts(packageName, processName)) "official_append" else "rejected"
    }

    private fun readyParam(packageName: String): XposedModuleInterface.PackageReadyParam =
        Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(XposedModuleInterface.PackageReadyParam::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getPackageName" -> packageName
                "getClassLoader", "getDefaultClassLoader" -> javaClass.classLoader
                "getApplicationInfo" -> ApplicationInfo()
                "isFirstPackage" -> true
                else -> null
            }
        } as XposedModuleInterface.PackageReadyParam

    private fun withRecordedDiagnostics(block: (List<String>) -> Unit) {
        val messages = CopyOnWriteArrayList<String>()
        StructuredDiagnostics.configure(
            false,
            listOf(object : DiagnosticSink {
                override fun log(level: Int, tag: String, message: String, throwable: Throwable?) {
                    messages += message
                }
            })
        )
        try {
            block(messages)
        } finally {
            StructuredDiagnostics.configure(false)
        }
    }

    @Test
    fun pluginPackageBeforeHostInEligibleProcessDoesNotDetach() = withRecordedDiagnostics { messages ->
        val entry = FakeProviderModuleEntry(
            processPolicy = neteaseLikePolicy(),
            currentProcessName = "com.netease.cloudmusic"
        )

        entry.onPackageReady(readyParam("com.globaldrag.dragplugin"))

        assertEquals(0, entry.detachCount.get())
        assertTrue(entry.scheduledPackages.isEmpty())
        assertTrue(
            messages.any {
                "event=PROCESS_SKIPPED" in it &&
                    "package=com.globaldrag.dragplugin" in it &&
                    "detach=false" in it
            }
        )

        entry.onPackageReady(readyParam("com.netease.cloudmusic"))

        assertEquals(0, entry.detachCount.get())
        assertEquals(listOf("com.netease.cloudmusic" to "com.netease.cloudmusic"), entry.scheduledPackages)
        assertTrue(
            messages.any {
                "event=PROCESS_ACCEPTED" in it &&
                    "package=com.netease.cloudmusic" in it
            }
        )
    }

    @Test
    fun pluginPackageAfterHostInEligibleProcessDoesNotDetach() = withRecordedDiagnostics { messages ->
        val entry = FakeProviderModuleEntry(
            processPolicy = neteaseLikePolicy(),
            currentProcessName = "com.netease.cloudmusic"
        )

        entry.onPackageReady(readyParam("com.netease.cloudmusic"))
        entry.onPackageReady(readyParam("com.globaldrag.dragplugin"))

        assertEquals(0, entry.detachCount.get())
        assertEquals(listOf("com.netease.cloudmusic" to "com.netease.cloudmusic"), entry.scheduledPackages)
        assertTrue(
            messages.any {
                "event=PROCESS_SKIPPED" in it &&
                    "package=com.globaldrag.dragplugin" in it &&
                    "detach=false" in it
            }
        )
    }

    @Test
    fun ineligibleProcessDetachesForHostAndPluginPackages() {
        listOf("com.netease.cloudmusic", "com.globaldrag.dragplugin").forEach { pkg ->
            withRecordedDiagnostics { messages ->
                val entry = FakeProviderModuleEntry(
                    processPolicy = neteaseLikePolicy(),
                    currentProcessName = "com.netease.cloudmusic:push"
                )

                entry.onPackageReady(readyParam(pkg))

                assertEquals(1, entry.detachCount.get())
                assertTrue(entry.scheduledPackages.isEmpty())
                assertTrue(
                    messages.any {
                        "event=PROCESS_SKIPPED" in it &&
                            "package=$pkg" in it &&
                            "detach=true" in it
                    }
                )
            }
        }
    }

    @Test
    fun blankProcessNameDoesNotDetach() = withRecordedDiagnostics { messages ->
        val entry = FakeProviderModuleEntry(
            processPolicy = neteaseLikePolicy(),
            currentProcessName = ""
        )

        entry.onPackageReady(readyParam("com.globaldrag.dragplugin"))

        assertEquals(0, entry.detachCount.get())
        assertTrue(entry.scheduledPackages.isEmpty())
        assertTrue(
            messages.any {
                "event=PROCESS_SKIPPED" in it &&
                    "package=com.globaldrag.dragplugin" in it &&
                    "detach=false" in it
            }
        )
    }

    @Test
    fun loadedProcessNameFallbackAppliesToEligibleAndIneligibleProcesses() {
        withRecordedDiagnostics { messages ->
            val entry = FakeProviderModuleEntry(
                processPolicy = neteaseLikePolicy(),
                currentProcessName = ""
            )
            entry.loadedProcessName = "com.netease.cloudmusic"

            entry.onPackageReady(readyParam("com.globaldrag.dragplugin"))
            assertEquals(0, entry.detachCount.get())
            assertTrue(messages.any { "event=PROCESS_SKIPPED" in it && "detach=false" in it })

            entry.onPackageReady(readyParam("com.netease.cloudmusic"))
            assertEquals(0, entry.detachCount.get())
            assertEquals(
                listOf("com.netease.cloudmusic" to "com.netease.cloudmusic"),
                entry.scheduledPackages
            )
        }

        withRecordedDiagnostics { messages ->
            val entry = FakeProviderModuleEntry(
                processPolicy = neteaseLikePolicy(),
                currentProcessName = ""
            )
            entry.loadedProcessName = "com.netease.cloudmusic:push"

            entry.onPackageReady(readyParam("com.globaldrag.dragplugin"))
            assertEquals(1, entry.detachCount.get())
            assertTrue(entry.scheduledPackages.isEmpty())
            assertTrue(messages.any { "event=PROCESS_SKIPPED" in it && "detach=true" in it })
        }
    }

    @Test
    fun scopeOnlyPolicyKeepsPluginInScopedProcessAndDetachesForeignProcess() {
        val policy = ScopeOnlyProcessPolicy(setOf("com.salt.music"))

        withRecordedDiagnostics {
            val mainEntry = FakeProviderModuleEntry(
                processPolicy = policy,
                currentProcessName = "com.salt.music",
                providerId = ProviderId.SALT,
                diagnosticsComponent = "provider/salt"
            )
            mainEntry.onPackageReady(readyParam("com.globaldrag.dragplugin"))
            assertEquals(0, mainEntry.detachCount.get())
        }

        withRecordedDiagnostics {
            val childEntry = FakeProviderModuleEntry(
                processPolicy = policy,
                currentProcessName = "com.salt.music:player",
                providerId = ProviderId.SALT,
                diagnosticsComponent = "provider/salt"
            )
            childEntry.onPackageReady(readyParam("com.globaldrag.dragplugin"))
            assertEquals(0, childEntry.detachCount.get())
        }

        withRecordedDiagnostics {
            val foreignEntry = FakeProviderModuleEntry(
                processPolicy = policy,
                currentProcessName = "com.other.app",
                providerId = ProviderId.SALT,
                diagnosticsComponent = "provider/salt"
            )
            foreignEntry.onPackageReady(readyParam("com.globaldrag.dragplugin"))
            assertEquals(1, foreignEntry.detachCount.get())
        }
    }

    @Test
    fun concurrentPluginAndHostCallbacksNeverDetachEligibleProcess() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            repeat(50) {
                val entry = FakeProviderModuleEntry(
                    processPolicy = neteaseLikePolicy(),
                    currentProcessName = "com.netease.cloudmusic"
                )
                val readyLatch = CountDownLatch(2)
                val startLatch = CountDownLatch(1)
                val futureA = executor.submit {
                    readyLatch.countDown()
                    startLatch.await(5, TimeUnit.SECONDS)
                    entry.onPackageReady(readyParam("com.globaldrag.dragplugin"))
                }
                val futureB = executor.submit {
                    readyLatch.countDown()
                    startLatch.await(5, TimeUnit.SECONDS)
                    entry.onPackageReady(readyParam("com.netease.cloudmusic"))
                }
                assertTrue(readyLatch.await(5, TimeUnit.SECONDS))
                startLatch.countDown()
                futureA.get(5, TimeUnit.SECONDS)
                futureB.get(5, TimeUnit.SECONDS)

                assertEquals(0, entry.detachCount.get())
                assertEquals(
                    listOf("com.netease.cloudmusic" to "com.netease.cloudmusic"),
                    entry.scheduledPackages
                )
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
