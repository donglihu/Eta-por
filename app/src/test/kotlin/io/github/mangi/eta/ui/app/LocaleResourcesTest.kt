package io.github.mangi.eta.ui.app

import android.content.Context
import android.content.res.Configuration
import io.github.mangi.eta.R
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import io.github.mangi.eta.testsupport.EtaRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 资源本地化回归。
 *
 * 本仓库只维护一份 `res/values/`（简体中文），没有 `values-en`、`values-zh-rTW` 等
 * 语言限定目录，因此「切到 en-US 得到英文」这类断言没有资源依据：
 * Android 找不到对应语言目录时会回落到默认的 `values/`，结果仍然是简体中文。
 *
 * 这里只验证真实存在的约定：
 * 1) 所有语言环境都落到同一份简体资源，不会因为系统语言不同而取到空串或崩溃；
 * 2) 标了 `translatable="false"` 的技术名词在任何语言下都保持英文原样。
 */
@RunWith(EtaRobolectricTestRunner::class)
@Config(sdk = [36])
class LocaleResourcesTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun everyLocaleFallsBackToTheSingleDefaultResourceSet() {
        val expected = mapOf(
            R.string.route_settings to "设置",
            R.string.appearance_title to "外观与主题",
            R.string.time_yesterday to "昨天",
            R.string.capability_current_device to "当前设备",
            R.string.execution_title to "Eta 正在运行",
            R.string.linux_environment_configuration to "环境配置",
            R.string.ui_view_description to "查看说明",
            R.string.system_notice_model_retry to "模型请求重试",
        )
        for (locale in listOf("en-US", "zh-CN", "zh-TW", "zh-HK", "fr-FR")) {
            expected.forEach { (resourceId, text) ->
                assertEquals("locale=$locale", text, localizedString(locale, resourceId))
            }
        }
    }

    @Test
    fun pluralsResolveInEveryLocale() {
        for (locale in listOf("en-US", "zh-CN", "zh-TW", "fr-FR")) {
            assertEquals("locale=$locale", "1 个模型", localizedQuantity(locale, R.plurals.provider_models_count, 1))
            assertEquals("locale=$locale", "2 个模型", localizedQuantity(locale, R.plurals.provider_models_count, 2))
        }
    }

    @Test
    fun untranslatableTechnicalTermsStayEnglishInEveryLocale() {
        for (locale in listOf("en-US", "zh-CN", "zh-TW", "fr-FR")) {
            assertEquals("locale=$locale", "Skills", localizedString(locale, R.string.route_skills))
            assertEquals("locale=$locale", "API Key", localizedString(locale, R.string.speech_api_key))
        }
    }

    @Suppress("DEPRECATION")
    private fun localizedString(languageTag: String, resourceId: Int): String {
        val resources = context.resources
        val configuration = Configuration(resources.configuration).apply {
            setLocale(Locale.forLanguageTag(languageTag))
        }
        resources.updateConfiguration(configuration, resources.displayMetrics)
        return resources.getString(resourceId)
    }

    @Suppress("DEPRECATION")
    private fun localizedQuantity(languageTag: String, resourceId: Int, quantity: Int): String {
        val resources = context.resources
        val configuration = Configuration(resources.configuration).apply {
            setLocale(Locale.forLanguageTag(languageTag))
        }
        resources.updateConfiguration(configuration, resources.displayMetrics)
        return resources.getQuantityString(resourceId, quantity, quantity)
    }
}
