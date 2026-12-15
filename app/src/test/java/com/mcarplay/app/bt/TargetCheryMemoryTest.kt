package com.mcarplay.app.bt

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mcarplay.app.compat.ReceiverConfigurationStore
import com.mcarplay.app.compat.ReceiverDetectionRuntime
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy

class TargetCheryMemoryTest {
    private val context = PreferencesContext()
    private val first = TargetDevicePrefs.Target("A0:B1:C2:D3:E4:F5", "Car")
    private val second = first.copy(address = "A0:B1:C2:D3:E4:F6")
    private val store = ReceiverConfigurationStore(secret = ByteArray(32) { it.toByte() })
    private val binding = requireNotNull(store.binding(first.address))
    private val storeField = ReceiverDetectionRuntime::class.java.getDeclaredField("store").apply { isAccessible = true }
    private val previousStore = storeField.get(ReceiverDetectionRuntime)

    @Before
    fun installStore() {
        storeField.set(ReceiverDetectionRuntime, store)
    }

    @After
    fun restoreStore() {
        storeField.set(ReceiverDetectionRuntime, previousStore)
    }

    @Test
    fun trialRequiresConfirmationForEachSelectedTargetEvenWithSameName() {
        TargetDevicePrefs.confirmCheryTrial(context, true)
        assertTrue(context.persisted.isEmpty())
        TargetDevicePrefs.set(context, first.copy(address = " "))
        TargetDevicePrefs.confirmCheryTrial(context, true)
        assertFalse(TargetDevicePrefs.cheryTrialConfirmed(context, " "))
        TargetDevicePrefs.set(context, first.copy(name = "Original"))
        assertFalse(TargetDevicePrefs.cheryTrialConfirmed(context, first.address))
        TargetDevicePrefs.confirmCheryTrial(context, true)
        assertTrue(TargetDevicePrefs.cheryTrialConfirmed(context, first.address.lowercase()))
        assertFalse(TargetDevicePrefs.cheryTrialConfirmed(context, second.address))
        assertEquals(1, context.persisted.values.count { it == first.address })
        TargetDevicePrefs.set(context, first)
        assertTrue(TargetDevicePrefs.cheryTrialConfirmed(context, first.address))
        TargetDevicePrefs.set(context, second)
        assertFalse(TargetDevicePrefs.cheryTrialConfirmed(context, second.address))
        TargetDevicePrefs.confirmCheryTrial(context, true)
        TargetDevicePrefs.confirmCheryTrial(context, true)
        assertTrue(TargetDevicePrefs.cheryTrialConfirmed(context, second.address))
        TargetDevicePrefs.set(context, null)
        TargetDevicePrefs.set(context, second)
        assertFalse(TargetDevicePrefs.cheryTrialConfirmed(context, second.address))
    }

    @Test
    fun changingPresetRevokesTrialWithoutChangingObservedIdentity() {
        TargetDevicePrefs.set(context, first)
        TargetDevicePrefs.rememberChery450(context, binding, false)
        TargetDevicePrefs.confirmCheryTrial(context, true)
        assertEquals(false, TargetDevicePrefs.learnedChery450(context, first.address))
        TargetDevicePrefs.confirmCheryTrial(context, false)
        assertFalse(TargetDevicePrefs.cheryTrialConfirmed(context, first.address))
        assertEquals(false, TargetDevicePrefs.learnedChery450(context, first.address))
    }

    @Test
    fun unknownEvidenceDoesNotOverrideEitherConfirmedResult() {
        TargetDevicePrefs.set(context, first)
        TargetDevicePrefs.rememberChery450(context, binding, null)
        assertNull(TargetDevicePrefs.learnedChery450(context, first.address))
        for (detected in listOf(true, false)) {
            TargetDevicePrefs.rememberChery450(context, binding, detected)
            TargetDevicePrefs.rememberChery450(context, binding, null)
            assertEquals(detected, TargetDevicePrefs.learnedChery450(context, first.address))
            assertNull(TargetDevicePrefs.learnedChery450(context, second.address))
        }
        assertEquals(1, context.persisted.values.count { it == first.address })
    }

    @Test
    fun renameKeepsEvidenceButSwitchingOrClearingForgetsIt() {
        TargetDevicePrefs.set(context, first)
        TargetDevicePrefs.rememberChery450(context, binding, true)
        TargetDevicePrefs.set(context, first.copy(address = first.address.lowercase(), name = "Renamed"))
        assertEquals(true, TargetDevicePrefs.learnedChery450(context, first.address))
        TargetDevicePrefs.set(context, second)
        assertNull(TargetDevicePrefs.learnedChery450(context, second.address))
        TargetDevicePrefs.set(context, first)
        assertNull(TargetDevicePrefs.learnedChery450(context, first.address))
        TargetDevicePrefs.rememberChery450(context, binding, true)
        TargetDevicePrefs.set(context, null)
        TargetDevicePrefs.rememberChery450(context, binding, true)
        assertEquals(emptyMap<String, Any>(), context.persisted)
    }

    @Test
    fun lateObservationCannotOverwriteNewTargetEvenWithSameName() {
        TargetDevicePrefs.set(context, first)
        TargetDevicePrefs.set(context, second)
        TargetDevicePrefs.rememberChery450(context, requireNotNull(store.binding(second.address)), false)
        TargetDevicePrefs.rememberChery450(context, binding, true)
        assertEquals(false, TargetDevicePrefs.learnedChery450(context, second.address))
    }

    @Test
    fun unavailableOrReplacedBindingCannotReadOrOverwriteEvidence() {
        TargetDevicePrefs.set(context, first)
        TargetDevicePrefs.rememberChery450(context, binding, true)
        storeField.set(ReceiverDetectionRuntime, null)
        assertNull(TargetDevicePrefs.learnedChery450(context, first.address))
        TargetDevicePrefs.rememberChery450(context, binding, false)
        storeField.set(ReceiverDetectionRuntime, ReceiverConfigurationStore(secret = ByteArray(32) { 7 }))
        assertNull(TargetDevicePrefs.learnedChery450(context, first.address))
        TargetDevicePrefs.rememberChery450(context, binding, false)
        storeField.set(ReceiverDetectionRuntime, store)
        assertEquals(true, TargetDevicePrefs.learnedChery450(context, first.address))
    }

    /** JVM 测试只替代 Android 存储，绑定和读写均走正式入口。 */
    private class PreferencesContext : ContextWrapper(null) {
        var persisted = emptyMap<String, Any>()
            private set

        private var pending = mutableMapOf<String, Any>()
        private val preferences =
            Proxy.newProxyInstance(
                javaClass.classLoader,
                arrayOf(SharedPreferences::class.java, SharedPreferences.Editor::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "getAll" -> persisted
                    "getString" -> persisted[args[0] as String] ?: args[1]
                    "edit" -> proxy.also { pending = persisted.toMutableMap() }
                    "putString", "putBoolean" -> proxy.also { pending[args[0] as String] = args[1] }
                    "remove" -> proxy.also { pending.remove(args[0] as String) }
                    "clear" -> proxy.also { pending.clear() }
                    "apply" -> {
                        persisted = pending.toMap()
                    }
                    else -> error(method.name)
                }
            } as SharedPreferences

        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            assertEquals("target_device", name)
            assertEquals(Context.MODE_PRIVATE, mode)
            return preferences
        }
    }
}
