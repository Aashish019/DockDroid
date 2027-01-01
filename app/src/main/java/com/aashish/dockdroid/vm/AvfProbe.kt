package com.aashish.dockdroid.vm

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * AVF (Android Virtualization Framework / pKVM) capability
 * probe — detection only, no VM is started.
 *
 * Why: AVF is the near-native backend Podroid uses on
 * supported Pixels (boot ~10 s, docker run <1 s on Pixel 10;
 * docs/COMPETITORS.md). It needs the OEM to declare the
 * `android.software.virtualization_framework` system feature,
 * *non-protected* VM support, and two development-mode
 * permission grants. Podroid's Auto probe checks exactly
 * those four conditions and falls back to QEMU otherwise.
 *
 * Author device evidence (Moto Edge 60 Pro, Android 17,
 * sdk 37, Linux development environment toggle ON,
 * 2027-01-02): feature=false, manager=false,
 * capabilities=null, apexVirt=true, nodes=[], grants=false.
 * That is NOT "no hypervisor": the Linux Terminal toggle +
 * `/apex/com.android.virt` prove a system AVF stack exists.
 * It is "AVF not exposed to third-party apps": the OEM did
 * not declare the feature and the manager service is not
 * registered for us. adb grants cannot create the feature
 * declaration or the service registration — they only
 * authorise an app where AVF is already exposed (AOSP:
 * privileged on Android 14, preinstalled on 15,
 * adb-grantable for development on both). See
 * docs/COMPETITORS.md "Author device assessment".
 *
 * The VirtualMachineManager API is @SystemApi (API 34+) and
 * is not in the public SDK stubs, so it is reached by
 * reflection behind an SDK guard. Class name, feature
 * string and capability bits are verified against AOSP
 * (packages/modules/Virtualization framework README +
 * VirtualMachineManager.java): package
 * `android.system.virtualmachine`, feature
 * `android.software.virtualization_framework`
 * (PackageManager.FEATURE_VIRTUALIZATION_FRAMEWORK),
 * CAPABILITY_PROTECTED_VM=1, CAPABILITY_NON_PROTECTED_VM=2,
 * obtained via Context.getSystemService(Class). There is no
 * public service-name constant, so the probe also records
 * Context.getSystemServiceName(Class), tries candidate
 * service names, and — if the registry returns null — tries
 * the public @hide constructor directly, because a null
 * registry lookup alone cannot distinguish "not registered
 * for third parties" from "class present, capabilities
 * readable". Every step is logged as evidence (outcome or
 * exception), never a crash.
 */
object AvfProbe {
    const val FEATURE = "android.software.virtualization_framework"
    const val MANAGER_CLASS =
        "android.system.virtualmachine.VirtualMachineManager"
    const val PERMISSION_MANAGE = "android.permission.MANAGE_VIRTUAL_MACHINE"
    const val PERMISSION_CUSTOM = "android.permission.USE_CUSTOM_VIRTUAL_MACHINE"

    /**
     * Candidate Context service names for the manager. AOSP
     * documents only getSystemService(Class); these are tried
     * (and logged) purely as diagnostics, and a hit is only
     * accepted if the returned object really is a
     * VirtualMachineManager.
     */
    val SERVICE_NAME_CANDIDATES = listOf(
        "virtual_machine",
        "virtualization",
        "virtualization_service",
    )

    // VirtualMachineManager capability bits (AOSP source).
    const val CAPABILITY_PROTECTED_VM = 1
    const val CAPABILITY_NON_PROTECTED_VM = 2

    enum class Verdict {
        /** Feature + non-protected VM + both grants: AVF usable. */
        READY,

        /** Feature + non-protected VM; adb grants still needed. */
        NEEDS_GRANTS,

        /** Only protected VMs: general Alpine cannot run. */
        PROTECTED_ONLY,

        /**
         * AVF stack present (APEX / manager class / hypervisor
         * props / Linux Terminal) but not exposed to
         * third-party apps: feature undeclared and/or manager
         * unregistered. Grants alone cannot fix this.
         */
        NOT_EXPOSED,

        /** No AVF evidence at all on this device. */
        ABSENT,
    }

