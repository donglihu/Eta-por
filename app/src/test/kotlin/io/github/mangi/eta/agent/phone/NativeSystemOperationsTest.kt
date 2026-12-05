package io.github.mangi.eta.agent.phone

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [NativeSystemOperations] 是 root 子进程内的纯执行层：它由 [PhoneCommandMain] 在
 * uid 0 的 system Context 中调用，自身不做 Root 判定（Root 校验发生在 [PhoneAppTools]
 * 的入口处，未授权时根本走不到这里）。
 *
 * 因此这里验证的是执行层自己的失败语义：没有可用默认数据 SIM 卡时，
 * 读写移动数据都必须返回 MOBILE_DATA_UNAVAILABLE，且不能触发任何写回调。
 */
@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class NativeSystemOperationsTest {
    @Test
    fun mobileDataFailsWithoutDefaultDataSimAndNeverMutates() {
        var mutated = false
        val operations = NativeSystemOperations(RuntimeEnvironment.getApplication(), 0) { mutated = true }
        for (tool in listOf("get_mobile_data", "set_mobile_data")) {
            val failure = org.junit.Assert.assertThrows(PhoneOperationFailure::class.java) {
                operations.execute(tool, JSONObject().put("enabled", false))
            }
            assertEquals("MOBILE_DATA_UNAVAILABLE", failure.code)
        }
        assertFalse(mutated)
    }
}
