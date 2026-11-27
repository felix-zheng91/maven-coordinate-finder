package dev.felix.mavensearch.i18n

import com.intellij.DynamicBundle
import org.jetbrains.annotations.Nls
import org.jetbrains.annotations.NonNls
import org.jetbrains.annotations.PropertyKey

@NonNls
private const val BUNDLE = "messages.MavenSearchBundle"

/**
 * 跟随 IDE 语言（中文系统显示中文，其余显示英文）。
 *
 * 这里用**组合**而不是继承 [DynamicBundle]：官方 i18n 文档明确要求
 * "Do not extend DynamicBundle in bundle classes"，且 `DynamicBundle(String)`
 * 构造器已带 `@ApiStatus.ScheduledForRemoval`。
 * `DynamicBundle(Class, String)` 是稳定的公开构造器，并基于插件类加载器定位资源，
 * 比纯字符串路径更不容易在多模块或重打包时失效。
 */
object MavenSearchBundle {

    private val INSTANCE = DynamicBundle(MavenSearchBundle::class.java, BUNDLE)

    fun message(
        @PropertyKey(resourceBundle = BUNDLE) key: String,
        vararg params: Any,
    ): @Nls String = INSTANCE.getMessage(key, *params)
}
