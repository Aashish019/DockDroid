package com.aashish.dockdroid.vm

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File

/**
 * AVF (Android Virtualization Framework / pKVM) capability
 * probe — detection only, no VM is started.
 *
 * Why: AVF is the near-native backend Podroid uses on
 * supported Pixels/MediaTek flagships (boot ~10 s, docker run
 * <1 s on Pixel 10; docs/COMPETITORS.md). It needs
 * *non-protected* VM support plus two development-mode
 * permission grants. On the author's Moto Edge 60 Pro
 * (Dimensity 8350, Android 17) support is unlikely — reported
 * non-protected support starts at Dimensity 9400+ / Tensor /
 * Exynos 2500 — but the phone itself is the authority, so the
 * app probes and shows the verdict on the Dashboard and in
 * Logs. This is also step 1 of any future AVF backend:
 * Auto-selection = probe verdict + QEMU fallback reason.
 *
 * The VirtualMachineManager API is @SystemApi (API 34+) and is
 * not in the public SDK stubs, so it is reached by reflection
 * behind an SDK guard. Every check is fail-soft: a missing
 * class, a SecurityException, or an unreadable property is
 * recorded as evidence, never a crash.
 */
object AvfProbe {
    const val FEATURE = "android.software.virtualization_framework"
    const val PERMISSION_MANAGE = "android.permission.MANAGE_VIRTUAL_MACHINE"
    const val PERMISSION_CUSTOM = "android.permission.USE_CUSTOM_VIRTUAL_MACHINE"

    // VirtualMachineManager capability bits (AOSP source).
    const val CAPABILITY_PROTECTED_VM = 1
    const val CAPABILITY_NON_PROTECTED_VM = 2

    enum class Verdict {
        /** Feature + non-protected VM + both grants: AVF usable. */
        READY,

        /** Non-protected VM supported; adb grants still needed. */
        NEEDS_GRANTS,

        /** Only protected VMs: general Alpine cannot run. */
        PROTECTED_ONLY,

        /** No AVF / no usable VM support on this device. */
        ABSENT,
    }

    /** Raw evidence gathered from the device. */
    data class Evidence(
        val sdkInt: Int,
        val featurePresent: Boolean,
        val managerPresent: Boolean,
        /** Capability bitmask, or null if unreadable/gated. */
        val capabilities: Int?,
        val managePermissionGranted: Boolean,
        val customPermissionGranted: Boolean,
        val apexVirtPresent: Boolean,
        /** ro.boot.hypervisor.vm.supported, null if unset. */
        val hypervisorVmSupported: Boolean?,
        val hypervisorProtectedVmSupported: Boolean?,
        /** Existing hypervisor device nodes (stat only). */
        val hypervisorNodes: List<String>,
        /** Human-readable notes (exceptions, gating, ...). */
        val notes: List<String> = emptyList(),
    ) {
        val nonProtectedSupported: Boolean
            get() = capabilities?.let {
                it and CAPABILITY_NON_PROTECTED_VM != 0
            } ?: (hypervisorVmSupported == true)

        val protectedSupported: Boolean
            get() = capabilities?.let {
                it and CAPABILITY_PROTECTED_VM != 0
            } ?: (hypervisorProtectedVmSupported == true)
    }

    data class Result(val evidence: Evidence, val verdict: Verdict) {
        /** One-line Dashboard summary. */
        val summary: String
            get() = when (verdict) {
                Verdict.READY ->
                    "AVF: ready (non-protected VM + grants) — " +
                        "near-native backend possible"
                Verdict.NEEDS_GRANTS ->
                    "AVF: non-protected VM supported, needs adb " +
                        "permission grants (see Logs)"
                Verdict.PROTECTED_ONLY ->
                    "AVF: protected VMs only — cannot run a " +
                        "general Alpine guest; QEMU stays"
                Verdict.ABSENT ->
                    "AVF: not available on this device — " +
                        "QEMU/TCG backend"
            }

