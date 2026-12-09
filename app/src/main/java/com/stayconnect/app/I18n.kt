package com.stayconnect.app

import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import java.util.Locale

/** Строка интерфейса на выбранном языке (по умолчанию — язык системы). */
fun str(@StringRes id: Int, vararg args: Any?): String =
    if (args.isEmpty()) Lang.context.getString(id) else Lang.context.getString(id, *args)

/**
 * Язык приложения: "" — как в системе, "en" или "ru". Ресурсы: values/ — английский (для всех языков, кроме русского),
 * values-ru/ — русский.
 */
object Lang {
    @Volatile lateinit var context: Context
        private set

    fun init(app: Context) {
        context = wrap(app)
    }

    /** Контекст с выбранным языком; для «как в системе» — исходный. */
    fun wrap(base: Context): Context {
        val tag = Graph.settings.language
        if (tag.isBlank()) return base
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(Locale.forLanguageTag(tag))
        return base.createConfigurationContext(cfg)
    }

    val isRussian: Boolean get() = context.resources.configuration.locales[0].language == "ru"
}
