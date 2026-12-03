package io.github.mangi.eta.hook.system

import io.github.mangi.eta.hook.hyperos.HyperOsPowerHooks
import io.github.mangi.eta.core.HookInstallation
import io.github.mangi.eta.core.HookInstallEntry
import io.github.mangi.eta.core.HookInstallReport
import io.github.mangi.eta.core.HookInstallStatus
import io.github.mangi.eta.core.ModuleLogger

import io.github.libxposed.api.XposedModule

internal object SystemServerHooks {

    fun install(
        module: XposedModule,
        logger: ModuleLogger,
        classLoader: ClassLoader
    ): HookInstallation = HookInstallation.combine(
        group = "SystemServer",
        installations = listOf(
            AccessibilityProtectionHooks.install(module, logger, classLoader),
            ContextualSearchHooks.install(module, logger, classLoader),
            AssistantManager.install(module, logger, classLoader),
            HotwordSelfHealHooks.install(module, logger, classLoader),
            PowerHooks.install(module, logger, classLoader),
            HyperOsPowerHooks.install(module, logger, classLoader),
            installVirtualDisplay(module, logger, classLoader)
        )
    )

    /**
     * 虚拟屏 hook 单独隔离安装。
     *
     * 这一组只服务「Eta 自己的后台虚拟屏」，装不上就只是退化成虚拟屏创建拿不到 SYSTEM_UID
     * 所有权，不应该连带其它 system 能力一起失败，所以在这里 try/catch 兜住并在报告里留一条
     * failed 记录。只捕 Exception：XposedFrameworkError 属于 Error，按项目约定要交回框架。
     */
    private fun installVirtualDisplay(
        module: XposedModule,
        logger: ModuleLogger,
        classLoader: ClassLoader
    ): HookInstallation = try {
        VirtualDisplaySystemHooks.install(module, logger, classLoader)
    } catch (exception: Exception) {
        logger.error("虚拟屏 hook 安装失败", exception)
        // HookRegistrar 只对外暴露 installed/missing/skipped，装不上要记 FAILED 只能自己拼一条报告；
        // 这样「虚拟屏 hook 安装失败」在安装报告里与其它组的失败同形可见，而不是被悄悄吞掉。
        HookInstallation(
            report = HookInstallReport(
                group = "VirtualDisplay",
                entries = listOf(
                    HookInstallEntry(
                        group = "VirtualDisplay",
                        id = "system.virtual-display-install",
                        description = "VirtualDisplaySystemHooks.install",
                        status = HookInstallStatus.FAILED,
                        detail = "虚拟屏 hook 安装失败: " + exception.javaClass.simpleName
                    )
                )
            ),
            handles = emptyList()
        )
    }
}