    /** Raw evidence gathered from the device. */
    data class Evidence(
        val sdkInt: Int,
        val featurePresent: Boolean,
        /** Manager obtained via getSystemService (registry/name). */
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
        /** Manager class loadable by reflection at all. */
        val managerClassLoaded: Boolean = false,
        /** How a manager instance was obtained, if at all. */
        val managerRoute: String = "none",
        /** getSystemServiceName(managerClass), if any. */
        val serviceName: String? = null,
        /** Raw hypervisor property values, for the Logs. */
        val hypervisorPropsRaw: Map<String, String?> = emptyMap(),
        /** Permission definitions as the device declares them. */
        val permissionInfo: Map<String, String> = emptyMap(),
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

        /** Any sign the AVF stack exists, exposed or not. */
        val stackPresent: Boolean
            get() = apexVirtPresent || managerClassLoaded ||
                managerPresent || hypervisorVmSupported == true ||
                hypervisorProtectedVmSupported == true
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
                Verdict.NOT_EXPOSED ->
                    "AVF: present for system (Linux Terminal) " +
                        "but not exposed to third-party apps " +
                        "on this device — QEMU/TCG backend"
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
                add(
                    "AVF evidence2: classLoaded=${e.managerClassLoaded} " +
                        "route=${e.managerRoute} " +
                        "serviceName=${e.serviceName} " +
                        "props=${e.hypervisorPropsRaw} " +
                        "permissions=${e.permissionInfo}"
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
                if (verdict == Verdict.NOT_EXPOSED) {
                    add(
                        "AVF note: feature undeclared / manager " +
                            "unregistered for third-party apps; " +
                            "adb grants cannot create either. " +
                            "Cheap experiment only: adb shell pm " +
                            "list features | grep virtualization; " +
                            "adb shell getprop " +
                            "ro.boot.hypervisor.vm.supported; " +
                            "try the two pm grants and re-probe — " +
                            "if feature stays false, AVF backend " +
                            "is closed on this ROM."
                    )
                }
            }
        }
    }

    /**
     * Pure verdict decision over gathered evidence.
     * Unit-tested without a device.
     *
     * The feature declaration is a hard gate for the
     * Podroid-style third-party route: non-protected support
     * without it (e.g. readable only via a directly
     * constructed manager, or hypervisor props) is
     * NOT_EXPOSED, not NEEDS_GRANTS, because grants do not
     * declare the feature or register the service.
     */
    fun decide(evidence: Evidence): Verdict = when {
        evidence.featurePresent && evidence.nonProtectedSupported &&
            evidence.managePermissionGranted &&
            evidence.customPermissionGranted -> Verdict.READY
        evidence.featurePresent && evidence.nonProtectedSupported ->
            Verdict.NEEDS_GRANTS
        evidence.featurePresent && evidence.protectedSupported ->
            Verdict.PROTECTED_ONLY
        // Feature declared but zero capabilities is plain
        // absence; NOT_EXPOSED is stack-without-feature.
        !evidence.featurePresent && evidence.stackPresent ->
            Verdict.NOT_EXPOSED
        else -> Verdict.ABSENT
    }

    /** Gather evidence from this device. Fail-soft throughout. */
    fun probe(context: Context): Result {
        val notes = mutableListOf<String>()
        val pm = context.packageManager
        val feature = try {
            pm.hasSystemFeature(FEATURE).also {
                notes += "hasSystemFeature($FEATURE)=$it"
            }
        } catch (e: Exception) {
            notes += "feature check failed: ${describe(e)}"
            false
        }

        var managerPresent = false
        var managerClassLoaded = false
        var managerRoute = "none"
        var serviceName: String? = null
        var capabilities: Int? = null
        if (Build.VERSION.SDK_INT >= 34) {
            val managerClass = try {
                Class.forName(MANAGER_CLASS, false, context.classLoader)
                    .also {
                        managerClassLoaded = true
                        notes += "class $MANAGER_CLASS loaded " +
                            "(loader=${it.classLoader})"
                    }
            } catch (e: Throwable) {
                notes += "class $MANAGER_CLASS load failed: ${describe(e)}"
                null
            }
            if (managerClass != null) {
                serviceName = try {
                    context.getSystemServiceName(managerClass).also {
                        notes += "getSystemServiceName(managerClass)=$it"
                    }
                } catch (e: Throwable) {
                    notes += "getSystemServiceName failed: ${describe(e)}"
                    null
                }
                var manager: Any? = try {
                    @Suppress("UNCHECKED_CAST")
                    context.getSystemService(managerClass as Class<Any>)
                        .also {
                            notes += "getSystemService(Class)=" +
                                if (it == null) "null"
                                else it.javaClass.name
                            if (it != null) managerRoute = "registry-class"
                        }
                } catch (e: Throwable) {
                    notes += "getSystemService(Class) failed: ${describe(e)}"
                    null
                }
                if (manager == null) {
                    for (name in SERVICE_NAME_CANDIDATES) {
                        try {
                            val candidate = context.getSystemService(name)
                            notes += "getSystemService(\"$name\")=" +
                                (candidate?.javaClass?.name ?: "null")
                            if (candidate != null &&
                                managerClass.isInstance(candidate)
                            ) {
                                manager = candidate
                                managerRoute = "service-name:$name"
                                break
                            }
                        } catch (e: Throwable) {
                            notes += "getSystemService(\"$name\") " +
                                "failed: ${describe(e)}"
                        }
                    }
                }
                managerPresent = manager != null
                if (manager == null) {
                    // Registry says no; the @hide public
                    // constructor is the remaining diagnostic:
                    // getCapabilities() only reads hypervisor
                    // properties, so a directly constructed
                    // manager can still report protected /
                    // non-protected support. Hidden-API
                    // enforcement may block this — that
                    // exception is itself evidence. This does
                    // NOT make AVF usable: create() still goes
                    // through VirtualizationService permission
                    // checks.
                    manager = try {
                        val ctor = managerClass
                            .getConstructor(Context::class.java)
                        ctor.newInstance(context).also {
                            managerRoute = "direct-constructor"
                            notes += "direct constructor: ok " +
                                "(diagnostic only, not a " +
                                "registered service)"
                        }
                    } catch (e: Throwable) {
                        notes += "direct constructor failed: " +
                            describe(e)
                        null
                    }
                }
                if (manager != null) {
                    capabilities = readCapabilities(
                        managerClass, manager, notes,
                    )
                }
            }
        } else {
            notes += "API ${Build.VERSION.SDK_INT} < 34: AVF API absent"
        }

        fun granted(permission: String): Boolean = try {
            context.checkSelfPermission(permission) ==
                PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            notes += "checkSelfPermission($permission) failed: " +
                describe(e)
            false
        }

        val propsRaw = linkedMapOf<String, String?>()
        fun prop(name: String): Boolean? {
            val raw = systemPropertyRaw(name, notes)
            propsRaw[name] = raw
            return when (raw?.trim()?.lowercase()) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
        }
        val vmSupported = prop("ro.boot.hypervisor.vm.supported")
        val protectedSupported =
            prop("ro.boot.hypervisor.protected_vm.supported")
        prop("ro.boot.hypervisor.version")

        val permissionInfo = linkedMapOf<String, String>()
        for (permission in listOf(PERMISSION_MANAGE, PERMISSION_CUSTOM)) {
            permissionInfo[permission] = try {
                val info = pm.getPermissionInfo(permission, 0)
                @Suppress("DEPRECATION")
                "protectionLevel=${info.protectionLevel} " +
                    "flags=${info.flags}"
            } catch (e: Exception) {
                "undefined (${describe(e)})"
            }
        }

        val evidence = Evidence(
            sdkInt = Build.VERSION.SDK_INT,
            featurePresent = feature,
            managerPresent = managerPresent,
            capabilities = capabilities,
            managePermissionGranted = granted(PERMISSION_MANAGE),
            customPermissionGranted = granted(PERMISSION_CUSTOM),
            apexVirtPresent = File("/apex/com.android.virt").exists(),
            hypervisorVmSupported = vmSupported,
            hypervisorProtectedVmSupported = protectedSupported,
            // Stat only; SELinux may hide nodes from an app
            // sandbox, so [] is weak evidence either way.
            hypervisorNodes = listOf("/dev/kvm", "/dev/gzvm", "/dev/gunyah")
                .filter { File(it).exists() },
            managerClassLoaded = managerClassLoaded,
            managerRoute = managerRoute,
            serviceName = serviceName,
            hypervisorPropsRaw = propsRaw,
            permissionInfo = permissionInfo,
            notes = notes,
        )
        return Result(evidence, decide(evidence))
    }

    private fun readCapabilities(
        managerClass: Class<*>,
        manager: Any,
        notes: MutableList<String>,
    ): Int? {
        // getCapabilities may block / be permission-gated;
        // caller runs this off the main thread.
        for (declared in listOf(false, true)) {
            try {
                val method = if (declared) {
                    managerClass.getDeclaredMethod("getCapabilities")
                        .apply { isAccessible = true }
                } else {
                    managerClass.getMethod("getCapabilities")
                }
                val value = (method.invoke(manager) as? Number)?.toInt()
                notes += "getCapabilities" +
                    (if (declared) " (declared)" else "") + "=$value"
                return value
            } catch (e: Throwable) {
                notes += "getCapabilities" +
                    (if (declared) " (declared)" else "") +
                    " failed: ${describe(e)}"
            }
        }
        return null
    }

    private fun describe(e: Throwable): String {
        val cause = (e as? InvocationTargetException)
            ?.targetException ?: e
        return "${cause.javaClass.name}: ${cause.message}"
    }

    /**
     * Raw system property via reflection (SystemProperties is
     * hidden API). Null when unset/unreadable — "unknown",
     * not "false"; the failure is logged, not swallowed.
     */
    private fun systemPropertyRaw(
        name: String,
        notes: MutableList<String>,
    ): String? = try {
        val clazz = Class.forName("android.os.SystemProperties")
        (clazz.getMethod("get", String::class.java)
            .invoke(null, name) as? String)
            .also { notes += "prop $name=${it ?: "<unset>"}" }
    } catch (e: Throwable) {
        notes += "prop $name unreadable: ${describe(e)}"
        null
    }
}
