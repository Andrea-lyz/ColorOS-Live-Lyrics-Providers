/*
 * Copyright 2026 Andrea-TB
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

package io.github.andrealtb.coloroslyrics.provider.hook102

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderProcessPolicyTest {

    @Test
    fun scopeOnlyAcceptsAnyProcessOfScopedPackage() {
        val policy = ScopeOnlyProcessPolicy(setOf("com.salt.music"))
        assertTrue(policy.accepts("com.salt.music", "com.salt.music"))
        assertTrue(policy.accepts("com.salt.music", "com.salt.music:player"))
        assertFalse(policy.accepts("com.other.player", "com.other.player"))
    }

    @Test
    fun scopeOnlyAcceptsProcessMatchesScopedMainAndChildProcessesOnly() {
        val policy = ScopeOnlyProcessPolicy(setOf("com.salt.music"))
        assertTrue(policy.acceptsProcess("com.salt.music"))
        assertTrue(policy.acceptsProcess("com.salt.music:player"))
        assertFalse(policy.acceptsProcess("com.other.player"))
        assertFalse(policy.acceptsProcess("com.salt.music.other"))
        assertFalse(policy.acceptsProcess(""))
    }

    @Test
    fun explicitPolicyRequiresListedProcessName() {
        val policy = ExplicitProcessPolicy(
            packages = setOf("com.tencent.qqmusic"),
            acceptedProcessNames = setOf("com.tencent.qqmusic:QQPlayerService")
        )
        assertTrue(policy.accepts("com.tencent.qqmusic", "com.tencent.qqmusic:QQPlayerService"))
        assertFalse(policy.accepts("com.tencent.qqmusic", "com.tencent.qqmusic"))
        assertFalse(policy.accepts("com.tencent.qqmusic", "com.tencent.qqmusic:OtherService"))
        assertFalse(policy.accepts("com.other", "com.tencent.qqmusic:QQPlayerService"))
    }

    @Test
    fun explicitPolicyAcceptsProcessChecksListedProcessesAndNonEmptyPackages() {
        val policy = ExplicitProcessPolicy(
            packages = setOf("com.tencent.qqmusic"),
            acceptedProcessNames = setOf("com.tencent.qqmusic:QQPlayerService")
        )
        assertTrue(policy.acceptsProcess("com.tencent.qqmusic:QQPlayerService"))
        assertFalse(policy.acceptsProcess("com.tencent.qqmusic"))
        assertFalse(policy.acceptsProcess("com.tencent.qqmusic:OtherService"))
        assertFalse(policy.acceptsProcess(""))

        val emptyPackagePolicy = ExplicitProcessPolicy(
            packages = emptySet(),
            acceptedProcessNames = setOf("com.tencent.qqmusic:QQPlayerService")
        )
        assertFalse(emptyPackagePolicy.acceptsProcess("com.tencent.qqmusic:QQPlayerService"))
    }

    @Test
    fun customPolicyDefaultAcceptsProcessDelegatesAcrossCoveredPackages() {
        val customPolicy = object : ProviderProcessPolicy {
            override val packages: Set<String> = setOf(
                "com.netease.cloudmusic",
                "com.netease.cloudmusic.hihonor"
            )

            override fun accepts(packageName: String, processName: String): Boolean = when (packageName) {
                "com.netease.cloudmusic" -> processName == "com.netease.cloudmusic" ||
                    processName == "com.netease.cloudmusic:play"
                "com.netease.cloudmusic.hihonor" -> processName == "com.netease.cloudmusic.hihonor" ||
                    processName == "com.netease.cloudmusic.hihonor:play"
                else -> false
            }
        }

        assertTrue(customPolicy.acceptsProcess("com.netease.cloudmusic"))
        assertTrue(customPolicy.acceptsProcess("com.netease.cloudmusic:play"))
        assertTrue(customPolicy.acceptsProcess("com.netease.cloudmusic.hihonor"))
        assertFalse(customPolicy.acceptsProcess("com.netease.cloudmusic:push"))
        assertFalse(customPolicy.acceptsProcess("com.other.player"))
        assertFalse(customPolicy.acceptsProcess(""))
    }
}
