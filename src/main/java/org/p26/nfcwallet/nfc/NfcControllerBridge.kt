//
// SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
// SPDX-License-Identifier: Apache-2.0
//

package org.p26.nfcwallet.nfc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.nfc.NfcAdapter
import android.os.Bundle
import android.util.Log
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Consumer

/**
 * Cross-release NFC Listen-A hardware bridge supporting:
 * 1. **Android 16+ (`API 36+`) Zero-Patch Backend**: Invokes `@SystemApi android.nfc.NfcOemExtension`
 *    reflectively (including a dynamic [Proxy] for `NfcOemExtension.Callback`) so the exact same
 *    source tree compiles cleanly against Android 14 (`API 34`) system stubs where `NfcOemExtension`
 *    does not exist.
 * 2. **Android 14 AOSP (`API 34`) Backport Backend**: Falls back automatically to the privileged
 *    `content://com.android.nfc.listen_a_ext` provider supplied in `patches/android-14/`, requiring
 *    zero `frameworks/base` or `@SystemApi` signature changes.
 */
class NfcControllerBridge(
    private val appContext: Context,
    private val listener: BridgeEvents,
) {
    interface BridgeEvents {
        fun onPhysicalTagConnected(connected: Boolean)
        fun onAdapterStateUpdated(state: Int)
        fun onStackBootOrEnableFinished()
        fun onStackDisableStarted()
        fun onRfActivationDetected(isCardEmulationActivated: Boolean)
    }

    private enum class BackendKind {
        OEM_EXTENSION_V16,
        AOSP14_PROVIDER_BACKPORT,
        UNSUPPORTED,
    }

    private val callbackExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NfcBridgeCallback").apply { isDaemon = true }
    }
    private val callbackLock = Any()
    private val callbackRegistered = AtomicBoolean(false)

    @Volatile
    private var oemCallbackProxy: Any? = null

    @Volatile
    private var legacyRfReceiver: BroadcastReceiver? = null

    private fun detectBackend(adapter: NfcAdapter): BackendKind {
        if (hasWorkingOemExtension(adapter)) {
            return BackendKind.OEM_EXTENSION_V16
        }
        if (hasAosp14BackportProvider()) {
            return BackendKind.AOSP14_PROVIDER_BACKPORT
        }
        return BackendKind.UNSUPPORTED
    }

    private fun hasWorkingOemExtension(adapter: NfcAdapter): Boolean {
        return runCatching {
            val getExt = adapter.javaClass.getMethod("getNfcOemExtension")
            val oemExt = getExt.invoke(adapter) ?: return false
            oemExt.javaClass.getMethod(
                "emulateNfcTechnologyATag",
                Boolean::class.javaPrimitiveType,
                Byte::class.javaPrimitiveType,
                Byte::class.javaPrimitiveType,
                Byte::class.javaPrimitiveType,
                ByteArray::class.java,
                Byte::class.javaPrimitiveType,
                ByteArray::class.java,
            )
            true
        }.getOrDefault(false)
    }

    private fun hasAosp14BackportProvider(): Boolean {
        return runCatching {
            appContext.packageManager.resolveContentProvider(BACKPORT_AUTHORITY, 0) != null
        }.getOrDefault(false)
    }

    fun isRoutedToDh(adapter: NfcAdapter): Boolean {
        return when (detectBackend(adapter)) {
            BackendKind.OEM_EXTENSION_V16 -> runCatching {
                val oemExt = adapter.javaClass.getMethod("getNfcOemExtension").invoke(adapter)
                    ?: return true
                val routing = oemExt.javaClass.getMethod("getRoutingStatus").invoke(oemExt)
                    ?: return true
                val offHostRoute = routing.javaClass.getMethod("getDefaultOffHostRoute")
                    .invoke(routing) as? Int ?: ROUTE_DH
                offHostRoute == ROUTE_DH
            }.getOrDefault(true)

            BackendKind.AOSP14_PROVIDER_BACKPORT -> runCatching {
                val res = appContext.contentResolver.call(
                    BACKPORT_URI,
                    METHOD_GET_ROUTING_STATUS,
                    null,
                    null,
                )
                res?.getBoolean(KEY_ROUTED_TO_DH, true) ?: true
            }.getOrDefault(true)

            BackendKind.UNSUPPORTED -> false
        }
    }

    fun overwriteRoutingToDh(adapter: NfcAdapter) {
        when (detectBackend(adapter)) {
            BackendKind.OEM_EXTENSION_V16 -> {
                val oemExt = adapter.javaClass.getMethod("getNfcOemExtension").invoke(adapter)
                    ?: throw IllegalStateException("NfcOemExtension is null")
                val method = oemExt.javaClass.getMethod(
                    "overwriteRoutingTable",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                method.invoke(oemExt, ROUTE_DH, ROUTE_DH, ROUTE_UNSET, ROUTE_DH, ROUTE_UNSET)
            }

            BackendKind.AOSP14_PROVIDER_BACKPORT -> {
                val extras = Bundle().apply { putBoolean(KEY_FORCE_DH, true) }
                val reply = appContext.contentResolver.call(
                    BACKPORT_URI,
                    METHOD_OVERWRITE_ROUTING,
                    null,
                    extras,
                ) ?: throw IllegalStateException("Backport provider returned null")
                if (reply.getInt(KEY_STATUS, STATUS_FAILED_INTERNAL) != STATUS_OK) {
                    throw IllegalStateException("Backport overwriteRoutingTable(DH) failed")
                }
            }

            BackendKind.UNSUPPORTED -> {
                throw UnsupportedOperationException("Listen-A routing override unsupported on this ROM")
            }
        }
    }

    fun restoreDefaultRouting(adapter: NfcAdapter) {
        when (detectBackend(adapter)) {
            BackendKind.OEM_EXTENSION_V16 -> {
                val oemExt = adapter.javaClass.getMethod("getNfcOemExtension").invoke(adapter) ?: return
                val method = oemExt.javaClass.getMethod(
                    "overwriteRoutingTable",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
                method.invoke(
                    oemExt,
                    ROUTE_DEFAULT,
                    ROUTE_DEFAULT,
                    ROUTE_UNSET,
                    ROUTE_DEFAULT,
                    ROUTE_UNSET,
                )
            }

            BackendKind.AOSP14_PROVIDER_BACKPORT -> {
                val extras = Bundle().apply { putBoolean(KEY_FORCE_DH, false) }
                appContext.contentResolver.call(
                    BACKPORT_URI,
                    METHOD_OVERWRITE_ROUTING,
                    null,
                    extras,
                )
            }

            BackendKind.UNSUPPORTED -> Unit
        }
    }

    fun emulateListenA(
        adapter: NfcAdapter,
        enable: Boolean,
        bitFrameSdd: Byte,
        platformConfig: Byte,
        selInfo: Byte,
        uidBytes: ByteArray,
        ratsTb1: Byte,
        histBytes: ByteArray?,
    ): Int {
        return when (detectBackend(adapter)) {
            BackendKind.OEM_EXTENSION_V16 -> {
                val oemExt = adapter.javaClass.getMethod("getNfcOemExtension").invoke(adapter)
                    ?: return STATUS_FAILED_INTERNAL
                val method = oemExt.javaClass.getMethod(
                    "emulateNfcTechnologyATag",
                    Boolean::class.javaPrimitiveType,
                    Byte::class.javaPrimitiveType,
                    Byte::class.javaPrimitiveType,
                    Byte::class.javaPrimitiveType,
                    ByteArray::class.java,
                    Byte::class.javaPrimitiveType,
                    ByteArray::class.java,
                )
                (method.invoke(
                    oemExt,
                    enable,
                    bitFrameSdd,
                    platformConfig,
                    selInfo,
                    uidBytes,
                    ratsTb1,
                    histBytes,
                ) as? Int) ?: STATUS_FAILED_INTERNAL
            }

            BackendKind.AOSP14_PROVIDER_BACKPORT -> {
                val extras = Bundle().apply {
                    putBoolean(KEY_ENABLE, enable)
                    putByte(KEY_BIT_FRAME_SDD, bitFrameSdd)
                    putByte(KEY_PLATFORM_CONFIG, platformConfig)
                    putByte(KEY_SEL_INFO, selInfo)
                    putByteArray(KEY_NFCID1, uidBytes)
                    putByte(KEY_RATS, ratsTb1)
                    if (histBytes != null) {
                        putByteArray(KEY_HIST_BYTES, histBytes)
                    }
                }
                val reply = appContext.contentResolver.call(
                    BACKPORT_URI,
                    METHOD_EMULATE_NFC_A,
                    null,
                    extras,
                ) ?: return STATUS_FAILED_INTERNAL
                reply.getInt(KEY_STATUS, STATUS_FAILED_INTERNAL)
            }

            BackendKind.UNSUPPORTED -> STATUS_UNSUPPORTED_ROM
        }
    }

    /**
     * Registers foreground-only RF tap telemetry while `WalletMainActivity` is resumed.
     */
    fun registerForegroundCallback(adapter: NfcAdapter) {
        synchronized(callbackLock) {
            if (callbackRegistered.get()) return
            when (detectBackend(adapter)) {
                BackendKind.OEM_EXTENSION_V16 -> {
                    runCatching {
                        val oemExt = adapter.javaClass.getMethod("getNfcOemExtension").invoke(adapter)
                            ?: return
                        val cbInterface = Class.forName("android.nfc.NfcOemExtension\$Callback")
                        val proxy = oemCallbackProxy ?: buildOemCallbackProxy(cbInterface).also {
                            oemCallbackProxy = it
                        }
                        val regMethod = oemExt.javaClass.getMethod(
                            "registerCallback",
                            Executor::class.java,
                            cbInterface,
                        )
                        regMethod.invoke(oemExt, callbackExecutor, proxy)
                        callbackRegistered.set(true)
                    }.onFailure { e ->
                        callbackRegistered.set(false)
                        Log.w(TAG, "Deferred NfcOemExtension.registerCallback: ${e.message}")
                    }
                }

                BackendKind.AOSP14_PROVIDER_BACKPORT -> {
                    runCatching {
                        val receiver = object : BroadcastReceiver() {
                            override fun onReceive(context: Context?, intent: Intent?) {
                                if (intent?.action == ACTION_RF_FIELD_ON_DETECTED) {
                                    listener.onRfActivationDetected(isCardEmulationActivated = false)
                                }
                            }
                        }
                        appContext.registerReceiver(
                            receiver,
                            IntentFilter(ACTION_RF_FIELD_ON_DETECTED),
                            Context.RECEIVER_EXPORTED,
                        )
                        legacyRfReceiver = receiver
                        callbackRegistered.set(true)
                    }.onFailure { e ->
                        callbackRegistered.set(false)
                        Log.w(TAG, "Deferred RF_FIELD_ON_DETECTED receiver: ${e.message}")
                    }
                }

                BackendKind.UNSUPPORTED -> Unit
            }
        }
    }

    /**
     * Synchronously unregisters foreground telemetry on `onPause()` so killing the app from
     * Recents / Active Frames never triggers `NfcService`'s `mOemExtensionCbDeathRecipient`
     * (`restartStack()`).
     */
    fun unregisterForegroundCallback(adapter: NfcAdapter) {
        synchronized(callbackLock) {
            if (!callbackRegistered.getAndSet(false)) return
            val receiver = legacyRfReceiver
            if (receiver != null) {
                legacyRfReceiver = null
                runCatching { appContext.unregisterReceiver(receiver) }
                return
            }
            val proxy = oemCallbackProxy ?: return
            runCatching {
                val oemExt = adapter.javaClass.getMethod("getNfcOemExtension").invoke(adapter)
                    ?: return
                val cbInterface = Class.forName("android.nfc.NfcOemExtension\$Callback")
                val unregMethod = oemExt.javaClass.getMethod("unregisterCallback", cbInterface)
                unregMethod.invoke(oemExt, proxy)
            }.onFailure { e ->
                Log.d(TAG, "NfcOemExtension.unregisterCallback skipped: ${e.message}")
            }
        }
    }

    fun markCallbackDisconnected() {
        callbackRegistered.set(false)
    }

    @Suppress("UNCHECKED_CAST")
    private fun buildOemCallbackProxy(cbInterface: Class<*>): Any {
        val handler = InvocationHandler { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "P26NfcOemCallbackProxy"

                "onTagConnected" -> {
                    val connected = (args?.firstOrNull() as? Boolean) ?: false
                    listener.onPhysicalTagConnected(connected)
                    null
                }

                "onStateUpdated" -> {
                    val state = (args?.firstOrNull() as? Int) ?: NfcAdapter.STATE_OFF
                    listener.onAdapterStateUpdated(state)
                    null
                }

                "onDisableStarted" -> {
                    listener.onStackDisableStarted()
                    null
                }

                "onBootFinished", "onEnableFinished" -> {
                    val status = (args?.firstOrNull() as? Int) ?: -1
                    if (status == STATUS_OK) {
                        listener.onStackBootOrEnableFinished()
                    }
                    null
                }

                "onDisableFinished" -> {
                    listener.onAdapterStateUpdated(NfcAdapter.STATE_OFF)
                    null
                }

                "onCardEmulationActivated" -> {
                    if (args?.firstOrNull() == true) {
                        listener.onRfActivationDetected(isCardEmulationActivated = true)
                    }
                    null
                }

                "onRfFieldDetected" -> {
                    if (args?.firstOrNull() == true) {
                        listener.onRfActivationDetected(isCardEmulationActivated = false)
                    }
                    null
                }

                "onEnableRequested", "onDisableRequested" -> {
                    (args?.lastOrNull() as? Consumer<Any?>)?.accept(true)
                    null
                }

                "onGetOemAppSearchIntent" -> {
                    (args?.lastOrNull() as? Consumer<Any?>)?.accept(null)
                    null
                }

                "onExtractOemPackages" -> {
                    (args?.lastOrNull() as? Consumer<Any?>)?.accept(emptyList<String>())
                    null
                }

                else -> {
                    // Immediately release any synchronous Consumer<Boolean> gate (e.g. onApplyRouting,
                    // onTagDispatch, onRoutingChanged, onNdefRead, onNdefMessage, or future callbacks)
                    // so NfcService's 2000ms watchdog never blocks.
                    val lastArg = args?.lastOrNull()
                    if (lastArg is Consumer<*>) {
                        runCatching { (lastArg as Consumer<Any?>).accept(false) }
                    }
                    when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        Long::class.javaPrimitiveType -> 0L
                        else -> null
                    }
                }
            }
        }
        return Proxy.newProxyInstance(cbInterface.classLoader, arrayOf(cbInterface), handler)
    }

    companion object {
        private const val TAG = "P26NfcWallet"

        const val STATUS_OK = 0
        const val STATUS_FAILED_INTERNAL = 1
        const val STATUS_UNSUPPORTED_ROM = -100

        private const val ROUTE_UNSET = -1
        private const val ROUTE_DH = 0
        private const val ROUTE_DEFAULT = 3

        const val BACKPORT_AUTHORITY = "com.android.nfc.listen_a_ext"
        private val BACKPORT_URI: Uri = Uri.parse("content://$BACKPORT_AUTHORITY")
        private const val ACTION_RF_FIELD_ON_DETECTED =
            "com.android.nfc_extras.action.RF_FIELD_ON_DETECTED"

        private const val METHOD_EMULATE_NFC_A = "emulateNfcATag"
        private const val METHOD_OVERWRITE_ROUTING = "overwriteRoutingTable"
        private const val METHOD_GET_ROUTING_STATUS = "getRoutingStatus"

        private const val KEY_STATUS = "status"
        private const val KEY_FORCE_DH = "forceDh"
        private const val KEY_ROUTED_TO_DH = "isRoutedToDh"
        private const val KEY_ENABLE = "enable"
        private const val KEY_BIT_FRAME_SDD = "bitFrameSdd"
        private const val KEY_PLATFORM_CONFIG = "platformConfig"
        private const val KEY_SEL_INFO = "selInfo"
        private const val KEY_NFCID1 = "nfcid1"
        private const val KEY_RATS = "rats"
        private const val KEY_HIST_BYTES = "histBytes"
    }
}