        /** Multi-line Logs detail, incl. grant commands. */
        fun detailLines(packageName: String): List<String> {
            val e = evidence
            return buildList {
                add("AVF probe: $summary")
                add(
                    "AVF evidence: sdk=${e.sdkInt} " +
                        "feature=${e.featurePresent} " +
                        "manager=${e.managerPresent} " +
                        "capabilities=${e.capabilities} " +
                        "nonProtected=${e.nonProtectedSupported} " +
                        "protected=${e.protectedSupported} " +
                        "apexVirt=${e.apexVirtPresent} " +
                        "nodes=${e.hypervisorNodes} " +
                        "grants manage=${e.managePermissionGranted} " +
                        "custom=${e.customPermissionGranted}"
                )
                e.notes.forEach { add("AVF note: $it") }
                if (verdict == Verdict.NEEDS_GRANTS) {
                    add(
                        "AVF grants (one-time, via adb): " +
                            "adb shell pm grant $packageName " +
                            "$PERMISSION_MANAGE ; " +
                            "adb shell pm grant $packageName " +
                            "$PERMISSION_CUSTOM"
                    )
                }
            }
        }
    }

    /**
     * Pure verdict decision over gathered evidence.
     * Unit-tested without a device.
     */
    fun decide(evidence: Evidence): Verdict = when {
        evidence.nonProtectedSupported &&
            evidence.managePermissionGranted &&
            evidence.customPermissionGranted -> Verdict.READY
        evidence.nonProtectedSupported -> Verdict.NEEDS_GRANTS
        evidence.protectedSupported -> Verdict.PROTECTED_ONLY
        else -> Verdict.ABSENT
    }

    /** Gather evidence from this device. Fail-soft throughout. */
    fun probe(context: Context): Result {
        val notes = mutableListOf<String>()
        val pm = context.packageManager
        val feature = try {
            pm.hasSystemFeature(FEATURE)
        } catch (e: Exception) {
            notes += "feature check failed: ${e.message}"
            false
        }

        var managerPresent = false
        var capabilities: Int? = null
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                val managerClass = Class.forName(
                    "android.system.virtualmachine.VirtualMachineManager"
                )
                @Suppress("UNCHECKED_CAST")
                val manager = context.getSystemService(
                    managerClass as Class<Any>
                )
                managerPresent = manager != null
                if (manager != null) {
                    // getCapabilities may block / be permission-
                    // gated; caller runs this off the main thread.
                    val value = managerClass
                        .getMethod("getCapabilities")
                        .invoke(manager)
                    capabilities = (value as? Number)?.toInt()
                }
            } catch (e: Exception) {
                // ClassNotFound / SecurityException / invocation
                // wrapping: present-but-gated is still evidence.
                val cause = (e as? java.lang.reflect.InvocationTargetException)
                    ?.targetException ?: e
                notes += "VirtualMachineManager probe: " +
                    "${cause.javaClass.simpleName}: ${cause.message}"
                if (cause is SecurityException) managerPresent = true
            }
        } else {
            notes += "API ${Build.VERSION.SDK_INT} < 34: AVF API absent"
        }

        fun granted(permission: String): Boolean = try {
            context.checkSelfPermission(permission) ==
                PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            false
        }

        val evidence = Evidence(
            sdkInt = Build.VERSION.SDK_INT,
            featurePresent = feature,
            managerPresent = managerPresent,
            capabilities = capabilities,
            managePermissionGranted = granted(PERMISSION_MANAGE),
            customPermissionGranted = granted(PERMISSION_CUSTOM),
            apexVirtPresent = File("/apex/com.android.virt").exists(),
            hypervisorVmSupported = systemProperty(
                "ro.boot.hypervisor.vm.supported"
            ),
            hypervisorProtectedVmSupported = systemProperty(
                "ro.boot.hypervisor.protected_vm.supported"
            ),
            hypervisorNodes = listOf("/dev/kvm", "/dev/gzvm", "/dev/gunyah")
                .filter { File(it).exists() },
            notes = notes,
        )
        return Result(evidence, decide(evidence))
    }

    /**
     * Boolean system property via reflection (SystemProperties
     * is hidden API). Returns null when unset/unreadable —
     * "unknown", not "false".
     */
    private fun systemProperty(name: String): Boolean? = try {
        val clazz = Class.forName("android.os.SystemProperties")
        val value = clazz.getMethod("get", String::class.java)
            .invoke(null, name) as? String
        when (value?.trim()?.lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
    } catch (e: Exception) {
        null
    }
}
